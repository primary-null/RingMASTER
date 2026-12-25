package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import local.ringleader.core.Guest
import local.ringleader.core.RecordedMember
import local.ringleader.core.ResourceId
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.HistorySegments
import local.ringleader.desktop.SteadyRanking
import local.ringleader.desktop.rememberEngineWalkthrough
import local.ringleader.desktop.metrics.ChartLimit
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.ChartShape
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.computeBandStats
import local.ringleader.desktop.metrics.formatMetric

/** The two views of a node's charts. */
internal enum class NodeMetricsView { Overview, Hardware }

private val nodeTotals = listOf(Metric.Cpu, Metric.CpuWait, Metric.Load1, Metric.MemoryUsed, Metric.MemoryTotal, Metric.MemoryAvailable, Metric.ZfsCache,
    Metric.SwapUsed, Metric.SwapTotal, Metric.NetIn, Metric.NetOut, Metric.DiskUsed, Metric.DiskTotal) + pressureMetrics
/** Proxmox keeps no history of these, so they are asked for once they have been seen. */
private val nodeLiveOnly = listOf(Metric.Load5, Metric.Load15, Metric.KsmShared)

internal fun nodeKeys(data: MetricData, node: MetricTarget.Node, guests: List<Guest>, span: Double): List<MetricKey> {
    val known = data.keys(node)
    return (nodeTotals + nodeLiveOnly.filter { MetricKey(node, it) in known }).map { MetricKey(node, it) } +
        cpuCandidates(guests, node.name, span, data.feed.value.mode).map { MetricKey(MetricTarget.Guest(it.resource), Metric.CpuCores) }
}

internal fun nodePlan(node: MetricTarget.Node, view: NodeMetricsView, guests: List<Guest>): SectionPlan = when (view) {
    NodeMetricsView.Overview -> SectionPlan("overview", listOf(node)) { data, span -> nodeKeys(data, node, guests, span) }
    NodeMetricsView.Hardware -> SectionPlan("hardware", listOf(MetricTarget.Inside(node))) { data, _ -> insideKeys(data, node) }
}

/** [used] without what the ZFS cache holds of it: that part is given back when programs need it. */
private fun withoutCache(used: MetricBand, cache: MetricBand): MetricBand {
    val taken = used.at(cache.times)
    return MetricBand(cache.times, DoubleArray(cache.size) { i -> (taken.avg[i] - cache.avg[i]).let { if (it.isNaN()) it else maxOf(0.0, it) } },
        stretches = cache.stretches)
}

private fun memoryChart(bands: SectionBands): SectionChart? {
    val used = bands.of(Metric.MemoryUsed)
    val cache = bands.of(Metric.ZfsCache)?.takeIf { it.peak() > 0 }
    val available = bands.of(Metric.MemoryAvailable)?.let { ChartSeries("available", "Available", SeriesPalette.color(2), it) }
    val total = capacity(bands.of(Metric.MemoryTotal), "Installed")
    if (used != null && cache != null) {
        val parts = listOf(ChartSeries("programs", "Guests and host", SeriesPalette.color(0), withoutCache(used, cache)),
            ChartSeries("cache", "ZFS cache", SeriesPalette.color(1), cache))
        // The parts lie on top of each other, so what is available is a figure above the charts and a column in the file.
        return SectionChart("memory", "Memory", MetricUnit.Bytes, parts, shape = ChartShape.Stacked, limits = total.limits,
            exported = total.exported + total.series + listOfNotNull(available))
    }
    val lines = listOfNotNull(used?.let { ChartSeries("used", "Used", SeriesPalette.color(0), it) }, available)
    return if (lines.isEmpty()) null
    else SectionChart("memory", "Memory", MetricUnit.Bytes, lines + total.series, limits = total.limits, exported = total.exported)
}

private fun loadChart(bands: SectionBands, threads: Int?): SectionChart? {
    val lines = listOfNotNull(
        bands.of(Metric.Load1)?.let { ChartSeries("1", "1 min", SeriesPalette.color(0), it) },
        bands.of(Metric.Load5)?.let { ChartSeries("5", "5 min", SeriesPalette.color(1), it) },
        bands.of(Metric.Load15)?.let { ChartSeries("15", "15 min", SeriesPalette.color(2), it) }).ifEmpty { return null }
    val busy = threads?.takeIf { limitWorthDrawing(it.toDouble(), lines) }?.let { listOf(ChartLimit(it.toDouble(), "All threads busy")) }.orEmpty()
    return SectionChart("load", "Load", MetricUnit.Load, lines, threads?.let { "$it threads" }, limits = busy)
}

private fun usedOf(id: String, title: String, used: MetricBand?, total: MetricBand?, word: String): SectionChart? {
    val room = capacity(total, word)
    // Without any swap or disk of that kind there is nothing to draw.
    if (used == null || (used.peak() <= 0 && room.exported.isEmpty() && room.series.isEmpty())) return null
    return SectionChart(id, title, MetricUnit.Bytes, listOf(ChartSeries("used", "Used", SeriesPalette.color(0), used)) + room.series,
        limits = room.limits, exported = room.exported)
}

/** The charts of a node as Proxmox measures it. What the server does not report is left out. */
internal fun nodeCharts(answer: SectionAnswer, node: MetricTarget.Node, threads: Int?, byGuest: SectionChart?): List<SectionChart> {
    val bands = SectionBands(node, answer.bands)
    val cpu = listOfNotNull(
        bands.of(Metric.Cpu)?.let { ChartSeries("cpu", "CPU", SeriesPalette.color(0), it) },
        bands.of(Metric.CpuWait)?.let { ChartSeries("wait", "IO wait", SeriesPalette.color(1), it) })
    val traffic = listOfNotNull(
        bands.of(Metric.NetIn)?.let { ChartSeries("in", "In", SeriesPalette.color(0), it) },
        bands.of(Metric.NetOut)?.let { ChartSeries("out", "Out", SeriesPalette.color(1), it, below = true) })
    return listOfNotNull(
        byGuest,
        if (cpu.isEmpty()) null else SectionChart("cpu", "CPU", MetricUnit.Fraction, cpu, threads?.let { "% of $it threads" }),
        memoryChart(bands),
        loadChart(bands, threads),
        pressureChart(bands, wide = false),
        if (traffic.isEmpty()) null else SectionChart("network", "Network", MetricUnit.BytesPerSecond, traffic, "in above, out below"),
        usedOf("swap", "Swap", bands.of(Metric.SwapUsed), bands.of(Metric.SwapTotal), "Size"),
        usedOf("root", "Root disk", bands.of(Metric.DiskUsed), bands.of(Metric.DiskTotal), "Size"),
        bands.of(Metric.KsmShared)?.takeIf { it.peak() > 0 }?.let {
            SectionChart("ksm", "Memory shared between guests", MetricUnit.Bytes, listOf(ChartSeries("ksm", "Shared (KSM)", SeriesPalette.color(0), it)))
        },
    )
}

internal fun nodeFigures(answer: SectionAnswer, node: MetricTarget.Node, threads: Int?, view: MetricTimeView): List<SectionFigure> {
    val bands = SectionBands(node, answer.bands)
    return listOfNotNull(
        nowAndPeak(bands.of(Metric.Cpu), MetricUnit.Fraction, view)?.let { (now, peak) -> SectionFigure("CPU", now, "$peak peak") },
        nowAndPeak(bands.of(Metric.CpuWait), MetricUnit.Fraction, view)?.let { (now, peak) -> SectionFigure("Waiting on disks", now, "$peak peak") },
        nowAndPeak(bands.of(Metric.MemoryAvailable), MetricUnit.Bytes, view)?.let { (now, _) ->
            val lowest = computeBandStats(bands.of(Metric.MemoryAvailable)!!, view.from, view.to).min
            SectionFigure("Memory available", now, "${formatMetric(lowest, MetricUnit.Bytes)} lowest")
        },
        nowAndPeak(bands.of(Metric.Load1), MetricUnit.Load, view)?.let { (now, peak) ->
            SectionFigure("Load", now, (threads?.let { "for $it threads, " } ?: "") + "$peak peak")
        },
    )
}

/** Guest names are the person's own; in showcase mode the charts count them instead. */
private fun guestName(guest: Guest, guests: List<Guest>): String =
    if (Appearance.showcase) "Guest ${guests.indexOfFirst { it.resource == guest.resource } + 1}" else guest.name.ifBlank { "${guest.kind} ${guest.id}" }

/**
 * The charts of the open node. Overview is what Proxmox measures; Hardware is what a RingMASTER Engine on the node adds. Both
 * share one time window. [onSetUpEngine] opens the setup; without it the Hardware view only says what an Engine would add.
 */
@Composable internal fun NodeMetrics(state: WorkspaceState, workspace: Workspace, member: RecordedMember,
    onSetUpEngine: (() -> Unit)? = rememberEngineWalkthrough(workspace, state, guestHelperPlace(member))) {
    val source = metricPageSource(workspace)
    val node = remember(member.name) { MetricTarget.Node(member.name) }
    var shown by remember { mutableStateOf(NodeMetricsView.Overview) }
    val engines by source.data.engines.collectAsState()
    val engine = engines[node]
    val guests = remember(state.overview?.guests, member.name) { state.overview?.guests.orEmpty().filter { it.node == member.name } }
    val section = rememberMetricSection(source, node, nodePlan(node, shown, guests))
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HistorySegments(NodeMetricsView.entries.map { it.name to it.name }, shown.name) { shown = NodeMetricsView.valueOf(it) }
        val names = { id: String -> guests.firstOrNull { it.id.toString() == id }?.let { guestName(it, guests) } }
        val spans = remember(state.tasks, guests, Appearance.showcase) { backupSpans(state.tasks.orEmpty(), member.name, names) }
        when {
            shown == NodeMetricsView.Overview -> NodeOverview(source, section, node, member, guests, spans)
            engine == null -> EngineOffer(onSetUpEngine)
            else -> rememberEngineView(section, node, engine, guest = false)?.let { hardware ->
                SectionBar(section, hardware.exported, emptyList())
                SectionTasks(spans, section.view)
                EngineCharts(section, hardware, spans, "Hardware chart")
            }
        }
    }
}

@Composable private fun NodeOverview(
    source: MetricPageSource, section: MetricSection, node: MetricTarget.Node, member: RecordedMember, guests: List<Guest>,
    spans: List<local.ringleader.desktop.metrics.ChartSpan>,
) {
    val feed by source.data.feed.collectAsState()
    val answer = section.answer
    val view = section.view
    val threads = member.maxCpu?.toInt()?.takeIf { it > 0 }
    val palette = Appearance.palette
    val ranking = remember(section, view.preset) { SteadyRanking<ResourceId>() }
    val charts = remember(answer, node, threads, palette, Appearance.showcase) {
        answer?.let { given ->
            val byGuest = cpuByGuest(given.bands, node, guests, threads, ranking, given.askedFrom, given.askedTo) { guestName(it, guests) }
            nodeCharts(given, node, threads, byGuest)
        }.orEmpty()
    }
    SectionBar(section, charts, listOfNotNull(arrivalText(answer, member.status == "online", "This node"), feed.note))
    SectionTasks(spans, view)
    if (answer != null && !answer.empty) SectionFigures(remember(answer, view.from, view.to, threads) { nodeFigures(answer, node, threads, view) })
    SectionCharts(section, charts, spans, "Node chart")
}
