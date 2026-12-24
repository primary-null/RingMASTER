package local.ringleader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure unit tests for AI inventory path allow-lists, text sanitization, parsing, filtering, ordering, and limits.
 */
class AiInventoryParsingTest {
    @Test fun pdmPathAllowListMatchesExactShapesOnly() {
        val allowed = listOf(
            "/api2/json/version",
            "/api2/json/remotes/remote",
            "/api2/json/resources/list?max-age=0",
            "/api2/json/access/permissions",
            "/api2/json/pve/remotes/site-a/nodes/pve1/status",
            "/api2/json/pve/remotes/dc_01.west/nodes/n/status",
            "/api2/json/pve/remotes/site-a/qemu/100/status",
            "/api2/json/pve/remotes/site-a/lxc/999999999/status",
            "/api2/json/pve/remotes/site-a/qemu/100/status?node=pve-1",
            "/api2/json/pve/remotes/site-a/lxc/101/status?node=a",
        )
        allowed.forEach { path ->
            assertTrue(isAllowedPdmReadPath(path), "Expected allowed: $path")
        }

        val refused = listOf(
            "/api2/json/cluster/resources",
            "/api2/json/nodes/pve1/status",
            "/api2/json/pve/remotes/site-a/nodes/pve1/config",
            "/api2/json/pve/remotes/site-a/nodes/pve1/status/",
            "/api2/json/pve/remotes/site-a/nodes/pve1/status?extra=1",
            "/api2/json/pve/remotes/site-a/qemu/100/config",
            "/api2/json/pve/remotes/site-a/qemu/100/status/current",
            "/api2/json/pve/remotes/site-a/qemu/100/status?node=pve1&other=1",
            "/api2/json/pve/remotes/site-a/qemu/100/status?other=pve1",
            "/api2/json/pve/remotes/site-a/storage/local/status",
            "/api2/json/pve/remotes/../nodes/pve1/status",
            "/api2/json/pve/remotes/a..b/nodes/pve1/status",
            "/api2/json/pve/remotes/site%2Fa/nodes/pve1/status",
            "/api2/json/pve/remotes/site-a/nodes/pve%2F1/status",
            "/api2/json/pve/remotes/site-a/nodes/../status",
            "/api2/json/pve/remotes/site-a/nodes/pve.1/status",
            "/api2/json/pve/remotes/site-a/qemu/99/status",
            "/api2/json/pve/remotes/site-a/qemu/0100/status",
            "/api2/json/pve/remotes/site-a/qemu/100/status?node=../bad",
            "/api2/json/pve/remotes/site-a/qemu/100/status?node=pve%2F1",
            "/api2/json/pve/remotes/a/nodes/pve1/status",
            "/api2/json/pve/remotes/site-a/nodes/pve1/status\n",
        )
        refused.forEach { path ->
            assertFalse(isAllowedPdmReadPath(path), "Expected refused: $path")
        }
    }

    @Test fun pathBuildersRejectTraversalSlashesAndEncodedSegments() {
        val badSegments = listOf(
            "", ".", "..", "a..b", "a/b", "a\\b", "a%2Fb", "a%2e%2e",
            "node name", "node\nname", "node?x=1", "node#frag", "-leading",
        )
        for (segment in badSegments) {
            assertNull(aiPveNodeStatusPath(segment), "PVE node path should reject '$segment'")
            assertNull(aiPveGuestStatusPath(AiGuestKind.Qemu, 100, segment), "PVE guest node should reject '$segment'")
            assertNull(aiPdmNodeStatusPath("site-a", segment), "PDM node should reject '$segment'")
            assertNull(aiPdmGuestStatusPath("site-a", AiGuestKind.Qemu, 100, segment), "PDM guest node should reject '$segment'")
            assertNull(aiPdmNodeStatusPath(segment, "pve1"), "PDM remote should reject '$segment'")
            assertNull(aiPdmGuestStatusPath(segment, AiGuestKind.Lxc, 100, "pve1"), "PDM guest remote should reject '$segment'")
        }
        assertNull(aiPveNodeStatusPath("trailing-"))
        assertNull(aiPdmNodeStatusPath("site-a", "trailing-"))
        assertNull(aiPdmNodeStatusPath("a", "pve1"))
        assertNull(aiPdmNodeStatusPath("a".repeat(33), "pve1"))
        assertNull(aiPveNodeStatusPath("a".repeat(64)))
        assertNull(aiPveGuestStatusPath(AiGuestKind.Qemu, 99, "pve1"))
        assertNull(aiPveGuestStatusPath(AiGuestKind.Qemu, 1_000_000_000, "pve1"))
        assertNull(aiPdmGuestStatusPath("site-a", AiGuestKind.Lxc, 99, "pve1"))

        assertEquals("/api2/json/nodes/pve-1/status", aiPveNodeStatusPath("pve-1"))
        assertEquals("/api2/json/nodes/pve-1/qemu/100/status/current", aiPveGuestStatusPath(AiGuestKind.Qemu, 100, "pve-1"))
        assertEquals("/api2/json/pve/remotes/site-a/nodes/pve-1/status", aiPdmNodeStatusPath("site-a", "pve-1"))
        assertEquals(
            "/api2/json/pve/remotes/site-a/lxc/105/status?node=pve-1",
            aiPdmGuestStatusPath("site-a", AiGuestKind.Lxc, 105, "pve-1"),
        )
    }

    @Test fun sanitizeServerTextStripsControlFormatInvisibleAndCapsLength() {
        val hostile = "  web\n\r\t\u0000\u001B\u200B\u202E\u2066\uFEFF\u2028\u2029\u00A0\u3000\u3164\u2800srv  "
        assertEquals("websrv", sanitizeAiServerText(hostile))
        assertNull(sanitizeAiServerText("   \n\t\u200B\u202E\uFEFF  "))
        assertNull(sanitizeAiServerText(""))
        assertNull(sanitizeAiServerText(null))

        val longText = "a".repeat(120)
        assertEquals(80, sanitizeAiServerText(longText, AI_NAME_MAX_LENGTH)?.length)
        assertEquals(120, sanitizeAiServerText("b".repeat(200), AI_DETAIL_TEXT_MAX_LENGTH)?.length)

        // Ensure astral code points are never split mid-surrogate at the length boundary.
        val astral = "x".repeat(79) + "\uD83D\uDE80" + "tail"
        val cleaned = sanitizeAiServerText(astral, 80)
        assertEquals("x".repeat(79) + "\uD83D\uDE80", cleaned)
        assertEquals(80, cleaned?.codePointCount(0, cleaned.length))
    }

    @Test fun pveResourcesParseMissingValuesAsNullAndDropPlantedSecrets() {
        val body = """
            {"data":[
              {"type":"node","node":"pve-b","status":"online","cpu":0.25,"mem":2048,"maxmem":8192,"disk":1000,"maxdisk":4000,"uptime":3600,
               "notes":"secret-node-note","tags":"prod;10.20.30.40","ip":"10.20.30.40","token":"PVEAPIToken=leak"},
              {"type":"node","node":"pve-a","status":"offline","cpu":1.5,"mem":-1,"maxmem":0,"uptime":"bad"},
              {"type":"node","node":"pve-c","status":"mystery"},
              {"type":"storage","node":"pve-b","storage":"local","status":"available"},
              {"type":"qemu","vmid":200,"name":"App\n\u202E200","node":"pve-b","status":"running","template":0,"cpu":0.5,"mem":1024,"maxmem":4096,
               "tags":"secret-tag","notes":"pw=hunter2","ip":"192.168.1.99"},
              {"type":"lxc","vmid":105,"name":"ct-alpha","node":"pve-a","status":"stopped","template":1},
              {"type":"qemu","vmid":105,"node":"bad/node","status":"bogus","cpu":"bad","mem":null,"maxmem":0}
            ]}
        """.trimIndent()

        val snapshot = parseAiPveResources(body)
        val nodeList = buildAiNodeList(snapshot)
        assertEquals(listOf("pve-a", "pve-b", "pve-c"), nodeList.nodes.map { it.name })
        assertEquals(0, nodeList.omitted)
        assertTrue(nodeList.missingRemotes.isEmpty())

        val nodeA = nodeList.nodes[0]
        assertEquals(false, nodeA.online)
        assertNull(nodeA.cpuPercent)
        assertNull(nodeA.memoryUsedBytes)
        assertNull(nodeA.memoryTotalBytes)
        assertNull(nodeA.uptimeSeconds)

        val nodeB = nodeList.nodes[1]
        assertEquals(true, nodeB.online)
        assertNull(nodeB.remote)
        assertEquals(25.0, nodeB.cpuPercent)
        assertEquals(2048L, nodeB.memoryUsedBytes)
        assertEquals(8192L, nodeB.memoryTotalBytes)
        assertEquals(3600L, nodeB.uptimeSeconds)

        assertNull(nodeList.nodes[2].online)

        val guestList = buildAiGuestList(snapshot, AiGuestFilters())
        assertEquals(3, guestList.guests.size)
        // Stable ordering: by (remote, vmid, kind) -> 105 lxc, 105 qemu, 200 qemu
        assertEquals(listOf(105 to AiGuestKind.Lxc, 105 to AiGuestKind.Qemu, 200 to AiGuestKind.Qemu),
            guestList.guests.map { it.vmid to it.kind })

        val ct105 = guestList.guests[0]
        assertEquals("ct-alpha", ct105.name)
        assertEquals(AiGuestState.Stopped, ct105.state)
        assertEquals(true, ct105.template)
        assertNull(ct105.cpuPercent)
        assertNull(ct105.memoryUsedBytes)
        assertNull(ct105.memoryTotalBytes)

        val vm105 = guestList.guests[1]
        assertNull(vm105.name)
        assertNull(vm105.node)
        assertEquals(AiGuestState.Unknown, vm105.state)
        assertNull(vm105.template)
        assertNull(vm105.cpuPercent)
        assertNull(vm105.memoryUsedBytes)
        assertNull(vm105.memoryTotalBytes)

        val vm200 = guestList.guests[2]
        assertEquals("App200", vm200.name)
        assertEquals(false, vm200.template)
        assertEquals(50.0, vm200.cpuPercent)

        val serialized = nodeList.toString() + guestList.toString()
        for (secret in listOf("secret-node-note", "10.20.30.40", "PVEAPIToken=leak", "secret-tag", "hunter2", "192.168.1.99")) {
            assertFalse(serialized.contains(secret), "Planted value leaked: $secret")
        }
    }

    @Test fun pdmResourcesReadNodeRowsIsolateFailedRemotesAndSeparateSameVmid() {
        val body = """
            {"data":[
              {"remote":"site-b","resources":[
                {"type":"pve-node","node":"pve1","status":"online","cpu":0.4,"mem":4096,"maxmem":16384,"uptime":900},
                {"type":"pve-qemu","vmid":100,"name":"site-b-vm","node":"pve1","status":"running","template":false,"cpu":0.2,"mem":1024,"maxmem":2048,
                 "tags":["secret-tag"],"notes":"hidden"}
              ]},
              {"remote":"site-down","error":"connect https://10.99.0.1:8006 failed token=super-secret"},
              {"remote":"site-a","resources":[
                {"type":"pve-node","node":"pve1","status":"online","cpu":0.1,"mem":1024,"maxmem":8192,"uptime":500},
                {"type":"pbs-node","name":"pbs1","cpu":0.2,"mem":100,"maxmem":200,"uptime":50},
                {"type":"pve-storage","node":"pve1","storage":"local","status":"available"},
                {"type":"pve-qemu","vmid":100,"name":"site-a-vm","node":"pve1","status":"stopped","template":false},
                {"type":"qemu","vmid":999,"name":"bare-ignored","node":"pve1","status":"running"}
              ]}
            ]}
        """.trimIndent()

        val snapshot = parseAiPdmResources(body)
        val nodeList = buildAiNodeList(snapshot)
        assertEquals(listOf("site-a" to "pve1", "site-b" to "pve1"), nodeList.nodes.map { it.remote to it.name })
        assertEquals(listOf("site-down"), nodeList.missingRemotes)

        val guestList = buildAiGuestList(snapshot, AiGuestFilters())
        assertEquals(listOf("site-a" to "site-a-vm", "site-b" to "site-b-vm"), guestList.guests.map { it.remote to it.name })
        assertEquals(listOf("site-down"), guestList.missingRemotes)

        val text = nodeList.toString() + guestList.toString()
        for (secret in listOf("10.99.0.1", "super-secret", "secret-tag", "hidden", "bare-ignored", "pbs1")) {
            assertFalse(text.contains(secret), "Unexpected value in output: $secret")
        }

        // Confirm existing PdmClient.parsePdmResources still ignores pve-node rows.
        val appGroups = parsePdmResources(body, "https://pdm.example.test:8443")
        assertTrue(appGroups.flatMap { it.guests }.none { it.name == "pve1" })
    }

    @Test fun filtersApplyBeforeRowLimitWithStableOrderAndOmittedCount() {
        val nodeRows = (250 downTo 1).joinToString(",") { i ->
            val name = "node-%03d".format(i)
            """{"type":"node","node":"$name","status":"online","cpu":0.1,"mem":100,"maxmem":1000,"uptime":$i}"""
        }
        val guestRows = (359 downTo 100).joinToString(",") { id ->
            val name = if (id >= 355) "Target-App-$id" else "worker-$id"
            val kind = if (id % 2 == 0) "qemu" else "lxc"
            val node = if (id >= 355) "node-002" else "node-001"
            val state = if (id >= 355) "running" else "stopped"
            """{"type":"$kind","vmid":$id,"name":"$name","node":"$node","status":"$state","template":0}"""
        }
        val snapshot = parseAiPveResources("""{"data":[$nodeRows,$guestRows]}""")

        val nodes = buildAiNodeList(snapshot)
        assertEquals(200, nodes.nodes.size)
        assertEquals(50, nodes.omitted)
        assertEquals("node-001", nodes.nodes.first().name)
        assertEquals("node-200", nodes.nodes.last().name)

        val allGuests = buildAiGuestList(snapshot, AiGuestFilters())
        assertEquals(200, allGuests.guests.size)
        assertEquals(60, allGuests.omitted)
        assertEquals(100, allGuests.guests.first().vmid)
        assertEquals(299, allGuests.guests.last().vmid)

        // Matching guests are VMIDs 355..359, which are beyond the first 200 unfiltered rows.
        val filtered = buildAiGuestList(
            snapshot,
            AiGuestFilters(node = "node-002", state = AiGuestState.Running, kind = AiGuestKind.Qemu, name = "target-app"),
        )
        assertEquals(listOf(356, 358), filtered.guests.map { it.vmid })
        assertEquals(0, filtered.omitted)
    }

    @Test fun duplicateIdentitiesAndMalformedPayloadsAreRejected() {
        assertFailsWith<AiParseException> {
            parseAiPveResources("""{"data":[{"type":"node","node":"pve1"},{"type":"node","node":"pve1"}]}""")
        }
        assertFailsWith<AiParseException> {
            parseAiPveResources("""{"data":[{"type":"qemu","vmid":100},{"type":"qemu","vmid":100}]}""")
        }
        assertFailsWith<AiParseException> {
            parseAiPdmResources("""{"data":[{"remote":"site-a","resources":[]},{"remote":"site-a","resources":[]}]}""")
        }
        assertFailsWith<AiParseException> {
            parseAiPdmResources("""{"data":[{"remote":"bad/remote","resources":[]}]}""")
        }
        assertFailsWith<AiParseException> { parseAiPveResources("not json") }
        assertFailsWith<AiParseException> { parseAiNodeStatus("""{"data":{}}""", "pve1", null) }
        val tooDeep = "[".repeat(70) + "]".repeat(70)
        assertFailsWith<AiParseException> { parseAiPveResources("""{"data":$tooDeep}""") }
    }

    @Test fun nodeAndGuestStatusParseDetailsVerifyIdentityAndDropSecrets() {
        val nodeBody = """
            {"data":{
              "cpu":0.125,
              "uptime":7200,
              "pveversion":"pve-manager/8.3.2/abc\u202E",
              "loadavg":["0.10","0.25","0.30"],
              "memory":{"used":2048,"total":8192,"free":6144},
              "rootfs":{"used":1024,"total":4096,"free":3072,"avail":3000},
              "cpuinfo":{"cores":8,"cpus":16,"sockets":1,"model":"EPYC\nTest"},
              "current-kernel":{"release":"6.8.12-4-pve","sysname":"Linux","version":"full"},
              "notes":"secret-node","ip":"10.0.0.1","token":"secret"
            }}
        """.trimIndent()
        val node = parseAiNodeStatus(nodeBody, "pve1", "site-a")
        assertEquals("pve1", node.name)
        assertEquals("site-a", node.remote)
        assertEquals(true, node.online)
        assertEquals(12.5, node.cpuPercent)
        assertEquals(8, node.cpuCores)
        assertEquals(16, node.cpuThreads)
        assertEquals(1, node.cpuSockets)
        assertEquals("EPYCTest", node.cpuModel)
        assertEquals(2048L, node.memoryUsedBytes)
        assertEquals(8192L, node.memoryTotalBytes)
        assertEquals(1024L, node.rootUsedBytes)
        assertEquals(4096L, node.rootTotalBytes)
        assertEquals(7200L, node.uptimeSeconds)
        assertEquals(listOf(0.10, 0.25, 0.30), node.loadAverage)
        assertEquals("pve-manager/8.3.2/abc", node.pveVersion)
        assertEquals("6.8.12-4-pve", node.kernelVersion)
        assertFalse(node.toString().contains("secret-node"))
        assertFalse(node.toString().contains("10.0.0.1"))

        val listedVm = AiGuestSummary(100, "vm-100", AiGuestKind.Qemu, "pve1", null, AiGuestState.Running, false, 10.0, 100L, 1000L)
        val vmBody = """
            {"data":{
              "vmid":100,"name":"web\u200B-1","status":"running","qmpstatus":"paused","cpus":4.0,"cpu":0.3,
              "mem":512,"maxmem":2048,"disk":9999,"maxdisk":20000,"uptime":1800,"netin":100,"netout":200,
              "lock":"backup","ha":{"managed":1,"state":"started"},
              "tags":"secret-tag","notes":"root-pw","ip-addresses":[{"ip-address":"10.0.0.5"}],"agent":1
            }}
        """.trimIndent()
        val vm = parseAiGuestStatus(vmBody, AiGuestKind.Qemu, 100, "pve1", null, listedVm)
        assertEquals(AiGuestState.Paused, vm.state)
        assertEquals("web-1", vm.name)
        assertEquals(4, vm.cpus)
        assertEquals(30.0, vm.cpuPercent)
        assertNull(vm.diskUsedBytes)
        assertEquals(20000L, vm.diskTotalBytes)
        assertEquals(100L, vm.networkInBytes)
        assertEquals(200L, vm.networkOutBytes)
        assertEquals("backup", vm.lock)
        assertEquals("started", vm.haState)
        assertFalse(vm.toString().contains("secret-tag"))
        assertFalse(vm.toString().contains("root-pw"))
        assertFalse(vm.toString().contains("10.0.0.5"))

        val listedCt = AiGuestSummary(101, "ct-101", AiGuestKind.Lxc, "pve1", null, AiGuestState.Running, false, 5.0, 100L, 1000L)
        val ctBody = """{"data":{"vmid":101,"status":"running","disk":4096,"maxdisk":8192}}"""
        val ct = parseAiGuestStatus(ctBody, AiGuestKind.Lxc, 101, "pve1", null, listedCt)
        assertEquals(4096L, ct.diskUsedBytes)
        assertEquals("ct-101", ct.name)
        assertNotNull(ct.template)

        assertFailsWith<AiIdentityMismatchException> {
            parseAiGuestStatus("""{"data":{"vmid":102,"status":"running"}}""", AiGuestKind.Qemu, 100, "pve1", null, listedVm)
        }
        assertFailsWith<AiIdentityMismatchException> {
            parseAiGuestStatus("""{"data":{"vmid":100,"type":"lxc","status":"running"}}""", AiGuestKind.Qemu, 100, "pve1", null, listedVm)
        }
        assertFailsWith<AiIdentityMismatchException> {
            parseAiNodeStatus("""{"data":{"node":"other-node","uptime":10}}""", "pve1", null)
        }
    }

    @Test fun plainQuotedNumbersAreReadAndAnythingElseQuotedIsNot() {
        val snapshot = parseAiPveResources(
            """
            {"data":[
              {"type":"qemu","vmid":"100","status":"running","cpu":"0.25","mem":"512","maxmem":"2048","template":"1"},
              {"type":"qemu","vmid":"1e2","status":"running"},
              {"type":"qemu","vmid":" 101","status":"running"},
              {"type":"lxc","vmid":102,"status":"running","cpu":"NaN","mem":"-5","maxmem":"2k","template":"yes"}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf(100, 102), snapshot.guests.map { it.vmid })
        val quoted = snapshot.guests.first()
        assertEquals(25.0, quoted.cpuPercent)
        assertEquals(512L, quoted.memoryUsedBytes)
        assertEquals(2048L, quoted.memoryTotalBytes)
        assertEquals(true, quoted.template)
        val unreadable = snapshot.guests.last()
        assertNull(unreadable.cpuPercent)
        assertNull(unreadable.memoryUsedBytes)
        assertNull(unreadable.memoryTotalBytes)
        assertNull(unreadable.template)

        val detail = parseAiGuestStatus(
            """{"data":{"vmid":"100","status":"running","cpus":"2"}}""", AiGuestKind.Qemu, 100, "pve1", null, quoted,
        )
        assertEquals(2, detail.cpus)
        assertFailsWith<AiIdentityMismatchException> {
            parseAiGuestStatus("""{"data":{"vmid":"102","status":"running"}}""", AiGuestKind.Qemu, 100, "pve1", null, quoted)
        }
    }
}
