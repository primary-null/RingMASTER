package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import local.ringleader.core.Guest
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.SectionLabel
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.SeriesStyle
import local.ringleader.desktop.metrics.formatMetric

private val guestDisks = listOf(Metric.DiskRead, Metric.DiskWrite, Metric.DiskReadOps, Metric.DiskWriteOps, Metric.DiskLatency)
private val guestTotals = listOf(Metric.Cpu, Metric.MemoryUsed, Metric.MemoryTotal, Metric.NetIn, Metric.NetOut, Metric.DiskRead, Metric.DiskWrite)

/**
 * What to read for a guest. The totals reach back through Proxmox's history. A disk or card of its own has none there, so
 * it is asked for only when it adds something: with a single one the total is the same line.
 */
internal fun guestKeys(data: MetricData, guest: Guest, engine: Boolean): List<MetricKey> {
    val target = MetricTarget.Guest(guest.resource)
    val known = data.keys(target)
    fun names(vararg metrics: Metric) = known.filter { it.instance != null && it.metric in metrics }.mapTo(LinkedHashSet()) { it.instance }
    val cards = names(Metric.NetIn, Metric.NetOut)
    val disks = names(Metric.DiskRead, Metric.DiskWrite)
    val each = known.filter {
        it.instance != null && when (it.metric) {
            Metric.NetIn, Metric.NetOut -> cards.size > 1
            Metric.DiskRead, Metric.DiskWrite -> disks.size > 1
            else -> it.metric in guestDisks
        }
    }
    // Proxmox keeps no history of a container's swap, so it is asked for once it has been seen.
    val own = if (guest.kind == "VM") listOf(Metric.MemoryHost)
        else listOf(Metric.SwapUsed, Metric.SwapTotal).filter { MetricKey(target, it) in known }
    return (guestTotals + own + pressureMetrics).map { MetricKey(target, it) } + each + if (engine) insideKeys(data, target) else emptyList()
}

internal fun guestPlan(guest: Guest, engine: Boolean): SectionPlan {
    val target = MetricTarget.Guest(guest.resource)
    return SectionPlan(if (engine) "guest+engine" else "guest", listOfNotNull(MetricTarget.Inside(target).takeIf { engine }, target),
        compare = listOf(MetricKey(target, Metric.Cpu))) { data, _ -> guestKeys(data, guest, engine) }
}

/** "30 min earlier", "1 day earlier". */
internal fun earlierText(seconds: Double): String = when {
    abs(seconds - 7 * 86_400) < 60 -> "1 week earlier"
    seconds >= 86_400 && seconds % 86_400 < 60 -> (seconds / 86_400).toInt().let { if (it == 1) "1 day earlier" else "$it days earlier" }
    else -> "${lengthText(seconds)} earlier"
}

/** Two mirrored lines for the total, and one pair for each disk or card when there is more than one. */
private fun traffic(bands: SectionBands, up: Metric, down: Metric, upWord: String, downWord: String, all: String): List<ChartSeries> {
    val names = bands.instances(up, down)
    val each = if (names.size > 1) bands.mirrored(up, down, names, upWord, downWord) else emptyList()
    fun total(metric: Metric, word: String, below: Boolean) = bands.of(metric)?.let {
        if (each.isEmpty()) ChartSeries("all-$word", word.replaceFirstChar(Char::uppercase), SeriesPalette.color(if (below) 1 else 0), it, below = below)
        else ChartSeries("all-$word", "$all $word", SeriesPalette.muted, it, SeriesStyle.Muted, below)
    }
    return each + listOfNotNull(total(up, upWord, false), total(down, downWord, true))
}

/** The charts of a guest, as Proxmox measures it from outside. What the server does not report is left out. */
internal fun guestCharts(answer: SectionAnswer, guest: Guest, cpus: Int?): List<SectionChart> {
    val target = MetricTarget.Guest(guest.resource)
    val bands = SectionBands(target, answer.bands)
    val vm = guest.kind == "VM"
    val disks = bands.instances(Metric.DiskRead, Metric.DiskWrite, Metric.DiskReadOps, Metric.DiskWriteOps, Metric.DiskLatency)
    val charts = ArrayList<SectionChart?>()
    bands.of(Metric.Cpu)?.let { cpu ->
        val earlier = SectionBands(target, answer.earlier).of(Metric.Cpu)?.takeIf { abs(answer.earlierBy - answer.span) <= 1.0 }
        charts += SectionChart("cpu", "CPU", MetricUnit.Fraction, listOfNotNull(
            ChartSeries("cpu", "CPU", SeriesPalette.color(0), cpu),
            earlier?.let { ChartSeries("earlier", earlierText(answer.earlierBy), SeriesPalette.muted, it, SeriesStyle.Dashed) }),
            cpus?.let { "% of $it " + if (vm) "vCPU" else if (it == 1) "core" else "cores" })
    }
    val assigned = capacity(bands.of(Metric.MemoryTotal), "Assigned")
    val memory = listOfNotNull(
        bands.of(Metric.MemoryUsed)?.let { ChartSeries("used", if (vm) "In guest" else "Used", SeriesPalette.color(0), it) },
        bands.of(Metric.MemoryHost)?.let { ChartSeries("host", "On host", SeriesPalette.color(1), it) })
    if (memory.isNotEmpty()) charts += SectionChart("memory", "Memory", MetricUnit.Bytes, memory + assigned.series,
        if (vm) "can include the guest's cache" else null, limits = assigned.limits, exported = assigned.exported)
    traffic(bands, Metric.DiskRead, Metric.DiskWrite, "read", "write", "All disks").takeIf { it.isNotEmpty() }?.let {
        charts += SectionChart("throughput", "Disk throughput", MetricUnit.BytesPerSecond, it, "read above, write below")
    }
    charts += latencyChart(bands, disks)
    charts += operationsChart(bands, disks)
    traffic(bands, Metric.NetIn, Metric.NetOut, "in", "out", "All cards").takeIf { it.isNotEmpty() }?.let {
        charts += SectionChart("network", "Network", MetricUnit.BytesPerSecond, it, "in above, out below")
    }
    bands.of(Metric.SwapUsed)?.let { swap ->
        val allowed = capacity(bands.of(Metric.SwapTotal), "Allowed")
        if (swap.peak() > 0 || allowed.exported.isNotEmpty() || allowed.series.isNotEmpty()) charts += SectionChart("swap", "Swap", MetricUnit.Bytes,
            listOf(ChartSeries("swap", "Used", SeriesPalette.color(0), swap)) + allowed.series, limits = allowed.limits, exported = allowed.exported)
    }
    charts += pressureChart(bands, wide = true)
    return charts.filterNotNull()
}

internal fun guestFigures(answer: SectionAnswer, guest: Guest, cpus: Int?, view: MetricTimeView): List<SectionFigure> {
    val bands = SectionBands(MetricTarget.Guest(guest.resource), answer.bands)
    val total = bands.of(Metric.MemoryTotal)?.newestValue()
    val slowest = highest(bands.instances(Metric.DiskLatency), { bands.of(Metric.DiskLatency, it) }, view)
    return listOfNotNull(
        nowAndPeak(bands.of(Metric.Cpu), MetricUnit.Fraction, view)?.let { (now, peak) ->
            SectionFigure("CPU", now, listOfNotNull(cpus?.let { "of $it ${if (guest.kind == "VM") "vCPU" else "cores"}" }, "$peak peak").joinToString(", "))
        },
        nowAndPeak(bands.of(Metric.MemoryUsed), MetricUnit.Bytes, view)?.let { (now, peak) ->
            SectionFigure(if (guest.kind == "VM") "Memory in guest" else "Memory", now,
                if (total != null) "of ${formatMetric(total, MetricUnit.Bytes)}, $peak peak" else "$peak peak")
        },
        slowest?.let { (disk, peak) ->
            SectionFigure("Slowest disk", formatMetric(peak, MetricUnit.Milliseconds), "$disk, peak",
                if (peak >= SLOW_DISK_MS) MetricTone.Attention else MetricTone.Neutral)
        },
        nowAndPeak(bands.of(Metric.PressureIoSome), MetricUnit.Percent, view)?.let { (now, peak) -> SectionFigure("IO pressure", now, "$peak peak") },
    )
}

/** What to say before there is anything to draw; null once there is. */
internal fun arrivalText(answer: SectionAnswer?, running: Boolean, what: String): String? = when {
    answer == null -> "Reading the first values."
    !answer.empty -> null
    running -> "No values yet. The first ones arrive in a few seconds, and the charts fill up from there."
    else -> "$what is not running, so there are no new values, and Proxmox has none for this time."
}

/** The charts of the open guest: from outside as Proxmox measures them, and from inside where an Engine runs in it. */
@Composable internal fun GuestMetrics(state: WorkspaceState, workspace: Workspace, guest: Guest) {
    val source = metricPageSource(workspace)
    val target = remember(guest.resource) { MetricTarget.Guest(guest.resource) }
    val feed by source.data.feed.collectAsState()
    val engines by source.data.engines.collectAsState()
    val engine = engines[target]
    val section = rememberMetricSection(source, target, guestPlan(guest, engine != null))
    val answer = section.answer
    val cpus = state.details?.takeIf { it.guest.resource == guest.resource }?.cpus ?: guest.metrics?.maxCpu?.toInt()
    val palette = Appearance.palette
    val charts = remember(answer, guest.resource, cpus, palette) { answer?.let { guestCharts(it, guest, cpus) }.orEmpty() }
    val inside = rememberEngineView(section, target, engine, guest = true)
    val spans = remember(state.tasks, guest.resource, guest.node) { guestSpans(state.tasks.orEmpty(), guest) }
    val view = section.view
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionBar(section, charts + inside?.exported.orEmpty(),
            listOfNotNull(arrivalText(answer, guest.status == "running", "This guest"), feed.note))
        SectionTasks(spans, view)
        if (answer != null && !answer.empty) SectionFigures(remember(answer, view.from, view.to, cpus) { guestFigures(answer, guest, cpus, view) })
        SectionCharts(section, charts, spans, "Guest chart")
        if (inside != null) {
            SectionLabel("Inside the guest")
            EngineCharts(section, inside, spans, "Chart from inside the guest")
        }
    }
}
