@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.Guest
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.ApartOrWrapped
import local.ringleader.desktop.AttentionTag
import local.ringleader.desktop.HealthyTag
import local.ringleader.desktop.HelpTip
import local.ringleader.desktop.MetricThresholds
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.NeutralTag
import local.ringleader.desktop.SectionLabel
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechField
import local.ringleader.desktop.TechPanel
import local.ringleader.desktop.color
import local.ringleader.desktop.focusRing
import local.ringleader.desktop.identity
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.HeatRow
import local.ringleader.desktop.metrics.MetricChart
import local.ringleader.desktop.metrics.MetricHeatmap
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.SeriesStyle
import local.ringleader.desktop.metrics.formatMetric

private const val QUICK_COMPARE_CHIP_LIMIT = 10

/**
 * Heat map section: filter field, node filter, Show all N toggle, MetricHeatmap (click opens guest),
 * empty rows saying "No readings" for guests without data, and keyboard-reachable compare controls.
 */
@Composable
internal fun FleetHeatmapSection(
    metric: FleetMetric,
    snapshot: FleetSnapshot,
    query: String,
    nodeFilter: String?,
    nodeOptions: List<String>,
    showAll: Boolean,
    comparisonSlots: Map<FleetTarget, Int>,
    view: MetricTimeView,
    onQuery: (String) -> Unit,
    onNodeFilter: (String?) -> Unit,
    onShowAll: (Boolean) -> Unit,
    onOpenGuest: (Guest) -> Unit,
    onToggleCompare: (FleetTarget) -> Unit,
    onOpenComparePicker: () -> Unit,
) {
    val guestById = remember(snapshot.visibleGuests) {
        snapshot.visibleGuests.associateBy { it.target.stableId }
    }
    val withReadings = remember(snapshot.visibleGuests) {
        snapshot.visibleGuests.filter { it.hasReadings }
    }
    val withoutReadings = remember(snapshot.visibleGuests) {
        snapshot.visibleGuests.filter { !it.hasReadings }
    }
    val hidden = Appearance.showcase
    val heatRows = remember(withReadings, comparisonSlots, hidden) {
        withReadings.mapIndexed { index, row ->
            HeatRow(
                id = row.target.stableId,
                // Names are the person's own; in showcase mode the rows are counted instead.
                name = if (hidden) "Guest ${index + 1}" else row.displayName,
                band = row.band,
                marker = comparisonSlots[row.target]?.let { SeriesPalette.color(it) },
            )
        }
    }
    val compareFull = comparisonSlots.size >= MAX_COMPARISON_TARGETS

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Filter controls row.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            Box(Modifier.widthIn(min = 200.dp, max = 320.dp)) {
                TechField(
                    value = query,
                    onValue = onQuery,
                    label = "Filter guests",
                    placeholder = "Name, VM ID, node, or tag",
                    modifier = Modifier.identity(),
                )
            }
            if (nodeOptions.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterPill(
                        label = "All nodes",
                        active = nodeFilter == null,
                        description = "Show guests on all nodes",
                        onClick = { onNodeFilter(null) },
                    )
                    nodeOptions.forEach { option ->
                        FilterPill(
                            label = option,
                            active = nodeFilter == option,
                            description = "Filter to node $option",
                            onClick = { onNodeFilter(if (nodeFilter == option) null else option) },
                        )
                    }
                }
            }
            if (snapshot.filteredGuests.size > DEFAULT_VISIBLE_ROWS) {
                val total = snapshot.filteredGuests.size
                MiniAction(
                    label = if (showAll) "Show top $DEFAULT_VISIBLE_ROWS" else "Show all $total",
                    primary = showAll,
                    onClick = { onShowAll(!showAll) },
                )
            }
        }

        if (snapshot.visibleGuests.isEmpty()) {
            TechPanel(Modifier.fillMaxWidth(), padding = 12.dp) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        if (snapshot.runningTotal == 0) "No running guests in this connection."
                        else "No running guests match the current filter.",
                        fontSize = 12.sp,
                        color = Tech.Muted,
                    )
                    if (query.isNotBlank() || nodeFilter != null) {
                        MiniAction("Clear filter") {
                            onQuery("")
                            onNodeFilter(null)
                        }
                    }
                }
            }
            return
        }

        if (heatRows.isNotEmpty()) {
            val subtitle = buildString {
                append("${snapshot.visibleGuests.size} of ${snapshot.filteredGuests.size} running")
            }
            MetricHeatmap(
                title = "${metric.label} by guest",
                rows = heatRows,
                unit = metric.unit,
                view = view,
                top = snapshot.heatmapTop,
                note = subtitle,
                hint = "Click a row to open the guest.",
                onRow = { id -> guestById[id]?.let { onOpenGuest(it.guest) } },
            )
        } else {
            TechPanel(Modifier.fillMaxWidth(), padding = 10.dp) {
                Text(
                    "${metric.label} by guest",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Tech.Ink,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "No readings yet for the shown guests in this window.",
                    fontSize = 11.sp,
                    fontFamily = Tech.Mono,
                    color = Tech.Muted,
                )
            }
        }

        // Guests without data in the window: explicit empty rows saying "No readings", never zero.
        if (withoutReadings.isNotEmpty()) {
            TechPanel(Modifier.fillMaxWidth(), padding = 10.dp) {
                Text(
                    "WITHOUT READINGS (${withoutReadings.size})",
                    fontFamily = Tech.Mono,
                    fontSize = 10.sp,
                    letterSpacing = 0.8.sp,
                    color = Tech.Muted,
                )
                Spacer(Modifier.height(4.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    withoutReadings.forEach { row ->
                        val compared = row.target in comparisonSlots
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 26.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                row.displayName,
                                Modifier
                                    .weight(1f)
                                    .identity()
                                    .clickable(role = Role.Button) { onOpenGuest(row.guest) }
                                    .semantics { contentDescription = "Open ${row.displayName}" },
                                fontFamily = Tech.Mono,
                                fontSize = 11.sp,
                                color = Tech.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "No readings",
                                fontFamily = Tech.Mono,
                                fontSize = 11.sp,
                                color = Tech.Muted,
                                maxLines = 1,
                            )
                            CompareToggleButton(
                                label = row.displayName,
                                compared = compared,
                                enabled = compared || !compareFull,
                                onClick = { onToggleCompare(row.target) },
                            )
                        }
                    }
                }
            }
        }

        // Keyboard-reachable comparison controls directly paired with the heat map.
        if (withReadings.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "COMPARE:",
                    fontFamily = Tech.Mono,
                    fontSize = 10.sp,
                    letterSpacing = 0.8.sp,
                    color = Tech.Muted,
                )
                withReadings.take(QUICK_COMPARE_CHIP_LIMIT).forEach { row ->
                    val slot = comparisonSlots[row.target]
                    val compared = slot != null
                    CompareChip(
                        name = row.displayName,
                        color = slot?.let { SeriesPalette.color(it) },
                        compared = compared,
                        enabled = compared || !compareFull,
                        onClick = { onToggleCompare(row.target) },
                    )
                }
                if (snapshot.visibleGuests.size > QUICK_COMPARE_CHIP_LIMIT) {
                    MiniAction("More…", onClick = onOpenComparePicker)
                }
            }
        }
    }
}

/** Comparison section: up to 6 chosen guests or nodes on one MetricChart with sticky SeriesPalette colours. */
@Composable
internal fun FleetComparisonSection(
    metric: FleetMetric,
    items: List<ComparisonItem>,
    view: MetricTimeView,
    onToggleCompare: (FleetTarget) -> Unit,
    onClear: () -> Unit,
    onOpenPicker: () -> Unit,
) {
    val hidden = Appearance.showcase
    val chartSeries = remember(items, hidden) {
        items.map { item ->
            ChartSeries(
                id = item.target.stableId,
                name = if (!hidden) item.label else (if (item.target is FleetTarget.NodeTarget) "Node" else "Guest") + " ${'A' + item.slot}",
                color = SeriesPalette.color(item.slot),
                band = item.band,
                style = if (item.slot >= SeriesPalette.size) SeriesStyle.Dashed else SeriesStyle.Line,
            )
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = ApartOrWrapped,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("Comparison", suffix = "${items.size} / $MAX_COMPARISON_TARGETS")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                MiniAction("Choose guests or nodes", onClick = onOpenPicker)
                if (items.isNotEmpty()) {
                    MiniAction("Clear", onClick = onClear)
                }
            }
        }

        if (items.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items.forEach { item ->
                    val swatch = SeriesPalette.color(item.slot)
                    Row(
                        Modifier
                            .heightIn(min = 26.dp)
                            .background(Tech.Raised, Tech.Control)
                            .border(1.dp, swatch.copy(alpha = 0.7f), Tech.Control)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(10.dp, 4.dp).background(swatch))
                        Text(
                            item.label,
                            Modifier.identity(),
                            fontFamily = Tech.Mono,
                            fontSize = 11.sp,
                            color = Tech.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            Modifier
                                .clickable(role = Role.Button) { onToggleCompare(item.target) }
                                .semantics { contentDescription = "Remove ${item.label} from comparison" }
                                .padding(horizontal = 3.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("×", fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Muted)
                        }
                    }
                }
            }

            MetricChart(
                title = "Compare: ${metric.label}",
                note = metric.note,
                series = chartSeries,
                unit = metric.unit,
                view = view,
                ceiling = metric.ceiling,
                plotHeight = 156.dp,
                emptyNote = "No readings in this window",
            )
        } else {
            TechPanel(Modifier.fillMaxWidth(), padding = 12.dp) {
                Text(
                    "Choose up to $MAX_COMPARISON_TARGETS guests or nodes to compare on one chart.",
                    fontSize = 12.sp,
                    color = Tech.Muted,
                )
            }
        }
    }
}

/** Busiest guests section: four top-5 tables (CPU, Memory, Disk, Network) tied to the active window. */
@Composable
internal fun FleetBusiestSection(
    snapshot: FleetSnapshot,
    view: MetricTimeView,
    comparisonSlots: Map<FleetTarget, Int>,
    pageWidth: Dp,
    onOpenGuest: (Guest) -> Unit,
    onToggleCompare: (FleetTarget) -> Unit,
) {
    val windowLabel = view.preset?.label ?: "window"
    val suffix = if (snapshot.busiestPartial) {
        "of the ${snapshot.busiestSampleCount} guests shown"
    } else {
        "avg · $windowLabel"
    }
    val cardNote = if (snapshot.busiestPartial) {
        "$windowLabel · of the ${snapshot.busiestSampleCount} guests shown"
    } else {
        "avg · $windowLabel"
    }
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
    val compareFull = comparisonSlots.size >= MAX_COMPARISON_TARGETS
    val twoCols = pageWidth >= 740.dp * fontScale

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel("Busiest guests", suffix = suffix)
        val cards = listOf(
            Triple("Busiest CPU", FleetMetric.Cpu, snapshot.busiestCpu),
            Triple("Busiest memory", FleetMetric.Memory, snapshot.busiestMemory),
            Triple("Busiest disk", FleetMetric.Disk, snapshot.busiestDisk),
            Triple("Busiest network", FleetMetric.Network, snapshot.busiestNetwork),
        )
        if (twoCols) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                cards.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEach { (title, metric, entries) ->
                            BusiestCard(
                                title = title,
                                note = cardNote,
                                metric = metric,
                                entries = entries,
                                comparisonSlots = comparisonSlots,
                                compareFull = compareFull,
                                onOpenGuest = onOpenGuest,
                                onToggleCompare = onToggleCompare,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                cards.forEach { (title, metric, entries) ->
                    BusiestCard(
                        title = title,
                        note = cardNote,
                        metric = metric,
                        entries = entries,
                        comparisonSlots = comparisonSlots,
                        compareFull = compareFull,
                        onOpenGuest = onOpenGuest,
                        onToggleCompare = onToggleCompare,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun BusiestCard(
    title: String,
    note: String,
    metric: FleetMetric,
    entries: List<BusiestEntry>,
    comparisonSlots: Map<FleetTarget, Int>,
    compareFull: Boolean,
    onOpenGuest: (Guest) -> Unit,
    onToggleCompare: (FleetTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val maxVal = remember(entries) { entries.maxOfOrNull { it.average }?.takeIf { it > 0.0 } ?: 1.0 }
    TechPanel(modifier, padding = 10.dp) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = ApartOrWrapped,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink, maxLines = 1)
            Text(note, fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted, maxLines = 1)
        }
        Spacer(Modifier.height(6.dp))
        if (entries.isEmpty()) {
            Text("No readings in this window", fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Muted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                entries.forEach { entry ->
                    val frac = when (metric) {
                        FleetMetric.Cpu, FleetMetric.Memory -> entry.average.toFloat().coerceIn(0f, 1f)
                        else -> (entry.average / maxVal).toFloat().coerceIn(0f, 1f)
                    }
                    val barColor = when (metric) {
                        FleetMetric.Cpu -> MetricThresholds.Load.tone(entry.average).color
                        FleetMetric.Memory -> MetricThresholds.Capacity.tone(entry.average).color
                        else -> SeriesPalette.color(0)
                    }
                    val compared = entry.target in comparisonSlots
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                entry.displayName,
                                Modifier
                                    .weight(1f)
                                    .identity()
                                    .clickable(role = Role.Button) { onOpenGuest(entry.guest) }
                                    .semantics { contentDescription = "Open ${entry.displayName}" },
                                fontFamily = Tech.Mono,
                                fontSize = 11.sp,
                                color = Tech.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                formatMetric(entry.average, metric.unit),
                                fontFamily = Tech.Mono,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Tech.Ink,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                softWrap = false,
                            )
                            CompareToggleButton(
                                label = entry.displayName,
                                compared = compared,
                                enabled = compared || !compareFull,
                                onClick = { onToggleCompare(entry.target) },
                            )
                        }
                        val track = Tech.Edge.copy(alpha = 0.45f)
                        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                            drawRect(track)
                            if (frac > 0f) drawRect(barColor, size = Size(size.width * frac, size.height))
                        }
                    }
                }
            }
        }
    }
}

/** Nodes section: one line per node with CPU, memory, IO wait and network small multiples. */
@Composable
internal fun FleetNodesSection(
    nodes: List<NodeSmallMultiples>,
    view: MetricTimeView,
    comparisonSlots: Map<FleetTarget, Int>,
    pageWidth: Dp,
    /** Null where a node has no page of its own. */
    onOpenNode: ((String) -> Unit)?,
    onToggleCompare: (FleetTarget) -> Unit,
) {
    if (nodes.isEmpty()) return
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
    val compareFull = comparisonSlots.size >= MAX_COMPARISON_TARGETS
    val cols = when {
        pageWidth >= 1140.dp * fontScale -> 4
        pageWidth >= 660.dp * fontScale -> 2
        else -> 1
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel("Nodes", suffix = "${nodes.size}")
        nodes.forEach { row ->
            val compared = row.node.target in comparisonSlots
            TechPanel(Modifier.fillMaxWidth(), padding = 10.dp) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = ApartOrWrapped,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            row.displayName,
                            Modifier
                                .identity()
                                .then(if (onOpenNode == null) Modifier else Modifier
                                    .clickable(role = Role.Button) { onOpenNode(row.node.name) }
                                    .semantics { contentDescription = "Open node ${row.displayName}" }),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Tech.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        when (row.node.status.lowercase()) {
                            "online" -> HealthyTag("Online")
                            "offline" -> AttentionTag("Offline")
                            else -> NeutralTag(row.node.status)
                        }
                    }
                    CompareToggleButton(
                        label = "node ${row.displayName}",
                        compared = compared,
                        enabled = compared || !compareFull,
                        onClick = { onToggleCompare(row.node.target) },
                    )
                }
                Spacer(Modifier.height(6.dp))

                val cpuSeries = remember(row.node.target, row.cpu) {
                    listOf(ChartSeries("cpu", "CPU", SeriesPalette.color(0), row.cpu))
                }
                val memSeries = remember(row.node.target, row.memory) {
                    listOf(ChartSeries("mem", "Memory", SeriesPalette.color(1), row.memory))
                }
                val waitSeries = remember(row.node.target, row.ioWait) {
                    listOf(ChartSeries("wait", "IO wait", SeriesPalette.color(2), row.ioWait))
                }
                val netSeries = remember(row.node.target, row.netIn, row.netOut) {
                    listOf(
                        ChartSeries("in", "In", SeriesPalette.color(1), row.netIn),
                        ChartSeries("out", "Out", SeriesPalette.color(0), row.netOut, below = true),
                    )
                }
                val memNote = row.memoryTotalBytes?.let { "of ${formatMetric(it, MetricUnit.Bytes)}" }

                val charts = listOf<@Composable (Modifier) -> Unit>(
                    { mod ->
                        MetricChart(
                            "CPU", cpuSeries, MetricUnit.Fraction, view,
                            modifier = mod, ceiling = 1.0, plotHeight = 84.dp, emptyNote = "No readings",
                        )
                    },
                    { mod ->
                        MetricChart(
                            "Memory", memSeries, MetricUnit.Fraction, view,
                            modifier = mod, note = memNote, ceiling = 1.0, plotHeight = 84.dp, emptyNote = "No readings",
                        )
                    },
                    { mod ->
                        MetricChart(
                            "IO wait", waitSeries, MetricUnit.Fraction, view,
                            modifier = mod, plotHeight = 84.dp, emptyNote = "No readings",
                        )
                    },
                    { mod ->
                        MetricChart(
                            "Network", netSeries, MetricUnit.BytesPerSecond, view,
                            modifier = mod, note = "in / out", plotHeight = 84.dp, emptyNote = "No readings",
                        )
                    },
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    charts.chunked(cols).forEach { chunk ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            chunk.forEach { drawChart -> drawChart(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompareChip(
    name: String,
    color: Color?,
    compared: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val edge = when {
        color != null -> color
        !enabled -> Tech.Edge.copy(alpha = 0.45f)
        else -> Tech.Edge
    }
    Row(
        Modifier
            .heightIn(min = 24.dp)
            .focusRing(focused, Tech.Control, gap = 2.dp)
            .background(if (compared) Tech.Raised else Tech.Panel, Tech.Control)
            .border(1.dp, edge, Tech.Control)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                contentDescription = if (compared) "Remove $name from comparison" else "Add $name to comparison"
            }
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (color != null) {
            Box(Modifier.size(8.dp, 4.dp).background(color))
        }
        Text(
            name,
            Modifier.identity(),
            fontFamily = Tech.Mono,
            fontSize = 10.sp,
            color = if (compared) Tech.Ink else if (enabled) Tech.Muted else Tech.Disabled,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (compared) "✓" else "+",
            fontFamily = Tech.Mono,
            fontSize = 10.sp,
            color = if (compared) Tech.Amber else Tech.Muted,
        )
    }
}

@Composable
private fun CompareToggleButton(
    label: String,
    compared: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val tip = if (compared) "Remove from comparison" else if (enabled) "Add to comparison" else "At most $MAX_COMPARISON_TARGETS compared"
    HelpTip(tip) {
        Box(
            Modifier
                .heightIn(min = 22.dp)
                .focusRing(focused, Tech.Control, gap = 2.dp)
                .background(if (compared) Tech.AmberWash else Color.Transparent, Tech.Control)
                .border(1.dp, if (compared) Tech.Amber else Tech.Edge, Tech.Control)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .semantics {
                    contentDescription = if (compared) "Remove $label from comparison" else "Add $label to comparison"
                }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (compared) "Comparing" else "Compare",
                fontFamily = Tech.Mono,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = when {
                    compared -> Tech.Amber
                    enabled -> Tech.Ink
                    else -> Tech.Disabled
                },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
