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
