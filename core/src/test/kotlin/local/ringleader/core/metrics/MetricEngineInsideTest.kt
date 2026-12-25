package local.ringleader.core.metrics

import java.time.Instant
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.Connection
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.Guest
import local.ringleader.core.InspectionSection
import local.ringleader.core.Overview
import local.ringleader.core.RecordedMember
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GuestHelperPlace

/** The paired Engines as part of the metric engine: they follow its session, its focus and its reads. */
@OptIn(ExperimentalCoroutinesApi::class)
class MetricEngineInsideTest {
    private val start = 1_000_000_020L
    private val alpha = Guest(FAKE_SERVER, 100, "alpha", "node-a", "VM", "running")

    @Test fun enginesFollowTheSessionItsFocusAndItsReads() = runTest {
        val engines = FakeEngines(this, start)
        val state = MutableStateFlow(WorkspaceState())
        val engine = MetricEngine(
            this, state, { Connection(FAKE_SERVER, "tester@pve!read", "test-only-secret", "") }, { true }, null, { _, _ -> },
            conversion = { MetricConversion { batch, _ -> batch.gauges.map { MetricPoint(it.key, it.time, it.value) } } },
            inventory = { _, _ -> MetricBatch() }, history = { _, _, _ -> InspectionSection(emptyList()) },
            clock = { Instant.ofEpochMilli(start * 1000 + currentTime) }, worker = EmptyCoroutineContext, engineReads = engines,
        )
        fun step(millis: Long) { advanceTimeBy(millis); runCurrent() }
        val guest = MetricTarget.Guest(alpha.resource)
        val node = MetricTarget.Node("node-a")
        engines.pair(
            fakeLink(guestPlace(100), "guest"), fakeLink(guestPlace(100, "https://other.test:8006"), "other"),
            fakeLink(GuestHelperPlace.Node("node-a", remote = FAKE_SERVER), "node"), fakeLink(guestPlace(999), "gone"),
        )
        engine.watch(); step(5000)
        assertTrue(engines.asks.isEmpty(), "not before the session is open")
        val member = RecordedMember(FAKE_SERVER, "node-a", "online", null, 0.2, 4.0, 1, 2, 1, 2, 9)
        state.value = WorkspaceState(connected = true, live = true, kind = DIRECT_PVE_KIND, connectionEpoch = 1,
            overview = Overview(1, listOf(alpha), members = listOf(member)))
        engine.watch(); step(60_000)
        assertEquals(setOf("guest", "node"), engines.asks.map { it.id }.toSet(), "not another server's, nor one whose guest is not there")
        assertEquals(EngineMetricStatus.Reading, engine.engines.value.getValue(node).status)

        val key = MetricKey(MetricTarget.Inside(guest), Metric.Load1)
        assertTrue(key in engine.keys(MetricTarget.Inside(guest)))
        assertTrue(engine.keys(guest).isEmpty(), "what the Engine says is not mixed with what Proxmox says")
        val answer = engine.read(MetricRequest(listOf(key), start - 3600.0, start + 60.0))
        val band = answer.bands.getValue(key)
        assertTrue(band.avg.any { it == 1.5 })
        assertEquals(setOf(MetricSource.Engine), band.stretches.map { it.source }.toSet())

        // A page may ask for the target or for what is inside it. Both are the same page.
        for (shown in listOf(guest, MetricTarget.Inside(guest))) {
            engines.asks.clear()
            engine.focus(this, shown); step(20_000)
            assertTrue(engines.of("guest").count { it.step == 10 } in 9..11, "$shown")
            assertTrue(engines.of("node").none { it.step == 10 })
            engine.release(this); step(2000)
        }

        state.value = WorkspaceState(); step(1)
        engines.asks.clear(); step(120_000)
        assertTrue(engines.asks.isEmpty() && engine.engines.value.isEmpty())
        assertTrue(engine.keys(MetricTarget.Inside(guest)).isEmpty())
        engine.close(); runCurrent()
    }
}
