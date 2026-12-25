package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricAnswer
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricFeedState
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.metrics.formatMetric

private const val NOW = 1_800_000_000.0

private class FakeMetrics : MetricData {
    val asked = ArrayList<MetricRequest>()
    val focused = LinkedHashMap<Any, MetricTarget>()
    var under = 0
    var most = 0
    var takes = 0L
    var fails = false
    var historyFails = false
    override val feed = MutableStateFlow(MetricFeedState(1, MetricFeedMode.Export, newest = NOW - 5))
    override val engines = MutableStateFlow(emptyMap<MetricTarget, EngineMetricState>())
    override fun keys(target: MetricTarget) = emptySet<MetricKey>()
    override fun focus(owner: Any, target: MetricTarget) { focused[owner] = target }
    override fun release(owner: Any) { focused.remove(owner) }
    override suspend fun read(request: MetricRequest): MetricAnswer {
        asked += request
        under++
        most = maxOf(most, under)
        try { delay(takes) } finally { under-- }
        if (fails) throw IllegalArgumentException("The server did not answer.")
        return MetricAnswer(historyFailed = historyFails, bands = request.keys.associateWith {
            MetricBand(doubleArrayOf(request.from, request.to), doubleArrayOf(1.0, asked.size.toDouble()))
        })
    }
}

class MetricSectionTest {
    private val node = MetricTarget.Node("node-a")
    private val key = MetricKey(node, Metric.Cpu)
    private val data = FakeMetrics()
    private var now = NOW

    private fun section(pace: Long, preset: MetricTimePreset = MetricTimePreset.Min30, retry: (Int) -> Long = ::historyRetryPause) =
        MetricSection(data, preset, { now }, retry) { pace }
    private fun plan(id: String = "a", targets: List<MetricTarget> = listOf(node), compare: Boolean = false) =
        SectionPlan(id, targets, if (compare) listOf(key) else emptyList()) { _, _ -> listOf(key) }

    /** The test is the UI thread here: Compose sends its changes only when told to. */
    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val changes = launch { while (true) { Snapshot.sendApplyNotifications(); delay(2) } }
        try { withTimeout(20_000) { block() } } finally { changes.cancel() }
    }
    private suspend fun until(what: () -> Boolean) = withTimeout(10_000) { while (!what()) delay(2) }
    private fun CoroutineScope.shown(section: MetricSection): Job = launch { section.follow() }

    @Test fun manySamplesNeverMakeTwoReadsAtOnceOrFasterThanThePace() = run {
        data.takes = 25
        val section = section(pace = 100)
        section.show(plan())
        val job = shown(section)
        val started = System.nanoTime()
        repeat(100) { data.feed.update { it.copy(version = it.version + 1) }; delay(5) }
        val took = (System.nanoTime() - started) / 1_000_000
        job.cancelAndJoin()
        assertEquals(1, data.most, "one read at a time")
        assertTrue(data.asked.size in 2..(took / 100 + 2).toInt(), "${data.asked.size} reads in $took ms")
    }

    @Test fun aNewRangeIsReadAtOnceAndTheOldAnswerStaysUntilThen() = run {
        val section = section(pace = 600_000)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        val first = section.answer
        assertEquals(1, data.asked.size)
        data.takes = 60
        section.view.selectPreset(MetricTimePreset.Hour6)
        until { data.asked.size == 2 }
        assertEquals(first, section.answer, "the last answer stays on screen while the next one is read")
        until { section.answer != first }
        assertEquals(6 * 3600.0, section.answer!!.span)
        job.cancelAndJoin()
    }

    @Test fun nothingIsReadBeforeOrAfterItIsShown() = run {
        val section = section(pace = 5)
        section.show(plan(targets = listOf(MetricTarget.Inside(node), node)))
        delay(30)
        assertTrue(data.asked.isEmpty() && data.focused.isEmpty())
        val job = shown(section)
        until { section.answer != null }
        assertEquals(listOf(MetricTarget.Inside(node), node), data.focused.values.toList(), "the most important target is the last one")
        job.cancelAndJoin()
        assertTrue(data.focused.isEmpty(), "leaving the page releases its targets")
        val reads = data.asked.size
        repeat(10) { data.feed.update { it.copy(version = it.version + 1) }; delay(5) }
        assertEquals(reads, data.asked.size, "a page that is not shown reads nothing")
    }

    @Test fun anotherPlanIsReadAtOnceAndMovesTheFocus() = run {
        val section = section(pace = 600_000)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        val first = section.answer
        section.show(plan("b", listOf(MetricTarget.Inside(node))))
        assertEquals(first, section.answer, "the page does not go blank in between")
        until { data.asked.size == 2 && data.focused.values.toList() == listOf(MetricTarget.Inside(node)) }
        section.show(plan())
        // The same plan with a newer inventory is no reason to read.
        repeat(5) { section.show(plan()); delay(5) }
        assertEquals(2, data.asked.size)
        job.cancelAndJoin()
    }

    @Test fun aLiveWindowMovesOnWithItsSamples() = run {
        val section = section(pace = 10)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        now += 20
        data.feed.update { it.copy(version = it.version + 1, newest = now - 5) }
        until { section.view.to == now }
        until { section.answer!!.askedTo == now }
        assertTrue(section.answer!!.askedFrom < section.view.from, "a little more than the window is read")
        section.view.pauseLive()
        until { !section.answer!!.live }
        now += 20
        val reads = data.asked.size
        delay(40)
        assertEquals(NOW + 20, section.view.to, "a paused window stays")
        assertEquals(reads, data.asked.size)
        job.cancelAndJoin()
    }

    @Test fun aFailedReadKeepsWhatIsKnownAndSaysWhy() = run {
        val section = section(pace = 10)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        data.fails = true
        data.feed.update { it.copy(version = it.version + 1) }
        until { section.answer?.error != null }
        assertEquals("The server did not answer.", section.answer!!.error)
        assertNotNull(section.answer!!.bands[key])
        data.fails = false
        data.feed.update { it.copy(version = it.version + 1) }
        until { section.answer?.error == null }
        job.cancelAndJoin()
    }

    @Test fun theWindowBeforeLiesOverThisOne() = run {
        val section = section(pace = 600_000)
        section.show(plan(compare = true))
        val job = shown(section)
        until { section.answer?.earlier?.isNotEmpty() == true }
        assertEquals(NOW - 3600, data.asked[1].from)
        assertEquals(NOW - 1800, section.answer!!.earlier.getValue(key).times.first(), "moved forward by one window")
        assertEquals(1, data.most)
        // A month earlier than a month would come from much coarser rows.
        section.view.selectPreset(MetricTimePreset.Month)
        until { section.answer?.earlierBy == MetricTimePreset.Month.seconds }
        assertTrue(section.answer!!.earlier.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun nowFollowsTheClockOfTheServer() = run {
        data.feed.value = data.feed.value.copy(newest = NOW + 295, serverAhead = 300.0)
        val section = section(pace = 10)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        assertEquals(NOW + 300, section.answer!!.askedTo)
        job.cancelAndJoin()
    }

    @Test fun anOutageDoesNotStopTheClock() = run {
        // The last sample is ten minutes old and both clocks agree: the server is silent, not behind.
        data.feed.value = data.feed.value.copy(newest = NOW - 600)
        val section = section(pace = 10)
        section.show(plan())
        val job = shown(section)
        until { section.answer != null }
        assertEquals(NOW, section.answer!!.askedTo)
        assertEquals(NOW, section.view.to)
        job.cancelAndJoin()
        val band = MetricBand(DoubleArray(60) { NOW - 1200 + it * 10 }, DoubleArray(60) { .5 })
        val (latest, peak) = nowAndPeak(band, MetricUnit.Fraction, section.view)!!
        assertEquals(formatMetric(null, MetricUnit.Fraction), latest, "the figure above the charts does not call it the present value")
        assertEquals("50%", peak)
    }

    @Test fun aPausedWindowIsReadAgainUntilItsHistoryIsThere() = run {
        val pauses = ArrayList<Int>()
        val section = section(pace = 600_000) { failures -> pauses += failures; 20L }
        section.view.setCustomRange(NOW - 7200, NOW - 3600)
        data.historyFails = true
        section.show(plan())
        val job = shown(section)
        until { data.asked.size >= 4 }
        assertEquals(listOf(1, 2, 3), pauses.distinct().take(3), "every failure makes the pause longer")
        data.historyFails = false
        until { section.answer?.failures == 0 }
        val reads = data.asked.size
        delay(80)
        assertEquals(reads, data.asked.size, "a whole answer is not asked for again")
        job.cancelAndJoin()
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 300_000L, 300_000L), listOf(1, 2, 3, 6, 50).map(::historyRetryPause))
    }

    @Test fun theMarginNeverAsksForACoarserHistory() {
        assertEquals(60.0, readMargin(1800.0, 1800.0, live = true))
        assertEquals(450.0, readMargin(1800.0, 1800.0, live = false))
        assertTrue(readMargin(3600.0, 3600.0, live = false) <= 110.0, "beyond the hour Proxmox answers from half-hour rows")
        assertTrue(readMargin(3600.0, 3710.0, live = false) >= 0.0)
        assertEquals(2 * 31_536_000 * .25, readMargin(2.0 * 31_536_000, 2.0 * 31_536_000, live = false), 1.0)
        assertEquals(listOf(2_000L, 5_000L, 30_000L), listOf(1800.0, 6 * 3600.0, 86_400.0).map(::sectionPace))
    }

    @Test fun anAnswerWithoutValuesIsEmpty() {
        val gap = MetricBand(doubleArrayOf(1.0), doubleArrayOf(Double.NaN))
        fun answer(vararg bands: MetricBand) = SectionAnswer(bands.associateBy { MetricKey(node, Metric.Cpu, it.hashCode().toString()) }, null, null,
            0.0, 1.0, 0.0, 1.0, true, 1, null)
        assertTrue(answer().empty && answer(gap).empty)
        assertEquals("No values yet. The first ones arrive in a few seconds, and the charts fill up from there.", arrivalText(answer(gap), true, "This guest"))
        assertTrue(arrivalText(answer(gap), false, "This guest")!!.startsWith("This guest is not running"))
        assertNull(arrivalText(answer(MetricBand(doubleArrayOf(1.0), doubleArrayOf(0.0))), true, "This guest"))
    }
}
