package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import local.ringleader.core.Workspace
import local.ringleader.core.historySeconds
import local.ringleader.core.historyTimeframes
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.HistoryPreference
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.metrics.MetricTimeView

/** Where the metric sections read from, and the time they take as now (epoch seconds). */
internal class MetricPageSource(val data: MetricData, val clock: () -> Double = { System.currentTimeMillis() / 1000.0 })

/**
 * Null in the app: every section then reads its own workspace. Only the website demo and the picture tests put a sample
 * here, so an open connection can never be drawn with made-up numbers.
 */
internal val LocalMetricPageSource = staticCompositionLocalOf<MetricPageSource?> { null }

/** The source of the sections of [workspace]. */
@Composable internal fun metricPageSource(workspace: Workspace): MetricPageSource {
    val given = LocalMetricPageSource.current
    return remember(workspace, given) { given ?: MetricPageSource(workspace.metrics) }
}

/**
 * What a section shows. [id] tells two plans apart; a plan with the same id is the same view with a newer inventory.
 * [targets] are read more often while they are shown, the most important one last. [keys] is asked before every read,
 * because disks, cards and sensors turn up with their first sample. [compare] is also read one window earlier.
 */
internal class SectionPlan(
    val id: String,
    val targets: List<MetricTarget>,
    val compare: List<MetricKey> = emptyList(),
    val keys: (data: MetricData, span: Double) -> List<MetricKey>,
)

/** The newest answer of one plan, and the window it was asked for. */
internal data class SectionAnswer(
    val bands: Map<MetricKey, MetricBand>,
    val note: String?,
    val error: String?,
    val askedFrom: Double, val askedTo: Double, val margin: Double, val span: Double, val live: Boolean,
    val version: Long, val newest: Double?,
    /** Bands of the window before this one, moved forward by [earlierBy] seconds so they lie over it. */
    val earlier: Map<MetricKey, MetricBand> = emptyMap(), val earlierBy: Double = 0.0, val earlierAt: Double = Double.NEGATIVE_INFINITY,
    /** How many times in a row this window could not be read in full. */
    val failures: Int = 0,
) {
    val empty get() = bands.values.none { band -> band.avg.any { it.isFinite() } }
}

/** How long a live window waits between two reads. */
internal fun sectionPace(span: Double): Long = when {
    span >= 86_400.0 -> 30_000L
    span > 3_600.0 -> 5_000L
    else -> 2_000L
}

/** The window before a longer one than this is not read: Proxmox would have to answer from much coarser rows. */
private const val COMPARE_SPAN = 7 * 86_400.0
private const val LIVE_MARGIN = 60.0
/** The reader accepts a timeframe a little beyond its end (two minutes); some of that is left for a slow answer. */
private const val TIMEFRAME_SLACK = 110.0
/**
 * How much to read before the window. Reading past the end of a Proxmox timeframe would make the whole answer coarser, so
 * the margin stops there.
 */
internal fun readMargin(span: Double, age: Double, live: Boolean): Double {
    val wanted = if (live) minOf(LIVE_MARGIN, span * .1) else span * .25
    val reach = historyTimeframes.map { historySeconds(it) + TIMEFRAME_SLACK }.firstOrNull { it >= age } ?: return wanted
    return minOf(wanted, reach - age)
}

/** The same line, [by] seconds later. */
internal fun MetricBand.later(by: Double) = MetricBand(DoubleArray(size) { times[it] + by }, avg, min, max,
    stretches.map { it.copy(from = it.from + by, to = it.to + by) })

/**
 * The time window of one metric section and the answers for it. While [follow] runs it keeps the section's targets in
 * focus, moves a live window on, and reads again when the window changes or new samples arrive: one read at a time, never
 * faster than [pace], and the last answer stays until the next one is there. Use it on the UI dispatcher.
 */
@Stable
internal class MetricSection(
    private val data: MetricData,
    preset: MetricTimePreset = HistoryPreference.preset,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 },
    private val retryPause: (failures: Int) -> Long = ::historyRetryPause,
    private val pace: (span: Double) -> Long = ::sectionPace,
) {
    val view = MetricTimeView(preset) { now() }

    /** Only another id is a change: the pages hand over a new plan with every inventory. */
    private var shown by mutableStateOf<String?>(null)
    private var plan: SectionPlan? = null
    private val answers = mutableStateMapOf<String, SectionAnswer>()
    private var latest by mutableStateOf<SectionAnswer?>(null)
    /** For the plan on screen. Until it has one of its own, the last answer of the section stands in: it may have most of it. */
    val answer: SectionAnswer? get() = shown?.let { answers[it] } ?: latest

    private val owners = ArrayList<Any>()
    private val readAt = HashMap<String, Long>()

    /** Samples carry the server's time, so "now" is the server's. An old sample does not move it: it is only old. */
    private fun now() = clock() + data.feed.value.serverAhead

    fun show(plan: SectionPlan) {
        this.plan = plan
        shown = plan.id
    }

    suspend fun follow() {
        try {
            coroutineScope {
                val wake = Channel<Unit>(Channel.CONFLATED)
                launch { snapshotFlow { shown }.map { plan?.targets.orEmpty() }.distinctUntilChanged().collect(::focus) }
                launch { snapshotFlow { view.preset }.collect { if (it != null) HistoryPreference.preset = it } }
                launch { snapshotFlow { listOf(shown, view.from, view.to, view.live) }.collect { wake.trySend(Unit) } }
                launch { data.feed.collect { wake.trySend(Unit) } }
                while (true) {
                    val wait = step()
                    if (wait == null) wake.receive() else withTimeoutOrNull(wait) { wake.receive() }
                }
            }
        } finally {
            owners.forEach(data::release)
            owners.clear()
        }
    }

    private fun focus(targets: List<MetricTarget>) {
        owners.forEach(data::release)
        owners.clear()
        for (target in targets) data.focus(Any().also { owners += it }, target)
    }

    /** Reads when it is time to. Returns the milliseconds to wait before looking again; null waits for a change. */
    private suspend fun step(): Long? {
        val plan = plan ?: return null
        val pause = pace(view.span)
        val last = answers[plan.id]
        if (last != null && !moved(last)) {
            val since = System.nanoTime() / 1_000_000 - (readAt[plan.id] ?: 0L)
            // New samples bring a live window on. A paused one would keep its hole for good.
            if (!view.live && last.failures > 0) {
                val wait = retryPause(last.failures) - since
                if (wait > 0) return wait
                return readThenWait(plan, last)
            }
            val left = pause - since
            if (left > 0) return left
            val version = data.feed.value.version
            if (!view.live && (last.newest ?: Double.NEGATIVE_INFINITY) >= view.to) return null
            if (version == last.version) {
                view.tick(now())
                return if (view.live) pause else null
            }
        }
        return readThenWait(plan, last)
    }

    private suspend fun readThenWait(plan: SectionPlan, last: SectionAnswer?): Long {
        read(plan, last)
        val failures = answers[plan.id]?.failures ?: 0
        return if (!view.live && failures > 0) retryPause(failures) else pace(view.span)
    }

    /** The window shows, or is about to show, a time [last] was not asked for, or it asks for another resolution. */
    private fun moved(last: SectionAnswer): Boolean {
        if (abs(view.span - last.span) > 1.0 || view.live != last.live) return true
        if (view.live) return view.from < last.askedFrom || view.to > last.askedTo + LIVE_MARGIN
        return view.from - last.askedFrom < last.margin / 2 || last.askedTo - view.to < last.span * .1
    }

    private suspend fun read(plan: SectionPlan, last: SectionAnswer?) {
        val live = view.live
        val preset = view.preset
        val span = if (live) preset?.seconds ?: view.span else view.span
        val now = now()
        val to = if (live) now else view.to
        val from = to - span
        val feed = data.feed.value
        val margin = readMargin(span, now - from, live)
        val askedTo = if (live) to else to + span * .25
        val failures = 1 + if (last == null || moved(last)) 0 else last.failures
        val next = try {
            val answer = data.read(MetricRequest(plan.keys(data, span), from - margin, askedTo))
            SectionAnswer(answer.bands, answer.note, null, from - margin, askedTo, margin, span, live, feed.version, feed.newest,
                failures = if (answer.historyFailed) failures else 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // What is known stays on screen, with the reason why it does not go on.
            SectionAnswer(last?.bands.orEmpty(), last?.note, e.message ?: "The values could not be read.", from - margin, askedTo, margin, span, live,
                feed.version, feed.newest, failures = failures)
        }.let { if (last == null) it else it.copy(earlier = last.earlier, earlierBy = last.earlierBy, earlierAt = last.earlierAt) }
        readAt[plan.id] = System.nanoTime() / 1_000_000
        // The window moves on together with its samples, so the newest stretch is never drawn empty first.
        if (live && view.live && view.preset == preset) view.tick(now)
        answers[plan.id] = next
        latest = next
        if (next.error == null) compare(plan, next, from, span)
    }

    /** Reads the window before this one, much less often: it is only there to compare with. */
    private suspend fun compare(plan: SectionPlan, answer: SectionAnswer, from: Double, span: Double) {
        if (plan.compare.isEmpty()) return
        val fresh = abs(answer.earlierBy - span) <= 1.0 && abs(from - answer.earlierAt) < maxOf(span / 30, 10.0)
        if (fresh) return
        val earlier = if (span > COMPARE_SPAN) emptyMap() else try {
            data.read(MetricRequest(plan.compare, from - span, from + maxOf(span / 20, 20.0))).bands.mapValues { it.value.later(span) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the comparison is missing. The charts themselves have what they need, and say so if they do not.
            if (abs(answer.earlierBy - span) <= 1.0) answer.earlier else emptyMap()
        }
        answers[plan.id] = answer.copy(earlier = earlier, earlierBy = span, earlierAt = from)
    }
}

/** A section over [source] that follows its plan as long as it is on screen. [key] is what it shows: another one starts afresh. */
@Composable internal fun rememberMetricSection(source: MetricPageSource, key: Any?, plan: SectionPlan): MetricSection {
    val section = remember(source, key) { MetricSection(source.data, clock = source.clock).also { it.show(plan) } }
    SideEffect { section.show(plan) }
    LaunchedEffect(section) { section.follow() }
    return section
}
