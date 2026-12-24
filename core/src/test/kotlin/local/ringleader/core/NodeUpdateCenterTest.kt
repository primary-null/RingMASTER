package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NodeUpdateCenterTest {
    private val origin = "https://fixture.test:8006"
    private fun member(name: String, status: String = "online") = RecordedMember(origin, name, status, null, null, null, null, null, null, null, null)
    private val state = WorkspaceState(connected = true, connectionEpoch = 3,
        overview = Overview(3, emptyList(), members = listOf(member("node-a"), member("node-b"), member("node-c", "offline"))))
    private fun token() = Connection(origin, "fixture@pve!test", "fixture-only", "")

    private open class Tools : NodeToolsGateway {
        val asked = mutableListOf<String>()
        override suspend fun services(connection: Connection, node: String) = emptyList<NodeService>()
        override suspend fun syslog(connection: Connection, node: String, start: Int, limit: Int, service: String?): SyslogPage = error("unused")
        override suspend fun network(connection: Connection, node: String): NodeNetworkReport = error("unused")
        override suspend fun updates(connection: Connection, node: String): List<PackageUpdate> { asked += node; return samplePackageUpdates }
        override suspend fun versions(connection: Connection, node: String): NodeVersions =
            if (node == "node-b") throw GuestPermissionException() else NodeVersions("9.2", "6.14.8-2-pve", "6.14.11-4-pve")
        override suspend fun cluster(connection: Connection) = ClusterHealth(true, true, 2, 3, "node-a")
        override suspend fun notBackedUp(connection: Connection) = setOf(100)
        override suspend fun changelog(connection: Connection, node: String, update: PackageUpdate): String = when (update.name) {
            "openssl" -> "openssl (${update.newVersion}) trixie-security; urgency=high\n"
            "curl" -> error("no changelog")
            else -> "tzdata (2025c-0+deb13u1) trixie; urgency=medium\ntzdata (${update.oldVersion}) trixie-security; urgency=medium\n"
        }
    }

    private fun TestScope.center(tools: NodeToolsGateway, connection: Connection, expired: (Long) -> Unit = { error("Unexpected expiry") }) =
        NodeUpdateCenter(this, { state }, { connection }, { _, _ -> null }, expired, tools) { Instant.EPOCH }

    @Test fun readsOnlineNodesOnceAndKeepsRefusalsPerRead() = runTest {
        token().use { connection ->
            val tools = Tools(); val center = center(tools, connection)
            center.loadAll(); runCurrent(); center.loadAll(); runCurrent()
            assertEquals(listOf("node-a", "node-b"), tools.asked.sorted())
            val nodes = center.overview.value.nodes
            assertTrue(assertNotNull(nodes["node-a"]?.versions?.value).restartNeeded)
            assertTrue(assertNotNull(nodes["node-b"]).versions.denied)
            assertEquals(samplePackageUpdates.size, nodes["node-b"]?.updates?.value?.size)
            center.loadAll(again = true); runCurrent()
            assertEquals(4, tools.asked.size)
            center.reset()
            assertTrue(center.overview.value.nodes.isEmpty())
        }
    }

    @Test fun reviewNamesSecurityFixesAndCountsWhatItCouldNotRead() = runTest {
        token().use { connection ->
            val center = center(Tools(), connection)
            center.load("node-a"); runCurrent(); center.review("node-a"); runCurrent()
            val scan = assertNotNull(center.overview.value.nodes["node-a"]?.security)
            assertEquals(setOf("openssl"), scan.packages)
            assertEquals(listOf(3, 3, 1), listOf(scan.total, scan.checked, scan.failed))
            assertEquals("node-a", center.overview.value.cluster.value?.local)
            assertEquals(setOf(100), center.overview.value.notBackedUp.value)
        }
    }

    @Test fun aReviewOpenedBeforeTheListIsReadWaitsForIt() = runTest {
        token().use { connection ->
            val center = center(Tools(), connection)
            center.review("node-a"); runCurrent()
            assertNull(center.overview.value.nodes["node-a"]?.security)
            center.load("node-a"); center.review("node-a")
            assertNull(center.overview.value.nodes["node-a"]?.security)
            runCurrent(); center.review("node-a"); runCurrent()
            assertEquals(setOf("openssl"), center.overview.value.nodes["node-a"]?.security?.packages)
        }
    }

    @Test fun aNodeThatStartedAgainIsReadAgain() = runTest {
        token().use { connection ->
            var now = Instant.EPOCH.plusSeconds(100_000)
            var uptime = 50_000L
            var kernel = "6.14.8-2-pve"
            val tools = object : Tools() {
                override suspend fun versions(connection: Connection, node: String) = NodeVersions("9.2", kernel, "6.14.11-4-pve")
            }
            val center = NodeUpdateCenter(this, {
                state.copy(overview = Overview(1, emptyList(), members = listOf(member("node-a").copy(uptimeSeconds = uptime))))
            }, { connection }, { _, _ -> null }, { error("Unexpected expiry") }, tools) { now }
            fun row() = assertNotNull(center.overview.value.nodes["node-a"])
            center.loadAll(); runCurrent()
            center.restartSent("node-a")
            now = now.plusSeconds(30); uptime += 30
            center.noticeRestarts(); runCurrent()
            assertTrue(row().restarting); assertEquals(1, tools.asked.size)
            now = now.plusSeconds(200); uptime = 20; kernel = "6.14.11-4-pve"
            center.noticeRestarts(); runCurrent()
            assertTrue(row().restarting, "a node that only just started is given a moment")
            now = now.plusSeconds(40); uptime = 60
            center.noticeRestarts(); runCurrent()
            assertFalse(row().restarting); assertEquals(false, row().versions.value?.restartNeeded)
            now = now.plusSeconds(10); uptime = 70
            center.noticeRestarts(); runCurrent()
            assertEquals(2, tools.asked.size)
        }
    }

    @Test fun votesDecideTheQuorumNotTheNumberOfNodes() {
        fun status(vararg online: Int) = """{"data":[{"type":"cluster","quorate":1},""" +
            online.withIndex().joinToString { (i, up) -> """{"type":"node","name":"n$i","online":$up}""" } + "]}"
        fun config(vararg votes: Int) = """{"data":[""" + votes.withIndex().joinToString { (i, n) -> """{"node":"n$i","quorum_votes":"$n"}""" } + "]}"
        val none = """{"data":{}}"""
        fun kept(votes: ClusterVotes?) = ClusterHealth(true, true, 2, 2, null, votes).keepsQuorumWithout("n0")
        assertEquals(false, kept(parseClusterVotes(status(1, 1), config(1, 1), none)))
        assertEquals(true, kept(parseClusterVotes(status(1, 1), config(1, 1), """{"data":{"Algorithm":"Fifty-Fifty split","State":"Connected"}}""")))
        assertEquals(false, kept(parseClusterVotes(status(1, 1), config(1, 1), """{"data":{"Algorithm":"Fifty-Fifty split","State":"Connecting"}}""")))
        assertEquals(false, kept(parseClusterVotes(status(1, 1, 1), config(3, 1, 1), none)))
        assertEquals(4, parseClusterVotes(status(1, 1, 1), config(1, 1, 1), """{"data":{"Algorithm":"LMS","State":"Connected"}}""")?.without("n0"))
        assertNull(parseClusterVotes(status(1, 1), config(1), none))
        assertNull(kept(null))
        assertEquals(true, ClusterHealth(true, true, 3, 3, null).keepsQuorumWithout("n0"))
        assertEquals(true, ClusterHealth(false, true, 1, 1, null).keepsQuorumWithout("n0"))
    }

    @Test fun anExpiredSessionIsReportedOnceWithItsEpoch() = runTest {
        token().use { connection ->
            val expired = mutableListOf<Long>()
            val tools = object : Tools() {
                override suspend fun updates(connection: Connection, node: String): List<PackageUpdate> = throw SessionExpiredException()
            }
            center(tools, connection) { expired += it }.load("node-a"); runCurrent()
            assertEquals(listOf(3L), expired)
        }
    }

    @Test fun parsesVersionsClusterAndBackups() {
        val versions = parseNodeVersions("""{"data":[{"Package":"proxmox-ve","OldVersion":"9.2.0","CurrentState":"Installed","RunningKernel":"6.14.8-2-pve"},
            {"Package":"pve-manager","OldVersion":"9.2.21","CurrentState":"Installed"},
            {"Package":"proxmox-kernel-6.14.8-2-pve-signed","OldVersion":"6.14.8-2","CurrentState":"Installed"},
            {"Package":"proxmox-kernel-6.14.11-4-pve-signed","OldVersion":"6.14.11-4","CurrentState":"Installed"},
            {"Package":"proxmox-kernel-6.17.1-1-pve-signed","OldVersion":"6.17.1-1","CurrentState":"ConfigFiles"},
            {"Package":"proxmox-kernel-6.14","OldVersion":"6.14.11-4","CurrentState":"Installed"}]}""")
        assertEquals(NodeVersions("9.2.21", "6.14.8-2-pve", "6.14.11-4-pve"), versions)
        assertTrue(versions.restartNeeded)
        assertFalse(NodeVersions("9", null, "6.14.11-4-pve").restartNeeded)
        assertFalse(NodeVersions("9", "6.14.11-4-pve", "6.14.8-2-pve").restartNeeded)
        assertEquals(ClusterHealth(true, false, 1, 2, "a"), parseClusterHealth(
            """{"data":[{"type":"cluster","quorate":0,"nodes":2},
                {"type":"node","name":"a","online":1,"local":1},{"type":"node","name":"b","online":0,"local":0}]}"""))
        assertFalse(parseClusterHealth("""{"data":[{"type":"node","name":"a","online":1,"local":1}]}""").clustered)
        assertEquals(setOf(100, 101), parseNotBackedUp("""{"data":[{"vmid":100},{"vmid":"101"},{}]}"""))
        assertFails { parseNodeVersions("""{"data":null}""") }
    }

    @Test fun pathsAreEncodedAndChecked() {
        val update = samplePackageUpdates.first { it.name == "curl" }
        assertEquals("/api2/json/nodes/node-a/apt/changelog?name=curl&version=8.14.1-2%2Bdeb13u2", changelogPath("node-a", update))
        assertFails { nodeStatusPath("../x") }
    }
}
