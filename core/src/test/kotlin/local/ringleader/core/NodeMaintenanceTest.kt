package local.ringleader.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeMaintenanceTest {
    private val origin = "https://fixture.test:8006"
    private val node = "node-a"
    private val upid = "UPID:node-a:0000086D:000008A0:6553F100:aptupdate::fixture@pve!test:"
    private fun token() = Connection(origin, "fixture@pve!test", "fixture-only", "")

    @Test fun confirmedCheckSendsOnceAndReloadsAfterSuccess() = runTest {
        token().use { connection ->
            val snapshot = WorkspaceState(connected = true, connectionEpoch = 1)
            val leases = MutationLeases()
            val events = mutableListOf<String>()
            var finished = false
            val workbench = NodeMaintenance(
                this, { snapshot }, { connection }, { leases }, { _, _ -> null }, { error("Unexpected expiry") },
                { events += "reload $it" },
                refresh = { _, request -> events += "post ${request.node}"; upid },
                status = { _, node, task ->
                    assertEquals(this@NodeMaintenanceTest.node, node)
                    assertEquals(upid, task)
                    events += "status"
                    PowerTaskStatus(if (finished) PowerPhase.Succeeded else PowerPhase.Accepted, "fixture")
                },
            )
            val request = assertNotNull(workbench.capture(node, NodeMaintenanceAction.Check))
            runCurrent()
            assertTrue(events.isEmpty())
            workbench.check(request)
            workbench.check(request)
            runCurrent()
            assertEquals(listOf("post node-a", "status"), events)
            assertNotNull(leases.acquireScheduled(GuestKey(origin, "VM", 100), "scheduled"))
            finished = true
            advanceTimeBy(powerFollowDelay(0))
            runCurrent()
            assertEquals(listOf("post node-a", "status", "status", "reload node-a"), events)
            assertNull(leases.acquireScheduled(GuestKey(origin, "VM", 100), "scheduled"))
            leases.releaseScheduled(GuestKey(origin, "VM", 100), "scheduled")
            workbench.check(request)
            runCurrent()
            assertEquals(4, events.size)
        }
    }

    @Test fun staleConfirmationAndTokenUpgradeAreRefused() = runTest {
        token().use { connection ->
            var state = WorkspaceState(connected = true, connectionEpoch = 1)
            val workbench = NodeMaintenance(
                this, { state }, { connection }, { MutationLeases() }, { _, _ -> null }, {},
                { error("Unexpected reload") },
                refresh = { _, _ -> error("Unexpected POST") },
                upgrade = { _, _, _ -> error("Unexpected termproxy") },
            )
            assertFalse(workbench.upgradeAvailable())
            assertNull(workbench.capture(node, NodeMaintenanceAction.Upgrade))
            assertEquals(NODE_UPGRADE_LOGIN, workbench.result.value?.message)
            val request = assertNotNull(workbench.capture(node, NodeMaintenanceAction.Check))
            state = state.copy(connectionEpoch = 2)
            workbench.check(request)
            assertTrue(workbench.result.value?.error == true)
            assertFalse(request.used.get())
        }
    }

    @Test fun failedTaskLeavesCachedListAndPermissionDenialNamesPrivilege() = runTest {
        token().use { connection ->
            val state = WorkspaceState(connected = true, connectionEpoch = 1)
            var denied = false
            var reloads = 0
            val workbench = NodeMaintenance(
                this, { state }, { connection }, { MutationLeases() }, { _, _ -> null }, {},
                { reloads++ },
                refresh = { _, _ -> if (denied) throw GuestPermissionException() else upid },
                status = { _, _, _ -> PowerTaskStatus(PowerPhase.Unsuccessful, "Repository failed") },
            )
            workbench.check(assertNotNull(workbench.capture(node, NodeMaintenanceAction.Check)))
            runCurrent()
            assertEquals("Repository failed", workbench.result.value?.message)
            denied = true
            workbench.check(assertNotNull(workbench.capture(node, NodeMaintenanceAction.Check)))
            runCurrent()
            assertEquals("Checking for updates needs Sys.Modify on this node.", workbench.result.value?.message)
            assertEquals(0, reloads)
        }
    }

    @Test fun upgradeTerminalOutlivesAResetAndReloadsOnlyWhileCurrent() = runTest {
        Connection(origin, "root@pam", "fixture-only", "").use { connection ->
            var state = WorkspaceState(connected = true, connectionEpoch = 1)
            var reloads = 0
            val workbench = NodeMaintenance(this, { state }, { connection }, { MutationLeases() }, { _, _ -> null }, {}, { reloads++ })
            val request = assertNotNull(workbench.capture(node, NodeMaintenanceAction.Upgrade))
            workbench.startUpgrade(request)
            workbench.reset()
            assertEquals(request, workbench.activeUpgrade.value)
            workbench.endUpgrade(request)
            assertNull(workbench.activeUpgrade.value)
            assertEquals(1, reloads)
            val second = assertNotNull(workbench.capture(node, NodeMaintenanceAction.Upgrade))
            workbench.startUpgrade(second)
            state = state.copy(connectionEpoch = 2)
            workbench.endUpgrade(second)
            assertNull(workbench.activeUpgrade.value)
            assertEquals(1, reloads)
        }
    }

    @Test fun refreshTaskMustBeAnAptUpdateOnTheConfirmedNode() {
        assertEquals(upid, parseNodeRefreshTask("""{"data":"$upid"}""", node))
        assertFailsWith<PowerResponseUnclearException> { parseNodeRefreshTask("""{"data":"$upid"}""", "node-b") }
        assertFailsWith<PowerResponseUnclearException> { parseNodeRefreshTask("""{"data":"${upid.replace("aptupdate", "vncshell")}"}""", node) }
    }

    @Test fun onlyDirectRootLoginCanOpenTheUpgradeTerminal() {
        for ((identity, allowed) in listOf("root@pam" to true, "root@pam!token" to false, "admin@pam" to false)) {
            Connection(origin, identity, "fixture-only", "").use { assertEquals(allowed, it.canOpenNodeUpgrade()) }
        }
        Connection(origin, "root@pam!token", "fixture-only", "", PDM_KIND).use { assertFalse(it.canOpenNodeUpgrade()) }
    }

    @Test fun checkAllGoesNodeByNodeAndNamesTheOnesThatFailed() = runTest {
        token().use { connection ->
            val snapshot = WorkspaceState(connected = true, connectionEpoch = 1)
            val leases = MutationLeases()
            val events = mutableListOf<String>()
            val workbench = NodeMaintenance(
                this, { snapshot }, { connection }, { leases }, { _, _ -> null }, { error("Unexpected expiry") }, { events += "reload $it" },
                refresh = { _, request -> events += "post ${request.node}"; if (request.node == "node-b") throw GuestPermissionException(); upid },
                status = { _, _, _ -> PowerTaskStatus(PowerPhase.Succeeded, "fixture") },
            )
            val requests = listOf("node-a", "node-b", "node-c").map { assertNotNull(workbench.capture(it, NodeMaintenanceAction.Check)) }
            workbench.checkAll(requests)
            runCurrent()
            assertEquals(listOf("post node-a", "reload node-a", "post node-b", "post node-c", "reload node-c"), events)
            val result = assertNotNull(workbench.result.value)
            assertTrue(result.error && !result.running)
            assertEquals("Refreshed 2 of 3 nodes. Not refreshed: node-b.", result.message)
            assertNull(leases.acquireScheduled(GuestKey(origin, "VM", 100), "scheduled"))
        }
    }

    @Test fun aRestartIsSentOnceAndOnlyFromItsOwnConfirmation() = runTest {
        token().use { connection ->
            val sent = mutableListOf<String>()
            val workbench = NodeMaintenance(
                this, { WorkspaceState(connected = true, connectionEpoch = 1) }, { connection }, { MutationLeases() }, { _, _ -> null },
                { error("Unexpected expiry") }, {}, restart = { _, node -> sent += node },
            )
            workbench.restart(assertNotNull(workbench.capture(node, NodeMaintenanceAction.Check))); runCurrent()
            assertTrue(sent.isEmpty())
            val request = assertNotNull(workbench.capture(node, NodeMaintenanceAction.Restart))
            workbench.restart(request); runCurrent(); workbench.restart(request); runCurrent()
            assertEquals(listOf(node), sent)
        }
    }

    @Test fun aRootSignInIsUsedForOneUpgradeAndLeavesTheSessionAlone() = runTest {
        token().use { connection ->
            val used = mutableListOf<String>()
            val workbench = NodeMaintenance(
                this, { WorkspaceState(connected = true, connectionEpoch = 1) }, { connection }, { MutationLeases() }, { _, _ -> null },
                { error("A refused root sign-in must not end the open session") }, {},
                upgrade = { login, _, _ -> used += login.tokenId; throw SessionExpiredException() },
            )
            val request = SecretChars.copyOf("fixture-only").let { typed ->
                try { assertNotNull(workbench.captureAsRoot(node, typed, null)) } finally { typed.close() }
            }
            val refused = assertFailsWith<IllegalStateException> { workbench.openUpgrade(request) }
            assertTrue(refused.message.orEmpty().contains("root@pam"))
            assertEquals(listOf("root@pam"), used)
            assertEquals("fixture@pve!test", connection.tokenId)
        }
    }
}
