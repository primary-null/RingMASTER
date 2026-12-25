package local.ringleader.desktop.metrics.pages

import kotlin.math.abs
import local.ringleader.core.Guest
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.SteadyRanking
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.ChartShape
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.SeriesStyle
import local.ringleader.desktop.metrics.computeBandStats
import local.ringleader.desktop.metrics.findNearestIndex

internal const val TOP_GUESTS = 5
/** A window that is not in the app's memory takes one or two history reads for each guest, so only the likely ones are asked. */
private const val GUESTS_FROM_HISTORY = 12
private const val GUESTS_FROM_MEMORY = 200
private const val MEMORY_SPAN = 1800.0

/** The running guests of a node whose CPU is worth reading for this window, the busiest right now first. */
internal fun cpuCandidates(guests: List<Guest>, node: String, span: Double, mode: MetricFeedMode): List<Guest> =
    guests.filter { it.node == node && it.scope.isEmpty() && !it.template && it.status.equals("running", ignoreCase = true) }
        .sortedByDescending { (it.metrics?.cpuFraction ?: 0.0) * (it.metrics?.maxCpu ?: 1.0) }
        .take(if (mode == MetricFeedMode.Export && span <= MEMORY_SPAN) GUESTS_FROM_MEMORY else GUESTS_FROM_HISTORY)

/** The step of [band] around its sample [i]. */
private fun stepAt(band: MetricBand, i: Int): Double = band.stretches.firstOrNull { band.times[i] in it.from..it.to }?.step?.takeIf { it > 0 }
    ?: maxOf(if (i > 0) band.times[i] - band.times[i - 1] else 0.0, if (i < band.size - 1) band.times[i + 1] - band.times[i] else 0.0)

/** The sample of [band] that stands for [time]: the nearest one, if it is not further away than its own step reaches. -1 when there is none. */
private fun sampleFor(band: MetricBand, time: Double): Int {
    val i = findNearestIndex(band.times, time)
    return if (i >= 0 && abs(band.times[i] - time) <= maxOf(stepAt(band, i) * .75, .5)) i else -1
}

/** The moments of all [bands] together. Samples of one round that are a little apart count as one moment. */
internal fun commonTimes(bands: List<MetricBand>): DoubleArray {
    val all = bands.flatMap { band -> (0 until band.size).map { band.times[it] to stepAt(band, it) } }.sortedBy { it.first }
    val out = ArrayList<Double>()
    for ((time, step) in all) if (out.isEmpty() || time - out.last() >= maxOf(step * .5, 1e-3)) out += time
    return out.toDoubleArray()
}

/** [band] at [times], so lines can be laid on top of each other. Each value is a real sample; where there is none stays a gap. */
internal fun MetricBand.at(times: DoubleArray, scale: Double = 1.0): MetricBand {
    val at = IntArray(times.size) { sampleFor(this, times[it]) }
    fun pick(from: DoubleArray) = DoubleArray(times.size) { if (at[it] < 0) Double.NaN else from[at[it]] * scale }
    return MetricBand(times, pick(avg), min?.let(::pick), max?.let(::pick), stretches)
}

/** A guest and its CPU in cores. */
internal class GuestCpu(val guest: Guest, val band: MetricBand)

/** The [most] guests that used the most CPU on average from [from] to [to]. [ranking] keeps two close ones from trading places. */
internal fun topGuests(all: List<GuestCpu>, ranking: SteadyRanking<ResourceId>, from: Double, to: Double, most: Int = TOP_GUESTS): List<GuestCpu> {
    val used = all.associateBy { it.guest.resource }
    val order = ranking.rank(used.mapValues { (_, it) -> computeBandStats(it.band, from, to).avg ?: 0.0 })
    return order.take(most).mapNotNull(used::get)
}

/**
 * Who uses the CPU of a node: the biggest guests, and one quiet band for everyone else. That last one is what the node
 * itself measured beyond the guests shown, so the top of the stack is the node's whole load and the host is in it too. Without
 * a node measurement it is the sum of the other guests that were read. [name] is what the app calls a guest.
 */
internal fun cpuByGuest(
    bands: Map<MetricKey, MetricBand>, node: MetricTarget.Node, guests: List<Guest>, threads: Int?, ranking: SteadyRanking<ResourceId>,
    from: Double, to: Double, name: (Guest) -> String,
): SectionChart? {
    val all = guests.mapNotNull { guest ->
        SectionBands(MetricTarget.Guest(guest.resource), bands).of(Metric.CpuCores)?.let { GuestCpu(guest, it) }
    }.ifEmpty { return null }
    val top = topGuests(all, ranking, from, to)
    val times = commonTimes(top.map { it.band })
    val lines = top.map { it.band.at(times) }
    val whole = if (threads == null) null else SectionBands(node, bands).of(Metric.Cpu)?.at(times, threads.toDouble())
    val rest = if (whole != null) DoubleArray(times.size) { i ->
        val shown = lines.sumOf { line -> line.avg[i].takeIf { it.isFinite() } ?: 0.0 }
        whole.avg[i].let { if (it.isFinite()) maxOf(0.0, it - shown) else Double.NaN }
    } else {
        val shown = top.mapTo(HashSet()) { it.guest.resource }
        val others = all.filter { it.guest.resource !in shown }.map { it.band.at(times) }
        DoubleArray(times.size) { i -> others.map { it.avg[i] }.filter { it.isFinite() }.let { if (it.isEmpty()) Double.NaN else it.sum() } }
    }
    val series = top.mapIndexed { i, it -> ChartSeries(it.guest.id.toString() + it.guest.kind, name(it.guest), SeriesPalette.color(i), lines[i]) } +
        listOfNotNull(MetricBand(times, rest, stretches = top.first().band.stretches).takeIf { it.hasValue() }?.let {
            ChartSeries("rest", if (whole != null) "Other guests and host" else "Other guests", SeriesPalette.muted, it, SeriesStyle.Muted)
        })
    return SectionChart("guests", "Who is using the CPU", MetricUnit.Cores, series, "cores in use" + (threads?.let { ", of $it" } ?: ""),
        ChartShape.Stacked, wide = true)
}
