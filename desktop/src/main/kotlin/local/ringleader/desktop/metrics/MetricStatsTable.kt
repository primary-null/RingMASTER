@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.Tech
import local.ringleader.desktop.dimmed
import local.ringleader.desktop.focusRing

/**
 * Plain click on a stats row: isolates [seriesId] (hides every other series), or restores all when
 * [seriesId] is already the only visible series.
 */
fun isolateSeries(allIds: List<String>, hidden: Set<String>, seriesId: String): Set<String> {
    if (allIds.size <= 1) return emptySet()
    val visible = allIds.filter { it !in hidden }
    return if (visible.size == 1 && visible.first() == seriesId) {
        emptySet()
    } else {
        allIds.filter { it != seriesId }.toSet()
    }
}

/** What the first column shows: the value under the cursor, or the latest one while it is recent enough to be called that. */
private fun currentValue(series: ChartSeries, stats: BandStats, view: MetricTimeView): Double? {
    val cursor = view.cursor
    if (cursor != null) return valueAtCursor(series.band, cursor, view.from, view.to)
    return stats.latest.takeUnless { view.live && outOfDate(series.band, view.to) }
}

/** Ctrl+click on a stats row: hides or shows [seriesId] without touching the other series. */
fun toggleSeriesHidden(hidden: Set<String>, seriesId: String): Set<String> =
    if (seriesId in hidden) hidden - seriesId else hidden + seriesId

/** The widths of the number columns, the same in every row, so each figure stands under its heading. */
private class ColumnWidths(val first: Dp, val rest: Dp)

/** Characters of the longest value of [unit]: "1023 MiB/s". A character of the table's font is 0.6 of its size wide. */
private fun longestValue(unit: MetricUnit): Int = when (unit) {
    MetricUnit.BytesPerSecond, MetricUnit.MegabitsPerSecond -> 10
    else -> 8
}

/**
 * Stats table under a [MetricChart]: colour key, series name, value now (or at cursor), min, avg, max.
 *
 * In narrow panels (300 dp or scaled text) each row puts its four figures on a second line instead of
 * dropping any column. All cells are ordinary readable [Text] nodes.
 */
@Composable
internal fun MetricStatsTable(
    series: List<ChartSeries>,
    stats: Map<String, BandStats>,
    stackedTotalStats: BandStats?,
    stackedTotal: MetricBand?,
    unit: MetricUnit,
    view: MetricTimeView,
    hidden: Set<String>,
    hoveredSeriesId: String?,
    onRowClick: (id: String, toggleSingle: Boolean) -> Unit,
    onHoverRow: (String?) -> Unit,
) {
    val cursor = view.cursor
    val pinned = view.cursorPinned
    val nowHeading = if (cursor == null) (if (view.live) "Now" else "Last") else formatCursorTime(cursor, view.span)
    val visibleSeries = series.filter { it.id !in hidden }
    val totalNow = when {
        stackedTotalStats == null || stackedTotal == null -> null
        cursor != null -> stackedTotalAt(visibleSeries.map { it.band }, cursor)
        else -> stackedTotalStats.latest.takeUnless { view.live && outOfDate(stackedTotal, view.to) }
    }

    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.5f)
    val column = maxOf(58.dp, with(density) { (longestValue(unit) * 6.7f).sp.toDp() })
    val columns = ColumnWidths(maxOf(column, with(density) { (nowHeading.length * 6.1f).sp.toDp() }), column)
    var widthPx by remember { mutableIntStateOf(0) }
    val wide = widthPx > 0 && with(density) { widthPx.toDp() } >= column * 4 + 108.dp * fontScale
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).onSizeChanged { widthPx = it.width }) {
        if (wide) {
            WideHeader(nowHeading, pinned, columns)
            series.forEach { s ->
                val isHidden = s.id in hidden
                val st = stats[s.id] ?: BandStats(null, null, null, null)
                val nowVal = currentValue(s, st, view)
                WideSeriesRow(
                    series = s,
                    columns = columns,
                    nowText = formatMetric(nowVal, unit),
                    minText = formatMetric(st.min, unit),
                    avgText = formatMetric(st.avg, unit),
                    maxText = formatMetric(st.max, unit),
                    hidden = isHidden,
                    dimmed = hoveredSeriesId != null && hoveredSeriesId != s.id,
                    onClick = { toggle -> onRowClick(s.id, toggle) },
                    onHover = { inside -> onHoverRow(if (inside) s.id else null) },
                )
            }
            if (stackedTotalStats != null && visibleSeries.size >= 2) {
                WideTotalRow(
                    columns = columns,
                    nowText = formatMetric(totalNow, unit),
                    minText = formatMetric(stackedTotalStats.min, unit),
                    avgText = formatMetric(stackedTotalStats.avg, unit),
                    maxText = formatMetric(stackedTotalStats.max, unit),
                )
            }
        } else {
            series.forEach { s ->
                val isHidden = s.id in hidden
                val st = stats[s.id] ?: BandStats(null, null, null, null)
                val nowVal = currentValue(s, st, view)
                CompactSeriesRow(
                    series = s,
                    nowHeading = nowHeading,
                    pinned = pinned,
                    nowText = formatMetric(nowVal, unit),
                    minText = formatMetric(st.min, unit),
                    avgText = formatMetric(st.avg, unit),
                    maxText = formatMetric(st.max, unit),
                    hidden = isHidden,
                    dimmed = hoveredSeriesId != null && hoveredSeriesId != s.id,
                    onClick = { toggle -> onRowClick(s.id, toggle) },
                    onHover = { inside -> onHoverRow(if (inside) s.id else null) },
                )
            }
            if (stackedTotalStats != null && visibleSeries.size >= 2) {
                CompactTotalRow(
                    nowHeading = nowHeading,
                    pinned = pinned,
                    nowText = formatMetric(totalNow, unit),
                    minText = formatMetric(stackedTotalStats.min, unit),
                    avgText = formatMetric(stackedTotalStats.avg, unit),
                    maxText = formatMetric(stackedTotalStats.max, unit),
                )
            }
        }
    }
}

@Composable
private fun WideHeader(nowHeading: String, pinned: Boolean, columns: ColumnWidths) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Series", Modifier.weight(1f), fontSize = 10.sp, fontFamily = Tech.Mono, color = Tech.Muted, maxLines = 1)
        HeaderCell(nowHeading, columns.first, color = if (pinned) Tech.Amber else Tech.Muted)
        HeaderCell("Min", columns.rest)
        HeaderCell("Avg", columns.rest)
        HeaderCell("Max", columns.rest)
    }
}

@Composable
private fun HeaderCell(label: String, width: Dp, color: Color = Tech.Muted) {
    Text(
        label,
        Modifier.widthIn(min = width),
        fontSize = 10.sp,
        fontFamily = Tech.Mono,
        color = color,
        textAlign = TextAlign.End,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun WideSeriesRow(
    series: ChartSeries,
    columns: ColumnWidths,
    nowText: String,
    minText: String,
    avgText: String,
    maxText: String,
    hidden: Boolean,
    dimmed: Boolean,
    onClick: (toggleSingle: Boolean) -> Unit,
    onHover: (Boolean) -> Unit,
) {
    val highContrast = Appearance.palette.highContrast
    val inkColor = when {
        hidden -> if (highContrast) Tech.Disabled else Tech.Muted.copy(alpha = 0.45f)
        dimmed -> Tech.Ink.dimmed(0.55f)
        else -> Tech.Ink
    }
    val valueColor = when {
        hidden -> if (highContrast) Tech.Disabled else Tech.Muted.copy(alpha = 0.45f)
        dimmed -> Tech.Ink.dimmed(0.55f)
        else -> Tech.Ink
    }

    Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.35f)))
    Row(
        Modifier
            .fillMaxWidth()
            .seriesRowPointer(onClick = onClick, onHover = onHover)
            .seriesRowKeys(series.name, hidden, onClick)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SeriesKeySwatch(series.color, series.style, hidden)
            Text(
                if (hidden && highContrast) "${series.name} (hidden)" else series.name,
                fontSize = 11.sp,
                fontFamily = Tech.Mono,
                color = inkColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ValueCell(nowText, columns.first, valueColor, FontWeight.Medium)
        ValueCell(minText, columns.rest, valueColor)
        ValueCell(avgText, columns.rest, valueColor)
        ValueCell(maxText, columns.rest, valueColor)
    }
}

@Composable
private fun WideTotalRow(columns: ColumnWidths, nowText: String, minText: String, avgText: String, maxText: String) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.65f)))
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Total", Modifier.weight(1f), fontSize = 11.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.SemiBold, color = Tech.Muted, maxLines = 1)
        ValueCell(nowText, columns.first, Tech.Ink, FontWeight.SemiBold)
        ValueCell(minText, columns.rest, Tech.Muted)
        ValueCell(avgText, columns.rest, Tech.Muted)
        ValueCell(maxText, columns.rest, Tech.Muted)
    }
}

@Composable
private fun CompactSeriesRow(
    series: ChartSeries,
    nowHeading: String,
    pinned: Boolean,
    nowText: String,
    minText: String,
    avgText: String,
    maxText: String,
    hidden: Boolean,
    dimmed: Boolean,
    onClick: (toggleSingle: Boolean) -> Unit,
    onHover: (Boolean) -> Unit,
) {
    val highContrast = Appearance.palette.highContrast
    val inkColor = when {
        hidden -> if (highContrast) Tech.Disabled else Tech.Muted.copy(alpha = 0.45f)
        dimmed -> Tech.Ink.dimmed(0.55f)
        else -> Tech.Ink
    }

    Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.35f)))
    Column(
        Modifier
            .fillMaxWidth()
            .seriesRowPointer(onClick = onClick, onHover = onHover)
            .seriesRowKeys(series.name, hidden, onClick)
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SeriesKeySwatch(series.color, series.style, hidden)
            Text(
                if (hidden && highContrast) "${series.name} (hidden)" else series.name,
                fontSize = 11.sp,
                fontFamily = Tech.Mono,
                color = inkColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(Modifier.fillMaxWidth().padding(start = 18.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactStatCell(nowHeading, nowText, labelColor = if (pinned) Tech.Amber else Tech.Muted, valueColor = inkColor, Modifier.weight(1f))
            CompactStatCell("Min", minText, Tech.Muted, inkColor, Modifier.weight(1f))
            CompactStatCell("Avg", avgText, Tech.Muted, inkColor, Modifier.weight(1f))
            CompactStatCell("Max", maxText, Tech.Muted, inkColor, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CompactTotalRow(nowHeading: String, pinned: Boolean, nowText: String, minText: String, avgText: String, maxText: String) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.65f)))
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Total", fontSize = 11.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.SemiBold, color = Tech.Muted, maxLines = 1)
        Row(Modifier.fillMaxWidth().padding(start = 18.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactStatCell(nowHeading, nowText, if (pinned) Tech.Amber else Tech.Muted, Tech.Ink, Modifier.weight(1f))
            CompactStatCell("Min", minText, Tech.Muted, Tech.Muted, Modifier.weight(1f))
            CompactStatCell("Avg", avgText, Tech.Muted, Tech.Muted, Modifier.weight(1f))
            CompactStatCell("Max", maxText, Tech.Muted, Tech.Muted, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CompactStatCell(label: String, value: String, labelColor: Color, valueColor: Color, modifier: Modifier) {
    Column(modifier) {
        Text(label, fontSize = 9.sp, fontFamily = Tech.Mono, color = labelColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, fontSize = 10.sp, fontFamily = Tech.Mono, color = valueColor, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
    }
}

@Composable
private fun ValueCell(text: String, width: Dp, color: Color, weight: FontWeight = FontWeight.Normal) {
    Text(
        text,
        Modifier.widthIn(min = width),
        fontSize = 11.sp,
        fontFamily = Tech.Mono,
        fontWeight = weight,
        color = color,
        textAlign = TextAlign.End,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun SeriesKeySwatch(color: Color, style: SeriesStyle, hidden: Boolean) {
    Canvas(Modifier.size(12.dp, 8.dp)) {
        val c = if (hidden) color.copy(alpha = 0.3f) else color
        val cy = size.height / 2f
        if (style == SeriesStyle.Dashed) {
            drawLine(c, Offset(0f, cy), Offset(size.width, cy), 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
        } else {
            drawLine(c, Offset(0f, cy), Offset(size.width, cy), 3.dp.toPx())
        }
    }
}

/** The same for the keyboard and screen readers: Enter or Space is the click, with Ctrl it hides or shows only this row. */
@Composable
private fun Modifier.seriesRowKeys(name: String, hidden: Boolean, click: (toggleSingle: Boolean) -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    return this
        .focusRing(focused)
        .onKeyEvent { event ->
            if (event.key != Key.Enter && event.key != Key.NumPadEnter && event.key != Key.Spacebar) return@onKeyEvent false
            if (event.type == KeyEventType.KeyDown) click(event.isCtrlPressed || event.isMetaPressed)
            true
        }
        .semantics {
            role = Role.Button
            contentDescription = name
            stateDescription = if (hidden) "Hidden" else "Shown"
            onClick("Show only this line, or all again") { click(false); true }
            customActions = listOf(CustomAccessibilityAction(if (hidden) "Show this line" else "Hide this line") { click(true); true })
        }
        .focusable(interactionSource = interaction)
}

private fun Modifier.seriesRowPointer(
    onClick: (toggleSingle: Boolean) -> Unit,
    onHover: (Boolean) -> Unit,
): Modifier = this
    .pointerHoverIcon(PointerIcon.Hand)
    .onPointerEvent(PointerEventType.Enter) { onHover(true) }
    .onPointerEvent(PointerEventType.Exit) { onHover(false) }
    .onPointerEvent(PointerEventType.Press) { event ->
        if (event.buttons.isPrimaryPressed) {
            val toggleSingle = event.keyboardModifiers.isCtrlPressed || event.keyboardModifiers.isMetaPressed
            onClick(toggleSingle)
        }
    }
