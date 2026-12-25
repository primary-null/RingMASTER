package local.ringleader.core.metrics

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestDetails
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InventoryGateway
import local.ringleader.core.LiveInventoryGateway
import local.ringleader.core.Overview
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.Workspace

/** The engine inside a workspace: what a made-up inventory gives, history through the workspace, and the end of a session. */
@OptIn(ExperimentalCoroutinesApi::class)
class MetricEngineWorkspaceTest {
    private val remote = "https://example.test:8006"
    private val guest = Guest(remote, 100, "alpha", "node-a", "VM", "running", metrics = GuestListMetrics(cpuFraction = 0.25, maxCpu = 4.0))
    private val cpu = MetricKey(MetricTarget.Guest(guest.resource), Metric.Cpu)
    private val inventory = object : InventoryGateway {
        override suspend fun overview(connection: Connection) = Overview(1, listOf(guest))
        override suspend fun details(connection: Connection, guest: Guest): GuestDetails = error("Not used")
    }
    private fun connection() = Connection(remote, "tester@pve!read", "test-only-secret", "")

    @Test fun aMadeUpInventorySendsNothingAndIsRecorded() = runTest {
        val workspace = Workspace(this, inventory, clock = { Instant.ofEpochMilli(1_000_000_000_000 + currentTime) })
        workspace.historyRead = { _, _, _, _, _ -> listOf(HistoryPoint(999_999_000.0, mapOf("cpu" to 0.5)), HistoryPoint(999_999_060.0, mapOf("cpu" to null))) }
        try {
            workspace.connect(connection()); runCurrent()
            advanceTimeBy(20_001); runCurrent()
            assertEquals(MetricFeedMode.Inventory, workspace.metrics.feed.value.mode)
            val band = workspace.metrics.read(MetricRequest(listOf(cpu), 999_998_000.0, 1_000_000_020.0)).bands.getValue(cpu)
            assertEquals(listOf(0.5, 0.25, 0.25, 0.25), band.avg.filter { !it.isNaN() })
            assertTrue(band.avg[1].isNaN(), "what neither knows is a gap")
            workspace.disconnect(); runCurrent()
            assertEquals(MetricFeedMode.Idle, workspace.metrics.feed.value.mode)
            assertTrue(workspace.metrics.read(MetricRequest(listOf(cpu), 999_998_000.0, 1_000_000_020.0)).bands.isEmpty())
        } finally { workspace.close() }
    }

    @Test fun aLoginLostOnAMetricReadEndsTheSession() = runTest {
        val gateway = object : MetricGateway {
            override suspend fun export(connection: Connection, since: Double?, history: Boolean, node: String?): MetricBatch = throw SessionExpiredException()
            override suspend fun guest(connection: Connection, guest: Guest, at: Double) = MetricBatch()
            override suspend fun node(connection: Connection, node: String, at: Double) = MetricBatch()
        }
        val workspace = Workspace(this, inventory, metricReads = { gateway })
        try {
            workspace.connect(connection()); runCurrent()
            // The read itself runs off the test's dispatcher, so its answer arrives in real time.
            val end = System.nanoTime() + 10_000_000_000
            while (workspace.state.value.connected && System.nanoTime() < end) { Thread.sleep(5); runCurrent() }
            assertFalse(workspace.state.value.connected)
            assertEquals(SessionExpiredException().message, workspace.state.value.error)
        } finally { workspace.close() }
    }

    @Test fun onlyTheLiveInventoryGetsRealReads() = runTest {
        val workspace = Workspace(this, inventory)
        try {
            assertEquals(null, metricReadsFor(inventory)(workspace))
            assertTrue(metricReadsFor(LiveInventoryGateway())(workspace) is LiveMetricGateway)
        } finally { workspace.close() }
    }
}
