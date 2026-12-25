package local.ringleader.core.metrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.historySeconds
import local.ringleader.core.historyTimeframes

/**
 * True: an rrddata row's time is the start of the step its average covers. RRDtool's `fetch` hands Proxmox the start of the
 * first step and Proxmox adds one step per row, which points this way, but it has not been confirmed on a real server. It
 * decides only which rows are left out next to local samples, never where a row is drawn. Set it to false if a check shows
 * that the time is the end of the step.
 */
internal const val RRD_TIME_STARTS_STEP = true
/** Proxmox keeps nothing finer than one-minute averages, so the highest one of a single minute says nothing more. */
private const val RRD_FINEST_STEP = 60.0
private const val HISTORY_FRESH_SECONDS = 60.0
/** A read that failed is tried again sooner, but not on every redraw. */
private const val HISTORY_FAILED_SECONDS = 10.0
private const val HISTORY_READS_AT_ONCE = 2
/** A range a little over one hour still fits the hour's rows. */
private const val HISTORY_SLACK_SECONDS = 120.0

/** One rrddata read: the target, the timeframe and the consolidation. A refusal or failure is the section's error. */
internal typealias HistoryRead = suspend (MetricTarget, String, String) -> InspectionSection<List<HistoryPoint>>

/** The smallest Proxmox timeframe that reaches [seconds] back. */
internal fun historyTimeframe(seconds: Double): String =
    historyTimeframes.firstOrNull { historySeconds(it) + HISTORY_SLACK_SECONDS >= seconds } ?: historyTimeframes.last()

/** The span of time an rrddata row stands for. */
internal fun rrdSpan(rows: MetricRows, i: Int): ClosedFloatingPointRange<Double> =
    if (RRD_TIME_STARTS_STEP) rows.time(i)..rows.time(i) + rows.step(i) else rows.time(i) - rows.step(i)..rows.time(i)

private fun field(vararg names: String): (HistoryPoint) -> Double? = { row -> names.firstNotNullOfOrNull { row.values[it] } }

/** Proxmox's own name for a value, or null when it keeps no history of it. Rates are already per second there. */
internal fun historyField(key: MetricKey): ((HistoryPoint) -> Double?)? {
    if (key.instance != null) return null
    if (key.target.cluster.isNotEmpty()) return datacenterField(key)
    return when (val target = key.target) {
        is MetricTarget.Storage -> when (key.metric) {
            Metric.DiskUsed -> field("used")
            Metric.DiskTotal -> field("total")
            else -> null
        }
        is MetricTarget.Node -> when (key.metric) {
            Metric.CpuWait -> field("iowait")
            Metric.Load1 -> field("loadavg")
            Metric.MemoryUsed -> field("memused", "mem")
            Metric.MemoryTotal -> field("memtotal", "maxmem")
            Metric.MemoryAvailable -> field("memavailable")
            Metric.ZfsCache -> field("arcsize")
            Metric.SwapUsed -> field("swapused")
            Metric.SwapTotal -> field("swaptotal")
            Metric.DiskUsed -> field("rootused")
            Metric.DiskTotal -> field("roottotal")
            else -> sharedField(key.metric)
        }
        is MetricTarget.Guest -> when (key.metric) {
            Metric.MemoryUsed -> field("mem")
            Metric.MemoryTotal -> field("maxmem")
            Metric.MemoryHost -> field("memhost")
            Metric.DiskRead -> field("diskread")
            Metric.DiskWrite -> field("diskwrite")
            // Proxmox writes 0 for a VM's used space because it does not know it.
            Metric.DiskUsed -> if (target.resource.kind == "VM") null else field("disk")
            Metric.DiskTotal -> field("maxdisk")
            else -> sharedField(key.metric)
        }
        else -> null
    }
}

private fun sharedField(metric: Metric): ((HistoryPoint) -> Double?)? = when (metric) {
    Metric.Cpu -> field("cpu")
    Metric.CpuCores -> { row -> row.values["cpu"]?.let { cpu -> row.values["maxcpu"]?.let { cpu * it } } }
    Metric.NetIn -> field("netin")
    Metric.NetOut -> field("netout")
    Metric.PressureCpuSome -> field("pressurecpusome")
    Metric.PressureCpuFull -> field("pressurecpufull")
    Metric.PressureIoSome -> field("pressureiosome")
    Metric.PressureIoFull -> field("pressureiofull")
    Metric.PressureMemorySome -> field("pressurememorysome")
    Metric.PressureMemoryFull -> field("pressurememoryfull")
    else -> null
}

/** Proxmox's history of one target over one timeframe, ready to be cut into lines. */
internal class ServerHistory(averages: List<HistoryPoint>, highest: List<HistoryPoint>?, val error: String?) {
    private val rows = averages.filter { it.time.isFinite() }.distinctBy { it.time }.sortedBy { it.time }
    private val highest = highest?.associateBy { it.time }
    private val times = DoubleArray(rows.size) { rows[it].time }
    /** One answer can hold coarse rows and then fine ones, so every row has its own step. */
    private val usual = usualSteps(times, times.size) { MetricSource.ServerHistory }

    private fun apart(i: Int) = times[i + 1] - times[i]
    private fun step(i: Int): Double = when {
        rows.size < 2 -> RRD_FINEST_STEP
        i == rows.size - 1 -> minOf(apart(i - 1), usual[i - 1])
        RRD_TIME_STARTS_STEP || i == 0 -> minOf(apart(i), usual[i])
        else -> minOf(apart(i - 1), usual[i - 1])
    }

    /**
     * The rows of [key] from [from] to [to]; a row the server has no value for is a gap. A step that has not ended [now] is
     * left out: its average is not final. Null when there is no value at all.
     */
    fun rows(key: MetricKey, from: Double, to: Double, now: Double): MetricRows? {
        val field = historyField(key) ?: return null
        val out = MetricRows(rows.size)
        for (i in rows.indices) {
            if (times[i] < from || times[i] > to) continue
            val step = step(i)
            if ((if (RRD_TIME_STARTS_STEP) times[i] + step else times[i]) > now) continue
            val value = field(rows[i])?.takeIf { it.isFinite() } ?: Double.NaN
            val top = if (step <= RRD_FINEST_STEP) null else highest?.get(times[i])?.let(field)?.takeIf { it.isFinite() && it >= value }
            out.add(times[i], value, step, MetricSource.ServerHistory, max = top ?: Double.NaN)
            if (i < usual.size && apart(i) > METRIC_GAP_STEPS * usual[i]) out.gap(times[i] + apart(i) / 2, step, MetricSource.ServerHistory)
        }
        return out.takeIf { it.hasValues() }
    }
}

/** Reads and remembers Proxmox's own history. Everyone who asks for one target and timeframe shares one read. UI dispatcher only. */
internal class ServerHistoryBands(
    private val read: HistoryRead,
    private val clock: () -> Double,
    private val slots: Semaphore,
    /** The timeframes that hold one-minute averages, whose highest values say nothing more. */
    private val minutes: Set<String>,
    /** Spreads the reads out, or null to send each as soon as there is a slot for it. */
    private val pace: HistoryPace? = null,
) {
    constructor(read: HistoryRead, clock: () -> Double) :
        this(read, clock, Semaphore(HISTORY_READS_AT_ONCE), setOf("hour"), HistoryPace(clock))

    private class Entry { val busy = Mutex(); var at = 0.0; var answer: ServerHistory? = null }

    private var entries = HashMap<Pair<MetricTarget, String>, Entry>()

    suspend fun history(target: MetricTarget, timeframe: String): ServerHistory {
        val entry = entries.getOrPut(target to timeframe) { Entry() }
        return entry.busy.withLock {
            entry.fresh() ?: ask(target, timeframe).also { entry.answer = it; entry.at = clock() }
        }
    }

    /** The answer is still good: asking for it sends nothing. */
    fun knows(target: MetricTarget, timeframe: String): Boolean = entries[target to timeframe]?.fresh() != null

    private fun Entry.fresh(): ServerHistory? =
        answer?.takeIf { clock() - at in 0.0..<(if (it.error == null) freshSeconds() else HISTORY_FAILED_SECONDS) }

    /** At least as long as it takes to read every entry twice over, or a long list would start again before it is through. */
    private fun freshSeconds(): Double =
        if (pace == null) HISTORY_FRESH_SECONDS else maxOf(HISTORY_FRESH_SECONDS, entries.size * 2 * HISTORY_PACE_SECONDS)

    private suspend fun ask(target: MetricTarget, timeframe: String): ServerHistory {
        val average = one(target, timeframe, "AVERAGE")
        val highest = if (timeframe in minutes || average.value.isNullOrEmpty()) null else one(target, timeframe, "MAX").value
        return ServerHistory(average.value.orEmpty(), highest, average.error)
    }

    private suspend fun one(target: MetricTarget, timeframe: String, cf: String): InspectionSection<List<HistoryPoint>> = slots.withPermit {
        pace?.turn()
        try { read(target, timeframe, cf) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { InspectionSection(error = e.message ?: "Unavailable") }
    }

    /** Forgets answers nobody can use any more, so a long session does not collect them. */
    fun tidy() {
        val now = clock()
        val fresh = freshSeconds()
        entries.values.removeIf { !it.busy.isLocked && now - it.at > fresh }
    }

    /** A new session: a read still under way ends up in an entry nobody looks at. */
    fun clear() { entries = HashMap() }
}
