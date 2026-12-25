package local.ringleader.desktop.metrics.pages

import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.SteadyRanking
import local.ringleader.desktop.metrics.ChartLimit
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.ChartShape
import local.ringleader.desktop.metrics.HeatRow
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.SeriesStyle
import local.ringleader.desktop.metrics.computeBandStats
import local.ringleader.desktop.metrics.formatMetric

/** Slower than this for one operation is worth a look on any disk. */
internal const val SLOW_DISK_MS = 10.0
/** A heat map of more cores than this is longer than a screen, so it starts with the busiest ones. */
internal const val MOST_CORES = 64
internal const val BUSIEST_CORES = 32

/** Every metric of the pressure chart, on Proxmox and on the Engine. */
internal val pressureMetrics = listOf(Metric.PressureCpuSome, Metric.PressureCpuFull, Metric.PressureIoSome, Metric.PressureIoFull,
    Metric.PressureMemorySome, Metric.PressureMemoryFull)

/** The time something waited. The dashed lines are the time when nothing at all could go on; they are left out when that never happened. */
internal fun pressureChart(bands: SectionBands, wide: Boolean, id: String = "pressure"): SectionChart? {
    fun full(metric: Metric, name: String, slot: Int) = bands.of(metric)?.takeIf { it.peak() > 0 || metric != Metric.PressureCpuFull }
        ?.let { ChartSeries("$name-full", "$name, everything", SeriesPalette.color(slot), it, SeriesStyle.Dashed) }
    fun some(metric: Metric, name: String, slot: Int) = bands.of(metric)?.let { ChartSeries(name, name, SeriesPalette.color(slot), it) }
    val lines = listOfNotNull(
        some(Metric.PressureCpuSome, "CPU", 0), full(Metric.PressureCpuFull, "CPU", 0),
        some(Metric.PressureIoSome, "IO", 1), full(Metric.PressureIoFull, "IO", 1),
        some(Metric.PressureMemorySome, "Memory", 2), full(Metric.PressureMemoryFull, "Memory", 2))
    val note = "% of time stalled" + if (lines.any { it.style == SeriesStyle.Dashed }) ", dashed: everything stalled" else ""
    return if (lines.isEmpty()) null else SectionChart(id, "Pressure: time spent waiting", MetricUnit.Percent, lines, note, wide = wide)
}

/** How long one operation takes on each disk. */
internal fun latencyChart(bands: SectionBands, disks: List<String>, id: String = "latency"): SectionChart? {
    val lines = bands.lines(Metric.DiskLatency, disks).ifEmpty { return null }
    val slow = if (limitWorthDrawing(SLOW_DISK_MS, lines)) listOf(ChartLimit(SLOW_DISK_MS, "Slow, 10 ms", MetricTone.Attention)) else emptyList()
    return SectionChart(id, "Disk latency by disk", MetricUnit.Milliseconds, lines, "for one operation", limits = slow)
}

internal fun operationsChart(bands: SectionBands, disks: List<String>, id: String = "operations"): SectionChart? {
    val lines = bands.mirrored(Metric.DiskReadOps, Metric.DiskWriteOps, disks, "read", "write").ifEmpty { return null }
    return SectionChart(id, "Disk operations by disk", MetricUnit.OpsPerSecond, lines, "read above, write below")
}

private val numbered = Regex("(temp|fan)\\d+|Composite")

/**
 * What to call each sensor. The Engine names one "chip/label"; the usual processor chips are told apart, and a chip with a
 * single sensor needs no more than its own name.
 */
internal fun sensorNames(instances: List<String>): Map<String, String> {
    val chips = instances.groupingBy { it.substringBefore('/') }.eachCount()
    return instances.associateWith { instance ->
        val chip = instance.substringBefore('/')
        val label = instance.substringAfter('/', "")
        when {
            chip.startsWith("coretemp") && label.startsWith("Package") ->
                if (instances.count { it.substringAfter('/').startsWith("Package") } > 1) "CPU package ${label.substringAfterLast(' ')}" else "CPU package"
            chip.startsWith("coretemp") && label.startsWith("Core ") -> "CPU c${label.drop(1)}"
            chip.startsWith("k10temp") || chip.startsWith("zenpower") -> "CPU $label".trim()
            label.isEmpty() || label == "Composite" || (numbered.matches(label) && chips[chip] == 1) -> chip
            else -> "$chip $label"
        }
    }
}

private fun isProcessor(instance: String) = instance.startsWith("coretemp") || instance.startsWith("k10temp") || instance.startsWith("zenpower")

/** Each sensor with its own limit in its name. The lowest limits are drawn as well. */
private fun temperatureChart(bands: SectionBands, sensors: List<String>, names: Map<String, String>, limits: Map<String, Double>): SectionChart? {
    val lines = bands.lines(Metric.Temperature, sensors) { sensor ->
        names.getValue(sensor) + (limits[sensor]?.let { ", limit ${formatMetric(it, MetricUnit.Celsius)}" } ?: "")
    }.ifEmpty { return null }
    val drawn = sensors.mapNotNull { limits[it] }.distinct().sorted().take(2)
        .map { ChartLimit(it, "Hot, ${formatMetric(it, MetricUnit.Celsius)}", MetricTone.Attention) }
    return SectionChart("temperature", "Temperature", MetricUnit.Celsius, lines, limits = drawn)
}

/** What the processors do, in parts that lie on top of each other. The colour of a part never changes. */
private fun processorChart(bands: SectionBands, guest: Boolean): SectionChart? {
    fun part(metric: Metric, name: String, color: androidx.compose.ui.graphics.Color, always: Boolean) =
        bands.of(metric)?.takeIf { always || it.peak() > 0 }?.let { ChartSeries(metric.name, name, color, it) }
    val parts = listOfNotNull(
        part(Metric.CpuGuests, "Guests", SeriesPalette.color(0), !guest),
        part(Metric.CpuPrograms, if (guest) "Programs" else "Host programs", SeriesPalette.color(1), true),
        part(Metric.CpuKernel, "Kernel", SeriesPalette.color(2), true),
        part(Metric.CpuInterrupts, "Interrupts", SeriesPalette.color(3), false),
        part(Metric.CpuWait, "Waiting on disks", SeriesPalette.color(4), true),
        part(Metric.CpuStolen, "Taken by the host", SeriesPalette.muted, false))
    return if (parts.isEmpty()) null
    else SectionChart("processor", "What the CPU is doing", MetricUnit.Fraction, parts, "% of all cores", ChartShape.Stacked)
}

private fun portsChart(bands: SectionBands, ports: List<String>): SectionChart? {
    val lines = bands.mirrored(Metric.NetIn, Metric.NetOut, ports, "in", "out").ifEmpty { return null }
    val speeds = ports.mapNotNull { port -> bands.of(Metric.LinkSpeed, port)?.newestValue()?.let { port to it } }
    fun speed(mbit: Double) = formatMetric(mbit, MetricUnit.MegabitsPerSecond)
    // A link carries bits; the chart counts bytes.
    val limits = speeds.map { it.second }.distinct().sorted().filter { limitWorthDrawing(it * 1e6 / 8, lines) }.take(2)
        .map { ChartLimit(it * 1e6 / 8, "Link full, ${speed(it)}", MetricTone.Attention) }
    val links = speeds.takeIf { it.isNotEmpty() }?.let { all ->
        if (all.map { it.second }.distinct().size == 1) "link ${speed(all.first().second)}" else all.joinToString(", ") { "${it.first} ${speed(it.second)}" }
    }
    return SectionChart("ports", "Network by port", MetricUnit.BytesPerSecond, lines, listOfNotNull("in above, out below", links).joinToString(" · "),
        limits = limits, exported = bands.lines(Metric.LinkSpeed, ports) { "$it link speed" }, exportedUnit = MetricUnit.MegabitsPerSecond)
}

/** Only for ports that had any: errors and drops are normally zero. */
private fun troubleChart(bands: SectionBands, ports: List<String>): SectionChart? {
    fun lines(metric: Metric, word: String, style: SeriesStyle) = ports.mapIndexedNotNull { i, port ->
        bands.of(metric, port)?.takeIf { it.peak() > 0 }?.let { ChartSeries("$port|$word", "$port $word", instanceColor(i), it, style) }
    }
    val lines = lines(Metric.NetErrors, "errors", SeriesStyle.Line) + lines(Metric.NetDrops, "drops", SeriesStyle.Dashed)
    return if (lines.isEmpty()) null
    else SectionChart("trouble", "Network errors and drops", MetricUnit.OpsPerSecond, lines, "packets lost or damaged")
}

private fun insideMemory(bands: SectionBands): SectionChart? {
    val total = capacity(bands.of(Metric.MemoryTotal), "Total")
    val lines = listOfNotNull(
        bands.of(Metric.MemoryUsed)?.let { ChartSeries("used", "Used by programs", SeriesPalette.color(0), it) },
        bands.of(Metric.MemoryAvailable)?.let { ChartSeries("available", "Available", SeriesPalette.color(1), it) },
        bands.of(Metric.SwapUsed)?.takeIf { it.peak() > 0 }?.let { ChartSeries("swap", "Swap used", SeriesPalette.color(2), it) })
    return if (lines.isEmpty()) null
    else SectionChart("inside-memory", "Memory", MetricUnit.Bytes, lines + total.series, "without cache", limits = total.limits, exported = total.exported)
}

/** Windows only: more than this many bytes cannot be promised, and programs then fail. */
private fun commitChart(bands: SectionBands): SectionChart? {
    val used = bands.of(Metric.CommitUsed) ?: return null
    val total = capacity(bands.of(Metric.CommitTotal), "Most possible")
    return SectionChart("commit", "Memory promised to programs", MetricUnit.Bytes,
        listOf(ChartSeries("promised", "Promised", SeriesPalette.color(0), used)) + total.series, limits = total.limits, exported = total.exported)
}

/** The charts of what an Engine measures, on a node or, with [guest], inside a guest. What it does not report is left out. */
internal fun hardwareCharts(bands: SectionBands, engine: EngineMetricState, guest: Boolean): List<SectionChart> {
    val disks = bands.instances(Metric.DiskRead, Metric.DiskWrite, Metric.DiskBusy, Metric.DiskLatency, Metric.DiskReadOps, Metric.DiskWriteOps)
    val ports = bands.instances(Metric.NetIn, Metric.NetOut)
    val sensors = bands.instances(Metric.Temperature)
    val fans = bands.instances(Metric.FanSpeed)
    val fanNames = sensorNames(fans)
    fun <T> List<T>.orNull() = ifEmpty { null }
    return listOfNotNull(
        temperatureChart(bands, sensors, sensorNames(sensors), engine.limits),
        bands.lines(Metric.DiskBusy, disks).orNull()?.let {
            SectionChart("busy", "How busy each disk is", MetricUnit.Fraction, it, "% of time")
        },
        latencyChart(bands, disks),
        bands.mirrored(Metric.DiskRead, Metric.DiskWrite, disks, "read", "write").orNull()?.let {
            SectionChart("throughput", "Disk throughput by disk", MetricUnit.BytesPerSecond, it, "read above, write below")
        },
        operationsChart(bands, disks),
        processorChart(bands, guest),
        portsChart(bands, ports),
        troubleChart(bands, ports),
        if (guest) insideMemory(bands) else null,
        commitChart(bands),
        if (guest) pressureChart(bands, wide = false, id = "inside-pressure") else null,
        bands.of(Metric.CpuClock)?.let {
            SectionChart("clock", "Clock speed", MetricUnit.Megahertz, listOf(ChartSeries("clock", "All cores", SeriesPalette.color(0), it)),
                "average of all cores")
        },
        bands.lines(Metric.FanSpeed, fans) { fanNames.getValue(it) }.orNull()?.let { SectionChart("fans", "Fans", MetricUnit.TurnsPerMinute, it) },
    )
}

/** One row for each core, by number. */
internal fun coreRows(bands: SectionBands): List<HeatRow> = bands.instances(Metric.CoreBusy).mapNotNull { core ->
    bands.of(Metric.CoreBusy, core)?.let { HeatRow(core, "core $core", it) }
}

/** The [most] busiest rows on average, still in the order of their numbers. [ranking] keeps two close ones from trading places. */
internal fun busiestCores(rows: List<HeatRow>, ranking: SteadyRanking<String>, from: Double, to: Double, most: Int = BUSIEST_CORES): List<HeatRow> {
    val kept = ranking.rank(rows.associate { it.id to (computeBandStats(it.band, from, to).avg ?: 0.0) }).take(most).toSet()
    return rows.filter { it.id in kept }
}

/** The core rows as a chart that is only written to the CSV file. */
internal fun coresForExport(rows: List<HeatRow>): SectionChart? = if (rows.isEmpty()) null
    else SectionChart("cores", "CPU by core", MetricUnit.Fraction, rows.map { ChartSeries(it.id, it.name, SeriesPalette.muted, it.band) })

/** The name with the highest value in the window, and that value. */
internal fun highest(names: List<String>, band: (String) -> MetricBand?, view: MetricTimeView): Pair<String, Double>? =
    names.mapNotNull { name -> band(name)?.let { computeBandStats(it, view.from, view.to).max }?.let { name to it } }.maxByOrNull { it.second }

/** The figures over the hardware charts: the worst of each in the window. */
internal fun hardwareFigures(bands: SectionBands, engine: EngineMetricState, view: MetricTimeView): List<SectionFigure> {
    val sensors = bands.instances(Metric.Temperature)
    val names = sensorNames(sensors)
    val processors = sensors.filter(::isProcessor)
    val clock = bands.of(Metric.CpuClock)?.let { computeBandStats(it, view.from, view.to).avg }
    return listOfNotNull(
        highest(bands.instances(Metric.CoreBusy), { bands.of(Metric.CoreBusy, it) }, view)?.let { (core, peak) ->
            SectionFigure("Busiest core", formatMetric(peak, MetricUnit.Fraction), "core $core, peak")
        },
        highest(processors.ifEmpty { sensors }, { bands.of(Metric.Temperature, it) }, view)?.let { (sensor, peak) ->
            val hot = engine.limits[sensor]?.let { peak >= it } == true
            SectionFigure(if (processors.isEmpty()) "Hottest sensor" else "CPU temperature", formatMetric(peak, MetricUnit.Celsius),
                if (processors.isEmpty()) "${names[sensor]}, peak" else "peak", if (hot) MetricTone.Attention else MetricTone.Neutral)
        },
        highest(bands.instances(Metric.DiskBusy), { bands.of(Metric.DiskBusy, it) }, view)?.let { (disk, peak) ->
            SectionFigure("Busiest disk", disk, "${formatMetric(peak, MetricUnit.Fraction)} busy, peak",
                if (peak >= .9) MetricTone.Attention else MetricTone.Neutral)
        },
        clock?.let { SectionFigure("Clock speed", formatMetric(it, MetricUnit.Megahertz), "average of all cores") },
    )
}
