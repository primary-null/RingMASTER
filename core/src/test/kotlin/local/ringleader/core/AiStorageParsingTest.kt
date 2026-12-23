package local.ringleader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure unit tests for AI storage parsing, shared-storage deduplication, fill thresholds,
 * missing/inconsistent numbers, malformed row skipping, hostile names, filters, and totals.
 */
class AiStorageParsingTest {
    @Test fun pveStorageDeduplicatesSharedAppliesThresholdsAndNeverExposesContentsOrBackups() {
        val body = """
            {"data":[
              {"type":"node","node":"pve-1","status":"online"},
              {"type":"node","node":"pve-2","status":"online"},
              {"type":"node","node":"pve-3","status":"offline"},
              {"type":"storage","node":"pve-1","storage":"local","plugintype":"dir","shared":0,
               "status":"available","disk":500,"maxdisk":1000,"content":"backup,iso,vztmpl"},
              {"type":"storage","node":"pve-2","storage":"local","plugintype":"dir","shared":0,
               "status":"available","disk":850,"maxdisk":1000,"content":"backup,images"},
              {"type":"storage","node":"pve-2","storage":"ceph-vm","plugintype":"rbd","shared":1,
               "status":"available","disk":950,"maxdisk":1000,"content":"images,rootdir"},
              {"type":"storage","node":"pve-1","storage":"ceph-vm","plugintype":"rbd","shared":1,
               "status":"available","disk":950,"maxdisk":1000,"content":"images,rootdir"},
              {"type":"storage","node":"pve-3","storage":"ceph-vm","plugintype":"rbd","shared":1,
               "status":"unavailable","disk":0,"maxdisk":0,"content":"images,rootdir"},
              {"type":"storage","node":"pve-1","storage":"empty-pool","plugintype":"zfspool","shared":0,
               "status":"available","disk":0,"maxdisk":2000}
            ]}
        """.trimIndent()

        val snapshot = parseAiPveStorage(body)
        assertEquals(0, snapshot.skippedRows)
        val list = buildAiStorageList(snapshot)
        assertEquals(0, list.omitted)
        assertEquals(0, list.skippedRows)
        assertTrue(list.missingRemotes.isEmpty())

        // Distinct storages: ceph-vm (shared once), empty-pool (pve-1), local (pve-1), local (pve-2).
        assertEquals(4, list.storages.size)
        assertEquals(listOf("ceph-vm", "empty-pool", "local", "local"), list.storages.map { it.name })

        val ceph = list.storages[0]
        assertNull(ceph.node)
        assertEquals(listOf("pve-1", "pve-2", "pve-3"), ceph.nodes)
        assertEquals(true, ceph.shared)
        assertEquals("rbd", ceph.type)
        assertEquals("partial", ceph.status)
        assertEquals(950L, ceph.usedBytes)
        assertEquals(1000L, ceph.totalBytes)
        assertEquals(95.0, ceph.percentUsed)
        assertEquals(AiStorageLevel.Critical, ceph.level)
        assertFalse(ceph.nodesDisagree)

        val empty = list.storages[1]
        assertEquals("pve-1", empty.node)
        assertEquals(listOf("pve-1"), empty.nodes)
        assertEquals(0L, empty.usedBytes)
        assertEquals(2000L, empty.totalBytes)
        assertEquals(0.0, empty.percentUsed)
        assertEquals(AiStorageLevel.Normal, empty.level)

        val local1 = list.storages[2]
        assertEquals("pve-1", local1.node)
        assertEquals(50.0, local1.percentUsed)
        assertEquals(AiStorageLevel.Normal, local1.level)

        val local2 = list.storages[3]
        assertEquals("pve-2", local2.node)
        assertEquals(85.0, local2.percentUsed)
        assertEquals(AiStorageLevel.High, local2.level)

        // Totals count ceph-vm ONCE: 950 + 0 + 500 + 850 = 2300 used; 1000 + 2000 + 1000 + 1000 = 5000 total.
        assertFalse(list.totals.partial)
        assertEquals(4, list.totals.distinctStorages)
        assertEquals(4, list.totals.knownStorages)
        assertEquals(0, list.totals.unknownStorages)
        assertEquals(2300L, list.totals.usedBytes)
        assertEquals(5000L, list.totals.totalBytes)
        assertEquals(46.0, list.totals.percentUsed)
        assertEquals(AiStorageLevel.Normal, list.totals.level)
        assertNull(list.totals.note)

        val text = list.toString()
        assertFalse("backup" in text.lowercase())
        assertFalse("vztmpl" in text.lowercase())
        assertFalse("iso" in text.lowercase())
    }

    @Test fun thresholdsMatchStorageModelExactly() {
        val body = """
            {"data":[
              {"type":"storage","node":"pve-1","storage":"s-8499","shared":0,"disk":8499,"maxdisk":10000},
              {"type":"storage","node":"pve-1","storage":"s-8500","shared":0,"disk":8500,"maxdisk":10000},
              {"type":"storage","node":"pve-1","storage":"s-9499","shared":0,"disk":9499,"maxdisk":10000},
              {"type":"storage","node":"pve-1","storage":"s-9500","shared":0,"disk":9500,"maxdisk":10000}
            ]}
        """.trimIndent()
        val byName = buildAiStorageList(parseAiPveStorage(body)).storages.associateBy { it.name }
        assertEquals(fillLevel(8499, 10000)?.toAiStorageLevel(), byName.getValue("s-8499").level)
        assertEquals(AiStorageLevel.Normal, byName.getValue("s-8499").level)
        assertEquals(fillLevel(8500, 10000)?.toAiStorageLevel(), byName.getValue("s-8500").level)
        assertEquals(AiStorageLevel.High, byName.getValue("s-8500").level)
        assertEquals(fillLevel(9499, 10000)?.toAiStorageLevel(), byName.getValue("s-9499").level)
        assertEquals(AiStorageLevel.High, byName.getValue("s-9499").level)
        assertEquals(fillLevel(9500, 10000)?.toAiStorageLevel(), byName.getValue("s-9500").level)
        assertEquals(AiStorageLevel.Critical, byName.getValue("s-9500").level)
    }

    @Test fun missingInconsistentAndBadlyQuotedNumbersBecomeUnknownAndPartialTotals() {
        val body = """
            {"data":[
              {"type":"storage","node":"pve-1","storage":"quoted-ok","shared":"0","disk":"1024","maxdisk":"4096.0"},
              {"type":"storage","node":"pve-1","storage":"used-over-total","shared":0,"disk":5000,"maxdisk":4000},
              {"type":"storage","node":"pve-1","storage":"zero-zero","shared":0,"disk":0,"maxdisk":0,"status":"unavailable"},
              {"type":"storage","node":"pve-1","storage":"missing-both","shared":0},
              {"type":"storage","node":"pve-1","storage":"missing-total","shared":0,"disk":500},
              {"type":"storage","node":"pve-1","storage":"missing-used","shared":0,"maxdisk":2000},
              {"type":"storage","node":"pve-1","storage":"bad-quoted","shared":"yes","disk":"1e3","maxdisk":" 4096"},
              {"type":"storage","node":"pve-1","storage":"fractional","shared":0,"disk":"10.5","maxdisk":"-5"}
            ]}
        """.trimIndent()

        val list = buildAiStorageList(parseAiPveStorage(body))
        val byName = list.storages.associateBy { it.name }

        val ok = byName.getValue("quoted-ok")
        assertEquals(false, ok.shared)
        assertEquals(1024L, ok.usedBytes)
        assertEquals(4096L, ok.totalBytes)
        assertEquals(25.0, ok.percentUsed)
        assertEquals(AiStorageLevel.Normal, ok.level)

        for (unknownName in listOf("used-over-total", "zero-zero", "missing-both", "bad-quoted", "fractional")) {
            val row = byName.getValue(unknownName)
            assertNull(row.usedBytes, "$unknownName usedBytes should be null")
            assertNull(row.totalBytes, "$unknownName totalBytes should be null")
            assertNull(row.percentUsed, "$unknownName percentUsed should be null")
            assertNull(row.level, "$unknownName level should be null")
        }
        assertNull(byName.getValue("bad-quoted").shared)

        val missingTotal = byName.getValue("missing-total")
        assertEquals(500L, missingTotal.usedBytes)
        assertNull(missingTotal.totalBytes)
        assertNull(missingTotal.percentUsed)
        assertNull(missingTotal.level)

        val missingUsed = byName.getValue("missing-used")
        assertNull(missingUsed.usedBytes)
        assertEquals(2000L, missingUsed.totalBytes)
        assertNull(missingUsed.percentUsed)
        assertNull(missingUsed.level)

        assertTrue(list.totals.partial)
        assertEquals(8, list.totals.distinctStorages)
        assertEquals(1, list.totals.knownStorages)
        assertEquals(7, list.totals.unknownStorages)
        assertNull(list.totals.usedBytes)
        assertNull(list.totals.totalBytes)
        assertNull(list.totals.percentUsed)
        assertNull(list.totals.level)
        assertNotNull(list.totals.note)
    }

    @Test fun malformedRowsAreSkippedWithoutHidingValidRows() {
        val body = """
            {"data":[
              "not-an-object",
              {"node":"pve-1","storage":"missing-type"},
              {"type":"storage","node":"pve-1","storage":"   \n\u202E  "},
              {"type":"storage","node":"bad/node","storage":"local"},
              {"type":"storage","node":"pve-1","storage":"local","shared":0,"disk":100,"maxdisk":1000},
              {"type":"storage","node":"pve-1","storage":"dup-store","shared":0,"disk":100,"maxdisk":1000},
              {"type":"storage","node":"pve-1","storage":"dup-store","shared":0,"disk":900,"maxdisk":1000}
            ]}
        """.trimIndent()

        val list = buildAiStorageList(parseAiPveStorage(body))
        assertEquals(5, list.skippedRows)
        assertEquals(listOf("dup-store", "local"), list.storages.map { it.name })
        // Conflicting duplicate on same node clears numbers to unknown.
        val dup = list.storages.first { it.name == "dup-store" }
        assertNull(dup.usedBytes)
        assertNull(dup.totalBytes)
        assertEquals(100L, list.storages.first { it.name == "local" }.usedBytes)
        // Skipped rows make totals partial.
        assertTrue(list.totals.partial)
        assertNull(list.totals.usedBytes)
        assertTrue(list.totals.note!!.contains("skipped"))
    }

    @Test fun sharedStorageDisagreementPrefersOnlineSampleAndFlagsDisagree() {
        val body = """
            {"data":[
              {"type":"node","node":"pve-1","status":"offline"},
              {"type":"node","node":"pve-2","status":"online"},
              {"type":"storage","node":"pve-1","storage":"nfs-shared","shared":1,"disk":100,"maxdisk":1000,"status":"available"},
              {"type":"storage","node":"pve-2","storage":"nfs-shared","shared":1,"disk":900,"maxdisk":1000,"status":"available"}
            ]}
        """.trimIndent()

        val list = buildAiStorageList(parseAiPveStorage(body))
        val row = list.storages.single()
        assertEquals(listOf("pve-1", "pve-2"), row.nodes)
        assertEquals(900L, row.usedBytes)
        assertEquals(AiStorageLevel.High, row.level)
        assertTrue(row.nodesDisagree)
    }

    @Test fun hostileNamesAreSanitizedAndLengthCapped() {
        val hostileName = "nfs\n\r\t\u0000\u001B\u202E\u200B\"injected\":true " + "x".repeat(120)
        val hostileType = "dir\n\u202E" + "t".repeat(80)
        val hostileStatus = "available\u0000\u200B" + "s".repeat(80)
        val body = """
            {"data":[
              {"type":"storage","node":"pve-1",
               "storage":${kotlinx.serialization.json.JsonPrimitive(hostileName)},
               "plugintype":${kotlinx.serialization.json.JsonPrimitive(hostileType)},
               "status":${kotlinx.serialization.json.JsonPrimitive(hostileStatus)},
               "shared":0,"disk":100,"maxdisk":1000}
            ]}
        """.trimIndent()

        val row = buildAiStorageList(parseAiPveStorage(body)).storages.single()
        assertEquals(AI_NAME_MAX_LENGTH, row.name.codePointCount(0, row.name.length))
        assertTrue(row.name.none { it.isISOControl() || it == '\u202E' || it == '\u200B' })
        assertTrue(row.name.startsWith("nfs\"injected\":true "))
        assertEquals(AI_STORAGE_FIELD_MAX_LENGTH, row.type!!.length)
        assertEquals(AI_STORAGE_FIELD_MAX_LENGTH, row.status!!.length)
    }

    @Test fun pdmStorageSeparatesRemotesNamesMissingRemotesAndSkipsBadItems() {
        val body = """
            {"data":[
              {"remote":"site-a","resources":[
                {"type":"pve-node","node":"pve-1","status":"online"},
                {"type":"pve-node","node":"pve-2","status":"online"},
                {"type":"pve-storage","node":"pve-1","storage":"shared-pool","plugintype":"rbd","shared":true,
                 "status":"available","disk":860,"maxdisk":1000},
                {"type":"pve-storage","node":"pve-2","storage":"shared-pool","plugintype":"rbd","shared":true,
                 "status":"available","disk":860,"maxdisk":1000},
                {"type":"pbs-datastore","name":"pbs-ignored","disk":100,"maxdisk":200},
                "malformed-item"
              ]},
              {"remote":"site-b","resources":[
                {"type":"pve-node","node":"pve-1","status":"online"},
                {"type":"pve-storage","node":"pve-1","storage":"shared-pool","plugintype":"nfs","shared":true,
                 "status":"available","disk":100,"maxdisk":1000}
              ]},
              {"remote":"site-down","error":"connect https://10.99.0.1:8006 failed token=super-secret"},
              {"remote":"site-bad-shape","resources":"not-an-array"}
            ]}
        """.trimIndent()

        val snapshot = parseAiPdmStorage(body)
        assertEquals(1, snapshot.skippedRows)
        val all = buildAiStorageList(snapshot)
        assertEquals(listOf("site-bad-shape", "site-down"), all.missingRemotes)
        assertEquals(2, all.storages.size)
        // Same shared storage name on site-a and site-b stays separate!
        assertEquals(listOf("site-a" to listOf("pve-1", "pve-2"), "site-b" to listOf("pve-1")),
            all.storages.map { it.remote to it.nodes })
        assertTrue(all.totals.partial)
        val rawText = all.toString()
        assertFalse("10.99.0.1" in rawText)
        assertFalse("super-secret" in rawText)
        assertFalse("pbs-ignored" in rawText)

        // Filtering by remote + onlyNearlyFull selects site-a's high storage only.
        val filtered = buildAiStorageList(snapshot, AiStorageFilters(remote = "site-a", onlyNearlyFull = true))
        assertEquals(1, filtered.storages.size)
        assertEquals("site-a", filtered.storages.single().remote)
        assertEquals(AiStorageLevel.High, filtered.storages.single().level)
    }

    @Test fun filtersApplyBeforeRowLimitAndMatchSharedStorageByAnyMemberNode() {
        val rows = buildList {
            for (i in 1..220) {
                val id = "store-%03d".format(i)
                val disk = if (i >= 218) 960 else 100
                add("""{"type":"storage","node":"pve-1","storage":"$id","shared":0,"disk":$disk,"maxdisk":1000}""")
            }
            add("""{"type":"storage","node":"pve-1","storage":"cluster-nfs","shared":1,"disk":900,"maxdisk":1000}""")
            add("""{"type":"storage","node":"pve-2","storage":"cluster-nfs","shared":1,"disk":900,"maxdisk":1000}""")
        }
        val snapshot = parseAiPveStorage("""{"data":[${rows.joinToString(",")}]}""")

        val unbounded = buildAiStorageList(snapshot)
        assertEquals(AI_INVENTORY_ROW_LIMIT, unbounded.storages.size)
        assertEquals(21, unbounded.omitted)

        val nearlyFull = buildAiStorageList(snapshot, AiStorageFilters(onlyNearlyFull = true))
        assertEquals(listOf("cluster-nfs", "store-218", "store-219", "store-220"), nearlyFull.storages.map { it.name })
        assertEquals(0, nearlyFull.omitted)

        // Filtering by pve-2 finds cluster-nfs with both nodes still listed.
        val onNode2 = buildAiStorageList(snapshot, AiStorageFilters(node = "pve-2"))
        assertEquals(1, onNode2.storages.size)
        assertEquals("cluster-nfs", onNode2.storages.single().name)
        assertEquals(listOf("pve-1", "pve-2"), onNode2.storages.single().nodes)
    }

    @Test fun nearlyFullFilterSaysHowManyStoragesHadUnknownSpace() {
        val snapshot = parseAiPveStorage(
            """{"data":[
              {"type":"storage","node":"pve-1","storage":"full","shared":0,"disk":960,"maxdisk":1000},
              {"type":"storage","node":"pve-1","storage":"calm","shared":0,"disk":100,"maxdisk":1000},
              {"type":"storage","node":"pve-1","storage":"dark","shared":0,"disk":0,"maxdisk":0},
              {"type":"storage","node":"pve-2","storage":"dark","shared":0,"disk":0,"maxdisk":0}
            ]}""",
        )
        assertEquals(0, buildAiStorageList(snapshot).unknownLeftOut)
        val nearlyFull = buildAiStorageList(snapshot, AiStorageFilters(onlyNearlyFull = true))
        assertEquals(listOf("full"), nearlyFull.storages.map { it.name })
        assertEquals(2, nearlyFull.unknownLeftOut)
        assertEquals(1, buildAiStorageList(snapshot, AiStorageFilters(node = "pve-1", onlyNearlyFull = true)).unknownLeftOut)
    }

    @Test fun nonJsonOrNonArrayTopLevelStillThrowsParseException() {
        assertFailsWith<AiParseException> { parseAiPveStorage("not json") }
        assertFailsWith<AiParseException> { parseAiPveStorage("""{"data":{}}""") }
        assertFailsWith<AiParseException> { parseAiPdmStorage("""{"data":null}""") }
    }
}
