package local.ringleader.desktop.metrics.pages

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.ringleader.core.Guest
import local.ringleader.core.Overview
import local.ringleader.core.RecordedMember
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricAnswer
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricFeedState
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.metrics.MetricTimeView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FleetMetricsStateTest {
    private val origin = "https://pve.example:8006"

    private class RecordingMetricData(
        private val onRead: suspend (MetricRequest, Int) -> MetricAnswer,
    ) : MetricData {
        val mutableFeed = MutableStateFlow(MetricFeedState(version = 1, mode = MetricFeedMode.Export, newest = 10_000.0))
        override val feed: StateFlow<MetricFeedState> = mutableFeed
        override val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = MutableStateFlow(emptyMap())

        val calls = mutableListOf<MetricRequest>()
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        override suspend fun read(request: MetricRequest): MetricAnswer {
            val active = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(active, ::maxOf)
            val index = synchronized(calls) { calls.add(request); calls.size }
            try {
                return onRead(request, index)
            } finally {
                inFlight.decrementAndGet()
            }
        }

        override fun keys(target: MetricTarget): Set<MetricKey> = emptySet()
        override fun focus(owner: Any, target: MetricTarget) = Unit
        override fun release(owner: Any) = Unit
    }

    private fun workspaceState(guestCount: Int, nodeCount: Int = 2, epoch: Long = 1L): WorkspaceState {
        val members = (1..nodeCount).map { i ->
            RecordedMember(origin, "pve$i", "online", null, 0.2, 8.0, 4_000_000_000, 16_000_000_000, null, null, 3600)
        }
        val guests = (1..guestCount).map { i ->
            Guest(origin, 100 + i, "guest-${i.toString().padStart(3, '0')}", "pve${((i - 1) % nodeCount) + 1}", "VM", "running")
        }
        return WorkspaceState(
            connected = true,
            address = origin,
            connectionEpoch = epoch,
            overview = Overview(nodeCount, guests, members = members),
        )
    }

    private fun sampleAnswer(req: MetricRequest, note: String? = null): MetricAnswer {
        val times = doubleArrayOf(req.from, (req.from + req.to) * 0.5, req.to)
        val bands = req.keys.associateWith { key ->
            val v = when (key.metric) {
                Metric.Cpu -> 0.35
                Metric.MemoryUsed -> 2e9
                Metric.MemoryTotal -> 8e9
                Metric.DiskRead, Metric.DiskWrite -> 5e6
                Metric.NetIn, Metric.NetOut -> 2e6
                Metric.CpuWait -> 0.04
                else -> 1.0
            }
            MetricBand(times, doubleArrayOf(v, v, v))
        }
        return MetricAnswer(bands, note = note)
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(10)
        }
    }

    @Test fun longWindowCapsAtVisiblePlusTenInSequentialGroupsOfEight() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var nowMs = 1_766_586_000_000L
        val groupStarts = mutableListOf<Int>()
        val groupEnds = mutableListOf<Int>()
        val fake = RecordingMetricData { req, idx ->
            synchronized(groupStarts) { groupStarts.add(idx) }
            delay(15)
            synchronized(groupEnds) { groupEnds.add(idx) }
            sampleAnswer(req, note = "1-minute history")
        }
        try {
            val view = MetricTimeView(MetricTimePreset.Hour6) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view)
            holder.updateWorkspace(workspaceState(guestCount = 200, nodeCount = 2))
            holder.setPageVisible(true)

            waitUntil { !holder.loading && fake.calls.size == 5 }
            delay(40)

            assertEquals(1, fake.maxConcurrent.get(), "never two reads at once")
            assertEquals(listOf(1, 2, 3, 4, 5), groupStarts)
            assertEquals(listOf(1, 2, 3, 4, 5), groupEnds)

            // Every group must contain at most 8 distinct targets.
            val allTargets = LinkedHashSet<MetricTarget>()
            for (call in fake.calls) {
                val targets = call.keys.mapTo(LinkedHashSet()) { it.target }
                assertTrue(targets.size <= LONG_WINDOW_GROUP_SIZE, "group had ${targets.size} targets")
                allTargets.addAll(targets)
            }
            // Visible rows (30) + 10 = 40 targets max.
            assertTrue(allTargets.size <= DEFAULT_VISIBLE_ROWS + LONG_WINDOW_EXTRA_TARGETS, "asked ${allTargets.size} targets")
            assertEquals(40, allTargets.size)
            assertTrue(holder.snapshot.busiestPartial, "long window busiest tables must be marked partial")
            assertEquals(38, holder.snapshot.busiestSampleCount, "40 targets minus 2 nodes = 38 guests")
            assertEquals("1-minute history", holder.snapshot.answerNote)
        } finally {
            scope.cancel()
        }
    }

    @Test fun windowOrFilterChangeCancelsInFlightReadAndKeepsOldPicture() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var nowMs = 1_766_586_000_000L
        val firstCallStarted = CompletableDeferred<Unit>()
        val allowSecondGroup = CompletableDeferred<Unit>()
        val longReads = AtomicInteger(0)
        val fake = RecordingMetricData { req, _ ->
            // Pauses the first group of the 6 h window.
            if (req.to - req.from > LONG_WINDOW_SECONDS && longReads.incrementAndGet() == 1) {
                firstCallStarted.complete(Unit)
                allowSecondGroup.await()
            }
            sampleAnswer(req)
        }
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view)
            holder.updateWorkspace(workspaceState(guestCount = 40, nodeCount = 1))
            holder.setPageVisible(true)
            waitUntil { holder.snapshot.visibleGuests.isNotEmpty() && !holder.loading }
            val previousPictureCount = holder.snapshot.visibleGuests.size
            assertEquals(30, previousPictureCount)

            // Switch to 6 h (multi-group read): group 1 pauses.
            view.selectPreset(MetricTimePreset.Hour6)
            holder.onWindowChanged()
            withTimeout(3_000L) { firstCallStarted.await() }

            // Old picture is still shown while reading.
            assertTrue(holder.loading)
            assertTrue(holder.snapshot.visibleGuests.isNotEmpty())

            // Filter changes mid-flight -> cancels the remaining 6 h groups and reads only the filtered guest.
            holder.updateQuery("guest-005")
            allowSecondGroup.complete(Unit)
            waitUntil { !holder.loading && holder.snapshot.visibleGuests.size == 1 }

            assertEquals(1, fake.maxConcurrent.get(), "never two reads at once across cancellation")
            assertEquals("guest-005", holder.snapshot.visibleGuests.single().guest.name)
            // The last request covers the filtered guest, the node, and any compared targets (well under the 40-guest cap).
            val lastTargets = fake.calls.last().keys.mapTo(HashSet()) { it.target }
            assertTrue(lastTargets.size <= 1 + LONG_WINDOW_EXTRA_TARGETS, "filtered read exceeded cap: ${lastTargets.size}")
            assertTrue(lastTargets.any { (it as? MetricTarget.Guest)?.resource?.vmid == 105 }, "filtered guest must be read")
        } finally {
            scope.cancel()
        }
    }

    @Test fun feedVersionChangesThrottleAtTenSecondsAndSixtySecondsForDay() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var nowMs = 1_766_586_000_000L
        val fake = RecordingMetricData { req, _ -> sampleAnswer(req) }
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view)
            holder.updateWorkspace(workspaceState(guestCount = 4, nodeCount = 1))
            holder.setPageVisible(true)
            waitUntil { fake.calls.size == 1 && !holder.loading }

            // 5 seconds later: feed version bumps, must NOT re-read yet.
            nowMs += 5_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 2, newest = nowMs / 1000.0)
            delay(80)
            assertEquals(1, fake.calls.size, "must not re-read before 10 s")

            // 10 seconds after first read: feed version bumps, MUST re-read now.
            nowMs += 5_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 3, newest = nowMs / 1000.0)
            waitUntil { fake.calls.size == 2 && !holder.loading }

            // Switch to 1-day window: throttle becomes 60 s.
            view.selectPreset(MetricTimePreset.Day)
            holder.onWindowChanged()
            waitUntil { fake.calls.size == 3 && !holder.loading }

            // 30 seconds later: must NOT re-read.
            nowMs += 30_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 4, newest = nowMs / 1000.0)
            delay(80)
            assertEquals(3, fake.calls.size, "day window must not re-read after 30 s")

            // 60 seconds after day read: MUST re-read.
            nowMs += 30_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 5, newest = nowMs / 1000.0)
            waitUntil { fake.calls.size == 4 && !holder.loading }
            assertEquals(1, fake.maxConcurrent.get())
        } finally {
            scope.cancel()
        }
    }

    /** What an app that has been open for [minutes] answers: older values come from the server's history. */
    private fun answerFrom(minutes: Double, nowMs: () -> Long, req: MetricRequest): MetricAnswer {
        val times = DoubleArray(((req.to - req.from) / 10).toInt() + 1) { req.from + it * 10 }
        val start = nowMs() / 1000.0 - minutes * 60
        val stretches = listOfNotNull(MetricStretch(req.from, start, 60.0, MetricSource.ServerHistory).takeIf { req.from < start - 30 },
            MetricStretch(maxOf(start, req.from), req.to, 10.0, MetricSource.Export))
        return MetricAnswer(req.keys.associateWith { MetricBand(times, DoubleArray(times.size) { .3 }, stretches = stretches) })
    }
    private fun MetricRequest.guests() = keys.mapNotNullTo(HashSet()) { it.target as? MetricTarget.Guest }.size

    @Test fun allGuestsAreReadAtOnceOnlyFromMemory() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val nowMs = 1_766_586_000_000L
        val fake = RecordingMetricData { req, _ -> answerFrom(40.0, { nowMs }, req) }
        fake.mutableFeed.value = fake.mutableFeed.value.copy(newest = nowMs / 1000.0)
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view)
            holder.updateWorkspace(workspaceState(guestCount = 200))
            holder.setPageVisible(true)
            waitUntil { holder.snapshot.busiestSampleCount == 200 && !holder.loading }
            assertTrue(fake.calls.dropLast(1).all { it.guests() <= LONG_WINDOW_GROUP_SIZE }, "the first reads find out what is in memory")
            assertFalse(holder.snapshot.busiestPartial)
            suspend fun readsAfter(change: () -> Unit): List<MetricRequest> {
                val before = fake.calls.size
                change()
                waitUntil { fake.calls.size > before && !holder.loading }
                delay(60)
                return fake.calls.drop(before)
            }
            fun List<MetricRequest>.shownOnly() = all { it.guests() <= LONG_WINDOW_GROUP_SIZE } && sumOf { it.guests() } <= 40
            assertEquals(listOf(200), readsAfter { view.selectPreset(MetricTimePreset.Min15); holder.onWindowChanged() }.map { it.guests() })
            // The memory reaches back 40 minutes, not an hour.
            assertTrue(readsAfter { view.selectPreset(MetricTimePreset.Hour1); holder.onWindowChanged() }.shownOnly())
            // Pressure is only in the history of each guest.
            assertTrue(readsAfter { view.selectPreset(MetricTimePreset.Min30); holder.selectMetric(FleetMetric.IoPressure) }.shownOnly())
            // Without the export every guest is asked for by itself.
            fake.mutableFeed.value = fake.mutableFeed.value.copy(mode = MetricFeedMode.Inventory)
            assertTrue(readsAfter { holder.selectMetric(FleetMetric.Cpu) }.shownOnly())
            assertEquals(1, fake.maxConcurrent.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun aPausedWindowIsReadAgainUntilItsHistoryIsThere() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val nowMs = 1_766_586_000_000L
        val fake = RecordingMetricData { req, idx -> sampleAnswer(req).copy(historyFailed = idx <= 3) }
        val pauses = java.util.concurrent.CopyOnWriteArrayList<Int>()
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            view.setCustomRange(nowMs / 1000.0 - 20_000, nowMs / 1000.0 - 10_000)
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view,
                retryPauseMs = { failures -> pauses += failures; 20L })
            holder.updateWorkspace(workspaceState(guestCount = 3, nodeCount = 1))
            holder.setPageVisible(true)
            waitUntil { fake.calls.size == 4 && !holder.loading }
            delay(100)
            assertEquals(4, fake.calls.size, "a whole answer is not asked for again")
            assertEquals(listOf(1, 2, 3), pauses.toList(), "every failure makes the pause longer")
        } finally {
            scope.cancel()
        }
    }

    @Test fun anOutageDoesNotStopTheClock() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var nowMs = 1_766_586_000_000L
        val fake = RecordingMetricData { req, _ -> sampleAnswer(req) }
        val lastSample = nowMs / 1000.0
        fake.mutableFeed.value = fake.mutableFeed.value.copy(newest = lastSample)
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { true }, clockMs = { nowMs }, timeView = view)
            holder.updateWorkspace(workspaceState(guestCount = 3, nodeCount = 1))
            holder.setPageVisible(true)
            waitUntil { fake.calls.size == 1 && !holder.loading }
            nowMs += 600_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 2, mode = MetricFeedMode.Inventory)
            waitUntil { fake.calls.size == 2 && !holder.loading }
            assertEquals(nowMs / 1000.0, fake.calls.last().to, "a sample of ten minutes ago is not now")
        } finally {
            scope.cancel()
        }
    }

    @Test fun doesNotReadWhenHiddenOrNotInView() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var nowMs = 1_766_586_000_000L
        var workspaceInView = false
        val fake = RecordingMetricData { req, _ -> sampleAnswer(req) }
        try {
            val view = MetricTimeView(MetricTimePreset.Min30) { nowMs / 1000.0 }
            val holder = FleetMetricsState(scope, fake, inView = { workspaceInView }, clockMs = { nowMs }, timeView = view)
            val ws = workspaceState(guestCount = 3, nodeCount = 1)

            // Hidden and not inView -> zero reads.
            holder.updateWorkspace(ws)
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 2)
            delay(80)
            assertEquals(0, fake.calls.size)

            // Page visible, still not inView -> zero reads.
            holder.setPageVisible(true)
            delay(80)
            assertEquals(0, fake.calls.size)

            // Now inView -> reads once.
            workspaceInView = true
            holder.updateWorkspace(ws)
            waitUntil { fake.calls.size == 1 && !holder.loading }

            // Page hidden again -> feed bump does not read.
            holder.setPageVisible(false)
            nowMs += 20_000L
            fake.mutableFeed.value = fake.mutableFeed.value.copy(version = 3, newest = nowMs / 1000.0)
            delay(80)
            assertEquals(1, fake.calls.size)
            assertFalse(holder.loading)
        } finally {
            scope.cancel()
        }
    }
}
