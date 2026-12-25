package local.ringleader.core

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.cluster

/** History through a workspace that is connected to Datacenter Manager. */
@OptIn(ExperimentalCoroutinesApi::class)
class PdmHistoryWorkspaceTest {
    private val server = FakeDatacenter().apply {
        rows = { target, _ -> listOf(HistoryPoint(999_999_000.0, mapOf("cpu" to level(target.cluster), "used" to level(target.cluster)))) }
    }

    private class NoDirect : InventoryGateway {
        override suspend fun overview(connection: Connection): Overview = error("A direct read was sent.")
        override suspend fun details(connection: Connection, guest: Guest): GuestDetails = error("A direct read was sent.")
    }

    private fun TestScope.connected(): Workspace {
        val workspace = Workspace(this, NoDirect(), pdmGateway = server, clock = { Instant.ofEpochMilli(1_000_000_000_000 + currentTime) })
        workspace.historyRead = { _, _, _, _, _ -> error("A direct read was sent.") }
        workspace.connect(Connection(server.origin, "tester@pdm!read", "test-only-secret", "", PDM_KIND))
        workspace.setLive(false); runCurrent()
        return workspace
    }

    private fun InspectionSection<List<HistoryPoint>>.cpu() = value?.single()?.values?.get("cpu")

    @Test fun theSameNumberInTwoClustersIsTwoGuests() = runTest {
        val workspace = connected()
        try {
            val (a, b) = workspace.state.value.overview!!.guests
            assertEquals(0.1, workspace.readHistory(a, null, "day", "AVERAGE").cpu())
            assertEquals(0.2, workspace.readHistory(b, null, "day", "AVERAGE").cpu())
            assertEquals(listOf("pve/remotes/lab-a/qemu/100 day AVERAGE", "pve/remotes/lab-b/qemu/100 day AVERAGE"), server.asks)
            workspace.select(b); runCurrent()
            workspace.inspectHistory("week", "MAX"); runCurrent()
            assertEquals(0.2, workspace.state.value.chartHistory.value!!.single().values["cpu"])
            assertEquals("pve/remotes/lab-b/qemu/100 week MAX", server.asks.last())
        } finally { workspace.close() }
    }

    @Test fun aNodeOrStorageNameInTwoClustersNeedsItsCluster() = runTest {
        val workspace = connected()
        try {
            assertEquals(PDM_HISTORY_TWICE, workspace.readHistory(null, "node-a", "day", "AVERAGE").error)
            assertEquals(PDM_HISTORY_TWICE, workspace.readStorageHistory("node-a", "local", "day", "AVERAGE").error)
            assertEquals(emptyList(), server.asks)
            assertEquals(0.2, workspace.readHistory(null, "node-a", "day", "AVERAGE", "lab-b").cpu())
            assertEquals(0.1, workspace.readStorageHistory("node-a", "local", "day", "AVERAGE", "lab-a").value!!.single().values["used"])
            workspace.loadStorageHistory("node-a", "local", "day", "AVERAGE", "lab-b"); runCurrent()
            assertEquals(0.2, workspace.state.value.storageView.history.value!!.points.single().values["used"])
            server.before = { error("down") }
            workspace.loadStorageHistory("node-a", "local", "day", "AVERAGE", "lab-a"); runCurrent()
            assertNull(workspace.state.value.storageView.history.value, "the other cluster's line does not stay")
        } finally { workspace.close() }
    }

    @Test fun aTokenThatSeesOneClusterAsksOnlyForThat() = runTest {
        server.remotes = listOf(PdmRemoteRecord("lab-a", "pve"))
        server.groups = listOf(server.group("lab-a"))
        val workspace = connected()
        try {
            assertEquals(0.1, workspace.readHistory(null, "node-a", "day", "AVERAGE").cpu(), "one cluster needs no name")
            server.asks.clear()
            assertEquals(PDM_HISTORY_UNLISTED, workspace.readHistory(null, "node-a", "day", "AVERAGE", "lab-b").error)
            assertEquals(PDM_HISTORY_UNLISTED, workspace.readHistory(server.guest("lab-b"), null, "day", "AVERAGE").error)
            assertEquals(PDM_HISTORY_UNLISTED, workspace.readStorageHistory("node-a", "local", "day", "AVERAGE", "lab-b").error)
            assertEquals(emptyList(), server.asks)
        } finally { workspace.close() }
    }

    @Test fun oneChartOverBothClustersKeepsThemApart() = runTest {
        val workspace = connected()
        try {
            val keys = listOf("lab-a", "lab-b").map { MetricKey(MetricTarget.Node("node-a", it), Metric.Cpu) }
            val answer = workspace.metrics.read(MetricRequest(keys, 999_990_000.0, 999_999_300.0))
            assertEquals(listOf(0.1, 0.2), keys.map { key -> answer.bands.getValue(key).avg.first { !it.isNaN() } })
            assertEquals(2, server.asks.size, "the window ended before the last ten minutes, so nothing was collected for it")
            assertNull(answer.note)
        } finally { workspace.close() }
    }

    @Test fun aRefusalIsASentenceAndALostLoginEndsTheSession() = runTest {
        val workspace = connected()
        try {
            val guest = workspace.state.value.overview!!.guests.first()
            server.before = { throw GuestPermissionException() }
            assertEquals(PDM_HISTORY_DENIED, workspace.readHistory(guest, null, "day", "AVERAGE").error)
            assertTrue(workspace.state.value.connected)
            server.before = { throw SessionExpiredException() }
            assertEquals(SESSION_REFUSED, workspace.readHistory(guest, null, "day", "AVERAGE").error)
            assertFalse(workspace.state.value.connected)
        } finally { workspace.close() }
    }

    @Test fun aSilentClusterKeepsWhatWasKnown() = runTest {
        val workspace = connected()
        try {
            server.groups = listOf(server.group("lab-a"), server.group("lab-b", error = "timed out"))
            workspace.refresh(); runCurrent()
            val remote = workspace.state.value.overview!!.remotes.single { it.scope == "lab-b" }
            assertTrue(remote.stale)
            assertEquals(1, remote.resources.nodes.size)
            assertEquals(0.2, workspace.readHistory(null, "node-a", "day", "AVERAGE", "lab-b").cpu(), "Datacenter Manager still has its history")
        } finally { workspace.close() }
    }
}
