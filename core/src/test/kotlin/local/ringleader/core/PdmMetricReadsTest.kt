package local.ringleader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget

/** The replies here are written by hand from the Datacenter Manager source. They are not recordings of a server. */
class PdmMetricReadsTest {
    private val remote = "https://pdm.example.test:8443"
    private val vm = MetricTarget.Guest(ResourceId(remote, "lab-a", "VM", 100))
    private val node = MetricTarget.Node("node-a", "lab-a")
    private val guest = Guest(remote, 100, "x", "node-a", "VM", "running", scope = "lab-a")

    @Test fun everyPathIsOneOfAFewAndOnlyReads() {
        assertEquals("/api2/json/pve/remotes/lab-a/nodes/node-a/rrddata?timeframe=day&cf=AVERAGE", pdmHistoryPath(node, "day", "AVERAGE"))
        assertEquals("/api2/json/pve/remotes/lab-a/qemu/100/rrddata?timeframe=decade&cf=MAX", pdmHistoryPath(vm, "decade", "MAX"))
        assertEquals(
            "/api2/json/pve/remotes/lab-a/lxc/101/rrddata?timeframe=hour&cf=AVERAGE",
            pdmHistoryPath(MetricTarget.Guest(ResourceId(remote, "lab-a", "Container", 101)), "hour", "AVERAGE"),
        )
        assertEquals(
            "/api2/json/pve/remotes/lab-a/nodes/node-a/storage/local-zfs/rrddata?timeframe=week&cf=MAX",
            pdmHistoryPath(MetricTarget.Storage("node-a", "local-zfs", "lab-a"), "week", "MAX"),
        )
        assertEquals("/api2/json/pbs/remotes/backup-1/rrddata?timeframe=day&cf=AVERAGE", pdmHistoryPath(MetricTarget.Backup("backup-1"), "day", "AVERAGE"))
        assertEquals(
            "/api2/json/pbs/remotes/backup-1/datastore/tank/rrddata?timeframe=day&cf=AVERAGE",
            pdmHistoryPath(MetricTarget.Backup("backup-1", "tank"), "day", "AVERAGE"),
        )
        assertEquals("/api2/json/pve/remotes/lab-a/qemu/100/status?node=node-a", pdmGuestStatusPath(guest))
        assertTrue(isPdmMetricPath(PDM_COLLECTION_PATH) && isPdmMetricPath(PDM_CEPH_PATH))
        for (path in listOf(
            "/api2/json/remotes/metric-collection/trigger", "/api2/json/remotes/metric-collection", "$PDM_COLLECTION_PATH?x=1",
            "$PDM_CEPH_PATH/11111111-2222-3333/flags", "/api2/json/pbs/remotes/backup-1/datastore/tank/snapshots",
            "/api2/json/pve/remotes/lab-a/nodes/node-a/rrddata", "/api2/json/pve/remotes/lab-a/nodes/node-a/rrddata?timeframe=day&cf=AVERAGE&x=1",
            "/api2/json/pve/remotes/lab..a/nodes/node-a/rrddata?timeframe=day&cf=AVERAGE", "/api2/json/access/users",
        )) assertFalse(isPdmMetricPath(path) || isAllowedPdmReadPath(path), path)
        assertFalse(isAllowedPdmReadPath(pdmHistoryPath(node, "day", "AVERAGE")), "an AI client's list does not grow")
    }

    @Test fun aNameThatIsNotPlainIsNeverSent() {
        for (bad in listOf("a/../b", "lab a", "lab%2fa", "..", "a?b=c", "lab#a", "-lab"))
            assertFails(bad) { pdmHistoryPath(MetricTarget.Backup(bad), "day", "AVERAGE") }
        for (bad in listOf("a/b", "tank?x=1", "..", "", "a..b", "tank&cf=MAX"))
            assertFails(bad) { pdmHistoryPath(MetricTarget.Backup("backup-1", bad), "day", "AVERAGE") }
        assertFails { pdmHistoryPath(node, "forever", "AVERAGE") }
        assertFails { pdmHistoryPath(node, "day", "LAST") }
        assertFails { pdmHistoryPath(MetricTarget.Node("node-a"), "day", "AVERAGE") }
        assertFails { pdmCephSummaryPath("short") }
        assertFails { pdmBackupStatusPath("x/../../access") }
    }

    @Test fun theNamesOfDatacenterManagerBecomeThoseOfTheCharts() {
        val nodes = parsePdmHistory(node, """{"data":[
            {"time":120,"cpu-current":0.5,"cpu-max":8,"cpu-iowait":0.1,"cpu-avg1":1.5,"mem-used":4,"mem-total":16,"disk-used":3,"net-in":7},
            {"time":60,"cpu_current":0.25,"memused":2,"surprise":9}]}""")
        assertEquals(listOf(60.0, 120.0), nodes.map { it.time })
        assertEquals(mapOf<String, Double?>("cpu" to 0.25, "memused" to 2.0), nodes[0].values)
        assertEquals(
            mapOf<String, Double?>("cpu" to 0.5, "maxcpu" to 8.0, "iowait" to 0.1, "loadavg" to 1.5,
                "memused" to 4.0, "memtotal" to 16.0, "rootused" to 3.0, "netin" to 7.0),
            nodes[1].values,
        )
        val guest = parsePdmHistory(vm, """{"data":[{"time":60,"mem-used":4,"mem-total":8,"disk-read":5,"net-out":6}]}""").single()
        assertEquals(mapOf<String, Double?>("mem" to 4.0, "maxmem" to 8.0, "diskread" to 5.0, "netout" to 6.0), guest.values)
        val store = parsePdmHistory(MetricTarget.Backup("backup-1", "tank"), """{"data":[{"time":60,"disk-used":4,"disk-total":8,"disk-write":1}]}""").single()
        assertEquals(mapOf<String, Double?>("used" to 4.0, "total" to 8.0, "diskwrite" to 1.0), store.values)
    }

    @Test fun whatIsNotANumberIsAGapAndNeverZero() {
        val rows = parsePdmHistory(vm, """{"data":[{"time":60},{"time":120,"cpu-current":null},{"time":180,"cpu-current":-1},
            {"time":240,"cpu-current":"x"},{"time":"soon","cpu-current":1},{"cpu-current":1},7,{"time":60,"cpu-current":1}]}""")
        assertEquals(listOf(60.0, 120.0, 180.0, 240.0), rows.map { it.time })
        assertTrue(rows.all { it.values["cpu"] == null })
        assertEquals(emptyList(), parsePdmHistory(vm, """{"data":null}"""))
        for (bad in listOf("", "[]", "{}", """{"data":{}}""", """{"data":"x"}""", "<html>"))
            assertFailsWith<IllegalStateException>(bad) { parsePdmHistory(vm, bad) }
        assertFailsWith<AnswerRefusedException> { parsePdmHistory(vm, "{\"data\":[" + List(20_001) { "{}" }.joinToString(",") + "]}") }
    }

    @Test fun theResourceListKeepsNodesStorageAndStores() {
        val rows = Json.parseToJsonElement("""[
            {"type":"pve-node","node":"node-a","status":"online","cpu":0.5,"maxcpu":8,"mem":4,"maxmem":16,"uptime":99},
            {"type":"pve-node","node":"../x","status":"online"}, {"type":"pve-node","node":"node-a","cpu":1},
            {"type":"pve-storage","node":"node-a","storage":"local","status":"available","disk":1,"maxdisk":2,"shared":false},
            {"type":"pve-storage","node":"node-a","storage":"nas","status":"unknown","disk":0,"maxdisk":0,"shared":true},
            {"type":"pbs-datastore","name":"tank","disk":3,"maxdisk":9,"usage":0.3},
            {"type":"pbs-datastore","name":"gone","disk":0,"maxdisk":0,"error":"not\u202e mounted\n"},
            {"type":"pbs-node","name":"localhost","cpu":0.1,"maxcpu":4,"mem":1,"maxmem":2}, 5, {"type":"pve-qemu"}]""").jsonArray
        val got = parsePdmResourceRows(rows)
        assertEquals(listOf(PdmNode("node-a", "online", 0.5, 8.0, 4.0, 16.0, 99.0)), got.nodes)
        assertEquals(listOf(PdmStorage("node-a", "local", "available", 1.0, 2.0), PdmStorage("node-a", "nas", "unknown", 0.0, null, true)), got.storage)
        assertEquals(listOf(PdmStore("tank", 3.0, 9.0), PdmStore("gone", 0.0, null, problem = "not mounted")), got.stores)
        assertEquals(PdmBackupHost(0.1, 4.0, 1.0, 2.0), got.host)
        assertEquals(PdmResources.None, parsePdmResourceRows(null))
    }

    @Test fun theOverviewPartsAreReadStrictly() {
        assertEquals(
            listOf(PdmCollection("lab-a", 1_700_000_000.0), PdmCollection("lab-b", null, "timed out")),
            parsePdmCollection("""{"data":[{"remote":"lab-a","last-collection":1700000000},{"remote":"lab-b","error":"timed out"},
                {"remote":"a/b"},{"remote":"lab-a"}]}"""),
        )
        val status = parsePdmBackupStatus("backup-1", """{"data":{"cpu":0.2,"wait":0.1,"loadavg":[1,2,3],"memory":{"used":4,"total":8,"free":4},
            "swap":{"used":0,"total":0},"root":{"used":5,"total":10,"avail":5},"uptime":60,"info":{"fingerprint":"x"}}}""")
        assertEquals(PdmBackupStatus("backup-1", 0.2, 0.1, listOf(1.0, 2.0, 3.0), 4.0, 8.0, 0.0, 0.0, 5.0, 10.0, 60.0), status)
        val list = parsePdmCephClusters("""{"data":[{"cluster":"11111111-aaaa","display-name":"Ceph lab","health":"HEALTH_WARN","bytes-used":1,"bytes-total":4,
            "osds-total":3,"osds-up":2,"remotes":["lab-a","x/y"]},{"cluster":"22222222-bbbb","health":"<b>"},{"health":"HEALTH_OK"}]}""")
        assertEquals(PdmCephCluster("11111111-aaaa", "Ceph lab", "HEALTH_WARN", 1.0, 4.0, 3, 2, scopes = listOf("lab-a")), list[0])
        assertEquals(PdmCephCluster("22222222-bbbb", "22222222-bbbb"), list[1])
        assertEquals(2, list.size)
        val summary = parsePdmCephSummary("11111111-aaaa", """{"data":{"fsid":"other","health":"HEALTH_ERR","bytes-used":2,"bytes-total":4,
            "checks":[{"code":"OSD_FULL","severity":"HEALTH_ERR","summary":"1 full osd"},{"code":"X","muted":true},{}]}}""")
        assertEquals("11111111-aaaa", summary.id)
        assertEquals(listOf(PdmCephProblem("OSD_FULL", "1 full osd"), PdmCephProblem("X", "", true)), summary.problems)
        assertFailsWith<IllegalStateException> { parsePdmBackupStatus("backup-1", """{"data":[]}""") }
        assertFailsWith<IllegalStateException> { parsePdmCollection("""{"data":{}}""") }
    }

    @Test fun theRealTransportSendsOnlyTheseGets() {
        val store = AuditCerts.generate("pdm-metrics")
        val answers = mapOf(
            "/api2/json/pve/remotes/lab-a/nodes/node-a/rrddata" to (200 to """{"data":[{"time":60,"cpu-current":0.5}]}"""),
            "/api2/json/pve/remotes/lab-a/qemu/100/status" to
                (200 to """{"data":{"status":"running","cpu":0.4,"mem":1,"maxmem":4,"memhost":2,
                    "netin":5,"diskread":6,"uptime":9,"pid":3,"pressureiosome":1.5}}"""),
            "/api2/json/pve/remotes/lab-a/nodes/node-a/status" to
                (200 to """{"data":{"cpu":0.3,"wait":0.01,"loadavg":["1","2","3"],"memory":{"used":1,"total":2}}}"""),
            PDM_COLLECTION_PATH to (403 to "{}"),
            "/api2/json/pbs/remotes/backup-1/status" to (502 to "{}"),
        )
        fun reply(head: String) = answers[head.lineSequence().first().split(' ')[1].substringBefore('?')] ?: (404 to "{}")
        OneShotServer(AuditCerts.serverContext(store), answer = ::reply).use { server ->
            Connection(server.address, "fixture@pdm!read", "test-only", AuditCerts.pin(AuditCerts.cert(store)), PDM_KIND).use { open ->
                val reads = LivePdmMetricReads()
                val guest = Guest(open.remoteKey, 100, "x", "node-a", "VM", "running", scope = "lab-a")
                runBlocking {
                    assertEquals(0.5, reads.history(open, node, "day", "AVERAGE").single().values["cpu"])
                    val batch = reads.guest(open, guest, 1_000.0)
                    val keys = batch.gauges.associate { it.key to it.value }
                    assertEquals(2.0, keys[MetricKey(MetricTarget.Guest(guest.resource), Metric.MemoryHost)])
                    assertEquals(1.5, keys[MetricKey(MetricTarget.Guest(guest.resource), Metric.PressureIoSome)])
                    assertEquals(2, batch.counters.size)
                    assertTrue(reads.node(open, node, 1_000.0).gauges.all { it.key.target == node })
                    assertFailsWith<GuestPermissionException> { reads.collection(open) }
                    assertEquals(PDM_NOT_FOUND, assertFailsWith<IllegalStateException> { reads.ceph(open) }.message)
                    val failed = assertFailsWith<IllegalStateException> { reads.backup(open, "backup-1") }
                    assertEquals("Datacenter Manager cannot reach it right now.", pdmProblem(failed))
                    assertFails { reads.guest(open, guest.copy(remote = "https://other.example.test"), 1.0) }
                }
                assertEquals(6, server.requests.size)
                assertTrue(server.heads.all { it.startsWith("GET /api2/json/") }, server.heads.toString())
                val direct = Connection(server.address, "fixture@pve!read", "test-only", "")
                assertFails { runBlocking { reads.collection(direct) } }
                assertEquals(6, server.requests.size)
            }
        }
    }

    @Test fun textOfAnotherComputerIsMadePlain() {
        assertEquals("a b c", pdmText(" a\n\tb\u0000 \u202ec "))
        assertNull(pdmText("\u200b\n"))
        assertEquals(240, pdmText("x".repeat(9_000))!!.length)
    }
}
