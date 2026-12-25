@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Dismiss
import local.ringleader.desktop.LocalAppHost
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechDialog
import local.ringleader.desktop.color
import local.ringleader.desktop.metrics.ChartLimit
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.ChartShape
import local.ringleader.desktop.metrics.ChartSpan
import local.ringleader.desktop.metrics.MetricChart
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.MetricToolbar
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.SeriesStyle
import local.ringleader.desktop.metrics.computeBandStats
import local.ringleader.desktop.metrics.outOfDate
import local.ringleader.desktop.metrics.formatMetric

/** Between the name of a disk, card or sensor and what the line shows of it, in a series id. */
private const val PART = '|'
/** More disks, ports or sensors than this are unreadable in a small chart. The large view shows them all. */
private const val MOST_INSTANCES = 8

/** One chart of a section, ready to draw. It is made once for every answer. */
@Immutable
internal class SectionChart(
    val id: String, val title: String, val unit: MetricUnit, val series: List<ChartSeries>, val note: String? = null,
    val shape: ChartShape = ChartShape.Lines, val limits: List<ChartLimit> = emptyList(), val ceiling: Double? = null, val wide: Boolean = false,
    /** Lines that are only in the CSV file, such as a capacity that is drawn as a limit. */
    val exported: List<ChartSeries> = emptyList(),
    val exportedUnit: MetricUnit = unit,
)

/** One figure above the charts. */
@Immutable
internal class SectionFigure(val label: String, val value: String, val detail: String, val tone: MetricTone = MetricTone.Neutral)

/** The bands of one target in an answer. A band without a single value counts as missing. */
internal class SectionBands(private val target: MetricTarget, private val bands: Map<MetricKey, MetricBand>) {
    fun of(metric: Metric, instance: String? = null): MetricBand? = bands[MetricKey(target, metric, instance)]?.takeIf { it.hasValue() }

    /** The names of the disks, cards, cores or sensors with a value for any of [metrics], in the order a person counts. */
    fun instances(vararg metrics: Metric): List<String> = bands.keys.asSequence()
        .filter { it.target == target && it.metric in metrics && it.instance != null && bands.getValue(it).hasValue() }
        .mapNotNull { it.instance }.distinct().sortedWith(countingOrder).toList()
}

internal fun MetricBand.hasValue(): Boolean = avg.any { it.isFinite() }
internal fun MetricBand.peak(): Double = maxOf(avg.maxFinite(), max?.maxFinite() ?: 0.0)
private fun DoubleArray.maxFinite(): Double = fold(0.0) { top, v -> if (v.isFinite() && v > top) v else top }
internal fun MetricBand.newestValue(): Double? = avg.lastOrNull { it.isFinite() }

private val nameParts = Regex("\\d+|\\D+")

/** scsi2 before scsi10. */
internal val countingOrder: Comparator<String> = Comparator { a, b ->
    val left = nameParts.findAll(a).map { it.value }.toList()
    val right = nameParts.findAll(b).map { it.value }.toList()
    for (i in 0 until minOf(left.size, right.size)) {
        val x = left[i].toLongOrNull()
        val y = right[i].toLongOrNull()
        val order = if (x != null && y != null) x.compareTo(y) else left[i].compareTo(right[i], ignoreCase = true)
        if (order != 0) return@Comparator order
    }
    left.size.compareTo(right.size).takeIf { it != 0 } ?: a.compareTo(b)
}

/** The colour of the disk or port at [index] of its list. The same one has the same colour in every chart of the section. */
internal fun instanceColor(index: Int) = SeriesPalette.color(index)

/** The second round through the colours is dashed, so two lines never look the same. */
internal fun instanceStyle(index: Int) = if (index / SeriesPalette.size % 2 == 0) SeriesStyle.Line else SeriesStyle.Dashed

/** One line for each of [names]. */
internal fun SectionBands.lines(metric: Metric, names: List<String>, label: (String) -> String = { it }): List<ChartSeries> =
    names.mapIndexedNotNull { i, name -> of(metric, name)?.let { ChartSeries("$name$PART", label(name), instanceColor(i), it, instanceStyle(i)) } }

/** Two lines for each of [names]: [up] above the zero line and [down] below it. */
internal fun SectionBands.mirrored(up: Metric, down: Metric, names: List<String>, upWord: String, downWord: String): List<ChartSeries> =
    names.flatMapIndexed { i, name ->
        listOfNotNull(
            of(up, name)?.let { ChartSeries("$name$PART$upWord", "$name $upWord", instanceColor(i), it, instanceStyle(i)) },
            of(down, name)?.let { ChartSeries("$name$PART$downWord", "$name $downWord", instanceColor(i), it, instanceStyle(i), below = true) })
    }

/** The capacity of something: a limit line while it stays the same, or a line of its own when it was changed. */
internal class Capacity(val limits: List<ChartLimit>, val series: List<ChartSeries>, val exported: List<ChartSeries>)

internal fun capacity(total: MetricBand?, word: String): Capacity {
    val values = total?.avg?.filter { it.isFinite() && it > 0 }.orEmpty()
    if (total == null || values.isEmpty()) return Capacity(emptyList(), emptyList(), emptyList())
    val steady = values.max() - values.min() <= values.max() * .001
    val line = listOf(ChartSeries("total", word, SeriesPalette.muted, total, SeriesStyle.Muted))
    return if (steady) Capacity(listOf(ChartLimit(values.last(), "$word ${formatMetric(values.last(), MetricUnit.Bytes)}")), emptyList(), line)
    else Capacity(emptyList(), line, emptyList())
}

/** [limit] is drawn when the values come near it. Otherwise it would press them flat against the axis, so it is only named. */
internal fun limitWorthDrawing(limit: Double, series: List<ChartSeries>, share: Double = .4): Boolean =
    (series.maxOfOrNull { it.band.peak() } ?: 0.0) >= limit * share

/** The chart with only its busiest disks, ports or sensors, and how many there are when some are left out. */
internal fun busiestPart(chart: SectionChart, most: Int = MOST_INSTANCES): Pair<SectionChart, Int?> {
    val groups = chart.series.filter { PART in it.id }.groupBy { it.id.substringBefore(PART) }
    if (chart.shape == ChartShape.Stacked || groups.size <= most) return chart to null
    val kept = groups.entries.sortedByDescending { (_, lines) -> lines.maxOf { it.band.peak() } }.take(most).mapTo(HashSet()) { it.key }
    return SectionChart(chart.id, chart.title, chart.unit, chart.series.filter { PART !in it.id || it.id.substringBefore(PART) in kept },
        chart.note, chart.shape, chart.limits, chart.ceiling, chart.wide, chart.exported, chart.exportedUnit) to groups.size
}

/** 10 s, 1 min, 30 min: a step as a person would say it. */
internal fun stepText(seconds: Double): String {
    val near = listOf(1, 2, 5, 10, 15, 20, 30, 60, 120, 300, 600, 1800, 3600, 10_800, 21_600, 43_200, 86_400, 604_800)
        .minBy { abs(it - seconds) }.takeIf { abs(it - seconds) <= it * .2 }?.toLong() ?: seconds.roundToLong().coerceAtLeast(1)
    return when {
        near < 60 -> "$near s"
        near < 3600 -> "${near / 60} min"
        near < 86_400 -> "${near / 3600} h"
        else -> "${near / 86_400} d"
    }
}

/** The resolution of what is on screen, the newest part first: "10 s, then 1 min". Null when nothing is. */
internal fun resolutionText(bands: List<MetricBand>, from: Double, to: Double): String? {
    val steps = bands.flatMap { it.stretches }.filter { it.to >= from && it.from <= to && it.step > 0 }
        .sortedByDescending { it.to }.map { stepText(it.step) }.distinct()
    return when {
        steps.isEmpty() -> null
        steps.size <= 3 -> steps.joinToString(", then ")
        else -> steps.first() + " to " + steps.last()
    }
}

/** What the toolbar says while the window is live: who measures, and how often. */
internal fun liveText(bands: Collection<MetricBand>): String {
    val newest: MetricStretch = bands.mapNotNull { it.stretches.lastOrNull() }.maxWithOrNull(compareBy({ it.to }, { -it.step })) ?: return "Live"
    return (if (newest.source == MetricSource.Engine) "Engine" else "Live") + ", " + stepText(newest.step)
}

/** "9 min", "48 s", "2 h 5 min". */
internal fun lengthText(seconds: Double): String {
    val s = seconds.roundToLong().coerceAtLeast(0)
    return when {
        s < 60 -> "$s s"
        s < 3600 -> "${(s + 30) / 60} min"
        else -> "${s / 3600} h" + (s % 3600 / 60).let { if (it == 0L) "" else " $it min" }
    }
}

/**
 * Task marks for a window: a task of a few seconds stays visible in a long one, and a label that would run into the one
 * before it is left out. The list under the toolbar names every task.
 */
internal fun placeSpans(spans: List<ChartSpan>, from: Double, to: Double): List<ChartSpan> {
    val width = to - from
    var free = Double.NEGATIVE_INFINITY
    return spans.filter { it.from <= to && (it.to ?: to) >= from }.sortedBy { it.from }.map { span ->
        val start = maxOf(span.from, from)
        val room = start >= free
        if (room) free = start + width * (.03 + .013 * span.label.length)
        span.copy(to = span.to?.let { maxOf(it, span.from + width / 300) }, label = if (room) span.label else "")
    }
}

/** The figures over the charts, in as many columns as fit. */
@Composable internal fun SectionFigures(figures: List<SectionFigure>) {
    if (figures.isEmpty()) return
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = (maxWidth / (150.dp * scale)).toInt().coerceIn(1, figures.size)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            figures.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { Figure(it, Modifier.weight(1f)) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable private fun Figure(figure: SectionFigure, modifier: Modifier) =
    Column(modifier.semantics(mergeDescendants = true) {}.border(1.dp, Tech.Edge, Tech.Control).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(figure.label, fontSize = 11.sp, lineHeight = 14.sp, color = Tech.Muted)
        Text(figure.value, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, fontFamily = Tech.Mono,
            color = if (figure.tone == MetricTone.Neutral) Tech.Ink else figure.tone.color)
        Text(figure.detail, fontSize = 11.sp, lineHeight = 14.sp, color = Tech.Muted)
    }

/**
 * The newest and the highest value of [band] in the window, as text; null without a sample there.
 * A live window has no newest value when the last one is old.
 */
internal fun nowAndPeak(band: MetricBand?, unit: MetricUnit, view: MetricTimeView): Pair<String, String>? {
    val stats = computeBandStats(band ?: return null, view.from, view.to)
    return formatMetric((stats.latest ?: return null).takeUnless { view.live && outOfDate(band, view.to) }, unit) to formatMetric(stats.max, unit)
}

@Composable internal fun SectionText(text: String, failed: Boolean = false) =
    Text(text, Modifier.fillMaxWidth(), fontSize = 11.sp, lineHeight = 15.sp, color = if (failed) Tech.Caution else Tech.Muted)

/** Ranges, live, zoom and export, and below them the sentences that explain what is missing or coarser than usual. */
@Composable internal fun SectionBar(section: MetricSection, charts: List<SectionChart>, notes: List<String>, trailing: @Composable () -> Unit = {}) {
    val answer = section.answer
    val host = LocalAppHost.current
    val scope = rememberCoroutineScope()
    var exported by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val live = remember(answer) { liveText(answer?.bands?.values.orEmpty()) }
    val view = section.view
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MetricToolbar(view, liveLabel = live, onExport = if (host.web) null else ({
            exported = null
            val target = askForCsvFile()
            if (target != null) {
                val (from, to) = view.from to view.to
                scope.launch {
                    val failure = withContext(Dispatchers.IO) { runCatching { target.writeText(metricCsv(charts, from, to)) }.exceptionOrNull() }
                    exported = if (failure == null) "Saved ${target.name}." to false
                        else "Could not save ${target.name}. ${failure.message.orEmpty()}".trim() to true
                }
            }
        }), trailing = trailing)
        exported?.let { (text, failed) -> SectionText(text, failed) }
        answer?.error?.let { SectionText(it, failed = true) }
        (notes + listOfNotNull(answer?.note)).distinct().forEach { SectionText(it) }
    }
}

/** The charts in one column, or two from about 1000 dp, and the large view of the one that was opened. */
@Composable internal fun SectionCharts(section: MetricSection, charts: List<SectionChart>, spans: List<ChartSpan>, largeTitle: String) {
    var large by remember(section) { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 1000.dp) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            chartRows(charts, columns).forEach { row ->
                key(row.first().id) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { chart ->
                            key(chart.id) { Box(Modifier.weight(1f)) { SectionChartView(chart, section.view, spans) { large = chart.id } } }
                        }
                        if (row.size < columns && !row.first().wide) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
    charts.firstOrNull { it.id == large }?.let { chart ->
        TechDialog(largeTitle, { large = null }, width = 1180.dp, dismiss = Dismiss.Light, actions = { MiniAction("Close") { large = null } }) {
            MetricToolbar(section.view, liveLabel = "Live")
            SectionChartView(chart, section.view, spans, plotHeight = 380.dp, all = true, onExpand = null)
        }
    }
}

/** Wide charts get a row of their own; the others fill rows of [columns] in order. */
internal fun chartRows(charts: List<SectionChart>, columns: Int): List<List<SectionChart>> {
    val rows = ArrayList<MutableList<SectionChart>>()
    for (chart in charts) {
        val open = rows.lastOrNull { !it.first().wide && it.size < columns }
        if (chart.wide || open == null) rows += mutableListOf(chart) else open += chart
    }
    return rows
}

@Composable private fun SectionChartView(
    chart: SectionChart, view: MetricTimeView, spans: List<ChartSpan>, plotHeight: Dp = if (chart.wide) 150.dp else 130.dp, all: Boolean = false,
    onExpand: (() -> Unit)?,
) {
    val (shown, total) = remember(chart, all) { if (all) chart to null else busiestPart(chart) }
    val from = view.from
    val to = view.to
    val marks = remember(spans, from, to) { placeSpans(spans, from, to) }
    val note = remember(shown, total, from, to) {
        listOfNotNull(chart.note, total?.let { "the busiest $MOST_INSTANCES of $it" }, resolutionText(shown.series.map { it.band }, from, to))
            .joinToString(" · ").ifEmpty { null }
    }
    MetricChart(shown.title, shown.series, shown.unit, view, note = note, shape = shown.shape, spans = marks, limits = shown.limits,
        ceiling = shown.ceiling, plotHeight = plotHeight, emptyNote = "No samples in this window", onExpand = onExpand)
}
