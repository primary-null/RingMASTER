package local.ringleader.core.metrics

import java.time.Instant
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.Connection
import local.ringleader.core.FakeDatacenter
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.InspectionSection
import local.ringleader.core.PDM_KIND
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.WorkspaceState
import local.ringleader.core.mergePdmFleet

/** The page that is open is read live through Datacenter Manager, from its own cluster and no other. */
@OptIn(ExperimentalCoroutinesApi::class)
class DatacenterLiveTest {
    private inner class Rig(val test: TestScope) {
        val server = FakeDatacenter()
        val state = MutableStateFlow(WorkspaceState())
        val expired = mutableListOf<Long>()
        private val open = Connection(server.origin, "tester@pdm!read", "test-only-secret", "", PDM_KIND)
        private fun instant() = Instant.ofEpochMilli(1_000_000_000_000 + test.currentTime)
        val engine = MetricEngine(
            test, state, { open }, { true }, null, { epoch, _ -> expired += epoch; state.value = WorkspaceState() },
            conversion = { MetricRates().let { rates -> MetricConversion(rates::convert) } }, inventory = ::parseInventoryMetrics,
            history = { _, _, _ -> InspectionSection(emptyList()) }, clock = ::instant, worker = EmptyCoroutineContext, datacenter = server,
        )

        suspend fun connect() {
            state.value = WorkspaceState(connected = true, live = true, kind = PDM_KIND, connectionEpoch = 1)
            engine.watch(); refresh()
        }
        suspend fun refresh() {
            state.value = state.value.copy(overview = mergePdmFleet(state.value.overview, server.origin, server.read(open)), updatedAt = instant())
            test.runCurrent()
        }
        fun step(millis: Long) { test.advanceTimeBy(millis); test.runCurrent() }
        suspend fun values(target: MetricTarget, metric: Metric): List<Double> {
            val key = MetricKey(target, metric)
            return engine.read(MetricRequest(listOf(key), 999_999_000.0, 1_000_001_000.0)).bands[key]?.avg?.filter { !it.isNaN() }.orEmpty()
        }
    }

    private fun rig(body: suspend Rig.() -> Unit) = runTest {
        val rig = Rig(this)
        try { rig.body() } finally { rig.engine.close(); runCurrent() }
    }

    @Test fun anOpenGuestIsReadEveryTwoSecondsWithRatesFromTheTotals() = rig {
        connect()
        assertEquals(MetricFeedMode.Datacenter, engine.feed.value.mode)
        assertEquals(METRIC_NOTE_PDM, engine.feed.value.note)
        val target = MetricTarget.Guest(server.guest("lab-b").resource)
        val owner = Any()
        engine.focus(owner, target); step(10_000)
        assertEquals(List(6) { "live lab-b 100" }, server.asks)
        val rates = values(target, Metric.DiskRead)
        assertEquals(5, rates.size)
        assertTrue(rates.all { it in 49.9..50.1 }, "$rates")
        val other = MetricTarget.Guest(server.guest("lab-a").resource)
        assertEquals(emptyList(), values(other, Metric.DiskRead), "the same number in the other cluster is another guest")
        assertEquals(listOf(0.1), values(other, Metric.Cpu))
        engine.release(owner); step(10_000)
        assertEquals(6, server.asks.size)
    }

    @Test fun anOpenNodeIsReadEveryFiveSecondsAndNeverWithoutItsCluster() = rig {
        connect()
        engine.focus(this, MetricTarget.Node("node-a")); step(10_000)
        assertEquals(emptyList(), server.asks, "without a cluster the name could mean either")
        engine.focus(this, MetricTarget.Node("node-a", "lab-a")); step(10_000)
        assertEquals(List(3) { "live lab-a node-a" }, server.asks)
        assertEquals(listOf(0.2), values(MetricTarget.Node("node-a", "lab-b"), Metric.Cpu))
        engine.release(this)
    }

    @Test fun aClusterThatDoesNotAnswerIsNotAskedAndLeavesAGap() = rig {
        connect()
        server.groups = listOf(server.group("lab-a"), server.group("lab-b", error = "timed out"))
        step(10_000); refresh()
        engine.focus(this, MetricTarget.Guest(server.guest("lab-b").resource)); step(10_000)
        assertEquals(emptyList(), server.asks)
        assertEquals(1, values(MetricTarget.Node("node-a", "lab-b"), Metric.Cpu).size)
        assertEquals(1, values(MetricTarget.Guest(server.guest("lab-b").resource), Metric.Cpu).size, "its old numbers are not recorded again")
        assertEquals(2, values(MetricTarget.Node("node-a", "lab-a"), Metric.Cpu).size)
        val answer = engine.read(MetricRequest(listOf(MetricKey(MetricTarget.Node("node-a", "lab-b"), Metric.Cpu)), 999_999_000.0, 1_000_000_010.0))
        assertTrue(answer.note.orEmpty().startsWith("lab-b does not answer"), answer.note)
        server.groups = listOf(server.group("lab-a"), server.group("lab-b"))
        refresh(); step(2_000)
        assertTrue(server.asks.isNotEmpty())
        engine.release(this)
    }

    @Test fun aRefusalLeavesTheSessionAndALostLoginEndsIt() = rig {
        connect()
        server.before = { throw GuestPermissionException() }
        engine.focus(this, MetricTarget.Node("node-a", "lab-a")); step(30_000)
        assertEquals(1, server.asks.size)
        assertEquals(emptyList(), expired)
        server.before = { throw SessionExpiredException() }
        engine.focus(this, MetricTarget.Node("node-a", "lab-b")); step(30_000)
        assertEquals(listOf(1L), expired)
        assertEquals(2, server.asks.size)
        engine.release(this)
    }
}
