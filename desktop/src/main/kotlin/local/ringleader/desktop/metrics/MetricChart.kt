@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.HelpTip
import local.ringleader.desktop.MetricColors
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Tech
import local.ringleader.desktop.historyChartDescription
import kotlin.math.abs

/** Stroke treatment of one [ChartSeries]. */
enum class SeriesStyle { Line, Dashed, Muted }

/** One plotted series. Set [below] = true to mirror under the zero line while keeping positive labels. */
data class ChartSeries(
    val id: String,
    val name: String,
    val color: Color,
    val band: MetricBand,
    val style: SeriesStyle = SeriesStyle.Line,
    val below: Boolean = false,
)

/** A task or event duration drawn as a shaded band with a bar along its top edge; [to] null means still running. */
data class ChartSpan(
    val from: Double,
    val to: Double?,
    val label: String,
    val tone: MetricTone = MetricTone.Neutral,
)

/** A horizontal dashed reference line (such as "Assigned 16 GiB" or "Slow, 10 ms"). */
data class ChartLimit(
    val value: Double,
    val label: String,
    val tone: MetricTone = MetricTone.Neutral,
)

/** How multiple series are drawn in one [MetricChart]. */
enum class ChartShape { Lines, Stacked }

private val TIME_AXIS_HEIGHT = 16.dp

/**
 * Reusable time-series chart with shared [MetricTimeView], straight decimated segments, gaps, min-max envelopes,
 * task spans, reference limits, responsive stats table, floating multi-series tooltip, and keyboard access.
 */
@Composable
fun MetricChart(
    title: String,
    series: List<ChartSeries>,
    unit: MetricUnit,
    view: MetricTimeView,
    modifier: Modifier = Modifier,
    note: String? = null,
    shape: ChartShape = ChartShape.Lines,
    spans: List<ChartSpan> = emptyList(),
    limits: List<ChartLimit> = emptyList(),
    ceiling: Double? = null,
    plotHeight: Dp = 130.dp,
    emptyNote: String = "No samples yet",
    onExpand: (() -> Unit)? = null,
) {
    val seriesIds = remember(series) { series.map { it.id } }
    var hidden by remember(seriesIds) { mutableStateOf(emptySet<String>()) }
    var hoveredRow by remember { mutableStateOf<String?>(null) }

    val from = view.from
    val to = view.to
    val visibleSeries = remember(series, hidden) { series.filter { it.id !in hidden } }
    val statsById = remember(series, from, to) {
        series.associate { s -> s.id to computeBandStats(s.band, from, to) }
    }
    val total = remember(shape, visibleSeries, from, to) {
        if (shape != ChartShape.Stacked || visibleSeries.size < 2) null else stackedTotal(visibleSeries.map { it.band }, from, to)
    }
    val stackedTotalStats = remember(total) { total?.let { computeBandStats(it, from, to) } }
    val mirrored = remember(shape, visibleSeries) { shape == ChartShape.Lines && visibleSeries.any { it.below } }
    val peak = remember(shape, visibleSeries, statsById, stackedTotalStats, limits) {
        var hi = 0.0
        if (shape == ChartShape.Stacked && stackedTotalStats?.max != null) {
            hi = maxOf(hi, stackedTotalStats.max)
        }
        for (s in visibleSeries) {
            val st = statsById[s.id] ?: continue
            st.max?.let { hi = maxOf(hi, abs(it)) }
            st.min?.let { hi = maxOf(hi, abs(it)) }
        }
        for (lim in limits) {
            if (lim.value.isFinite()) hi = maxOf(hi, abs(lim.value))
        }
        hi
    }
    val axis = remember(unit, peak, ceiling, mirrored) {
        metricAxis(unit, peak, ceiling = ceiling, mirrored = mirrored)
    }

    val hasAnySample = remember(visibleSeries, statsById) {
        visibleSeries.any { (statsById[it.id]?.latest) != null }
    }
    val primarySeries = remember(visibleSeries) {
        visibleSeries.firstOrNull { it.style == SeriesStyle.Line } ?: visibleSeries.firstOrNull()
    }
    val primaryStats = primarySeries?.let { statsById[it.id] }
    val description = remember(title, unit, primaryStats, stackedTotalStats, shape) {
        val st = if (shape == ChartShape.Stacked && stackedTotalStats != null) stackedTotalStats else primaryStats
        if (st?.latest == null) {
            historyChartDescription(title, null, null, null, null)
        } else {
            historyChartDescription(
                title = title,
                latest = formatMetric(st.latest, unit),
                min = formatMetric(st.min, unit),
                avg = formatMetric(st.avg, unit),
                max = formatMetric(st.max, unit),
            )
        }
    }

    MetricPanel(modifier.fillMaxWidth(), padding = 10.dp) {
        // Header: title, optional note and optional expand control; wraps cleanly in narrow panels.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Tech.Ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!note.isNullOrBlank()) {
                    Text(
                        note,
                        fontSize = 11.sp,
                        color = Tech.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onExpand != null) {
                HelpTip("Open large") { MiniAction("⤢", onClick = onExpand) }
            }
        }
        Spacer(Modifier.height(4.dp))

        if (!hasAnySample) {
            MetricEmptyPlot(plotHeight, emptyNote, description)
        } else {
            MetricInteractivePlot(
                view = view,
                visibleSeries = visibleSeries,
                shape = shape,
                unit = unit,
                axis = axis,
                spans = spans,
                limits = limits,
                hoveredSeriesId = hoveredRow,
                plotHeight = plotHeight,
                description = description,
            )
        }

        if (series.isNotEmpty()) {
            MetricStatsTable(
                series = series,
                stats = statsById,
                stackedTotalStats = stackedTotalStats,
                stackedTotal = total,
                unit = unit,
                view = view,
                hidden = hidden,
                hoveredSeriesId = hoveredRow,
                onRowClick = { id, toggleSingle ->
                    hidden = if (toggleSingle) toggleSeriesHidden(hidden, id) else isolateSeries(seriesIds, hidden, id)
                },
                onHoverRow = { hoveredRow = it },
            )
        }
    }
}

@Composable
private fun MetricEmptyPlot(plotHeight: Dp, emptyNote: String, description: String) {
    Box(
        Modifier.fillMaxWidth().height(plotHeight).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(2f, 4f))
            repeat(4) { n ->
                val y = size.height * (n + 1) / 4f - 1f
                drawLine(MetricColors.gridFaint, Offset(0f, y), Offset(size.width, y), 1f, pathEffect = dash)
            }
        }
        Text(emptyNote, color = Tech.Muted, fontSize = 11.sp, fontFamily = Tech.Mono)
    }
}

@Composable
private fun MetricInteractivePlot(
    view: MetricTimeView,
    visibleSeries: List<ChartSeries>,
    shape: ChartShape,
    unit: MetricUnit,
    axis: MetricAxis,
    spans: List<ChartSpan>,
    limits: List<ChartLimit>,
    hoveredSeriesId: String?,
    plotHeight: Dp,
    description: String,
) {
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.5f)
    val measurer = rememberTextMeasurer(cacheSize = 32)
    val axisColor = MetricColors.axis
    val labelStyle = remember(axisColor, Tech.Mono) { TextStyle(fontSize = 9.sp, fontFamily = Tech.Mono, color = axisColor) }
    val gutterPx = remember(axis, density, labelStyle) {
        measureYAxisGutter(
            axis = axis,
            measurer = measurer,
            style = labelStyle,
            padPx = with(density) { 10.dp.toPx() },
            minGutterPx = with(density) { (36.dp * fontScale).toPx() },
        )
    }

    var boxWidthPx by remember { mutableFloatStateOf(300f) }
    val plotWidthPx = (boxWidthPx - gutterPx).coerceAtLeast(1f)
    val plotHeightPx = with(density) { plotHeight.toPx().coerceAtLeast(1f) }
    val insetPx = with(density) { 2.dp.toPx() }
    val from = view.from
    val to = view.to

    val timeLabels = remember(from, to, plotWidthPx, gutterPx, density, labelStyle) {
        placeTimeLabels(
            from = from,
            to = to,
            plotWidth = plotWidthPx,
            gutter = gutterPx,
            measurer = measurer,
            style = labelStyle,
            minGapPx = with(density) { 8.dp.toPx() },
            spacingPx = with(density) { 18.dp.toPx() },
        )
    }

    // Distinct sorted sample times in the visible window for keyboard stepping and cursor snapping.
    val sampleTimes = remember(visibleSeries, from, to) { collectWindowTimes(visibleSeries, from, to) }

    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var dragFrom by remember { mutableStateOf<Float?>(null) }
    var dragTo by remember { mutableStateOf<Float?>(null) }
    var pointerHovered by remember { mutableStateOf(false) }
    var pointerX by remember { mutableStateOf<Float?>(null) }
    var pointerY by remember { mutableStateOf<Float?>(null) }
    var ownsPin by remember { mutableStateOf(false) }

    val geom = PlotGeometry(gutterPx, plotWidthPx, plotHeightPx, insetPx, axis.bottom, axis.top, from, to)
    // A live reading changes the samples during a drag, so the gesture below looks these up instead of starting again.
    val plot by rememberUpdatedState(PlotPointer(gutterPx, plotWidthPx, sampleTimes))
    fun liveTimeAt(px: Float): Double =
        view.from + (((px - plot.left) / plot.width.coerceAtLeast(1f)).coerceIn(0f, 1f)) * view.span

    fun snapTime(px: Float): Double? {
        val times = plot.times
        if (times.isEmpty()) return null
        val t = liveTimeAt(px)
        val idx = findNearestIndex(times, t)
        return if (idx >= 0) times[idx] else t
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(plotHeight + TIME_AXIS_HEIGHT * fontScale)
            .onSizeChanged { boxWidthPx = it.width.toFloat().coerceAtLeast(1f) }
            .semantics { contentDescription = description }
            .onFocusChanged { state ->
                if (state.isFocused && view.cursor == null && sampleTimes.isNotEmpty()) {
                    view.stepCursor(sampleTimes[sampleTimes.lastIndex])
                }
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                handleChartKey(event.key, event.isShiftPressed, view, sampleTimes)
            }
            .focusable(interactionSource = interaction)
            .onPointerEvent(PointerEventType.Enter) { pointerHovered = true }
            .onPointerEvent(PointerEventType.Move) { event ->
                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                pointerHovered = true
                if (pos.x >= gutterPx) {
                    pointerX = pos.x
                    pointerY = pos.y
                    snapTime(pos.x)?.let { view.hoverCursor(it) }
                }
            }
            .onPointerEvent(PointerEventType.Exit) {
                pointerHovered = false
                pointerX = null
                pointerY = null
                if (!focused) view.clearHover()
            }
            .onPointerEvent(PointerEventType.Scroll) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                // Plain wheel must pass through so the page scrolls; only Ctrl+wheel zooms about the pointer.
                if (!event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
                val anchor = liveTimeAt(change.position.x)
                val factor = if (change.scrollDelta.y < 0f) 0.8 else 1.25
                view.zoomAround(anchor, factor)
                change.consume()
            }
            .pointerInput(view) {
                var lastClickMs = 0L
                var lastClickX = 0f
                awaitPointerEventScope {
                    while (true) {
                        val downEvent = awaitPointerEvent()
                        if (downEvent.type != PointerEventType.Press) continue
                        val primary = downEvent.buttons.isPrimaryPressed
                        val middle = downEvent.buttons.isTertiaryPressed
                        if (!primary && !middle) continue
                        val downPos = downEvent.changes.firstOrNull()?.position ?: continue
                        if (downPos.x < plot.left) continue

                        val isPan = middle || downEvent.keyboardModifiers.isShiftPressed
                        val startX = downPos.x
                        var lastX = startX
                        var dragged = false

                        while (true) {
                            val next = awaitPointerEvent()
                            val change = next.changes.firstOrNull() ?: break
                            val stillDown = next.buttons.isPrimaryPressed || next.buttons.isTertiaryPressed
                            if (!stillDown || next.type == PointerEventType.Release) {
                                break
                            }
                            if (next.type == PointerEventType.Move) {
                                val x = change.position.x
                                if (!dragged && abs(x - startX) >= 6f) dragged = true
                                if (dragged) {
                                    if (isPan) {
                                        val dx = x - lastX
                                        if (dx != 0f) {
                                            view.panBy(-(dx / plot.width) * view.span)
                                        }
                                    } else {
                                        dragFrom = startX
                                        dragTo = x
                                    }
                                    lastX = x
                                    change.consume()
                                }
                            }
                        }

                        if (dragged && !isPan) {
                            val a = dragFrom
                            val b = dragTo
                            dragFrom = null
                            dragTo = null
                            if (a != null && b != null && abs(b - a) >= 6f) {
                                view.zoomTo(liveTimeAt(a), liveTimeAt(b))
                            }
                        } else if (!dragged && primary && !isPan) {
                            val now = System.currentTimeMillis()
                            if (now - lastClickMs <= 320L && abs(startX - lastClickX) <= 12f) {
                                lastClickMs = 0L
                                view.zoomBack()
                            } else {
                                lastClickMs = now
                                lastClickX = startX
                                val snapped = snapTime(startX)
                                val wasPinned = view.cursorPinned
                                view.togglePin(snapped)
                                ownsPin = !wasPinned && view.cursorPinned
                            }
                        } else {
                            dragFrom = null
                            dragTo = null
                        }
                    }
                }
            },
    ) {
        MetricPlotStaticLayer(
            series = visibleSeries,
            shape = shape,
            axis = axis,
            from = from,
            to = to,
            spans = spans,
            limits = limits,
            hoveredSeriesId = hoveredSeriesId,
            plotHeight = plotHeight,
            gutterPx = gutterPx,
            timeLabels = timeLabels,
            measurer = measurer,
        )
        MetricPlotOverlayLayer(
            view = view,
            series = visibleSeries,
            shape = shape,
            axis = axis,
            plotHeight = plotHeight,
            gutterPx = gutterPx,
            dragFrom = dragFrom,
            dragTo = dragTo,
            focused = focused,
        )
        MetricTooltipPopup(
            view = view,
            series = visibleSeries,
            shape = shape,
            unit = unit,
            geom = geom,
            pointerX = pointerX,
            pointerY = pointerY,
            active = pointerHovered || (ownsPin && view.cursorPinned),
        )
    }
}

/** Where the plot is and which samples it shows, for the pointer. */
private class PlotPointer(val left: Float, val width: Float, val times: DoubleArray)

/** Handles keyboard navigation and zoom shortcuts on a focused plot. */
internal fun handleChartKey(
    key: Key,
    shiftPressed: Boolean,
    view: MetricTimeView,
    sampleTimes: DoubleArray,
): Boolean {
    val step = if (shiftPressed) 10 else 1
    return when (key) {
        Key.DirectionLeft -> {
            if (sampleTimes.isEmpty()) return false
            val cur = view.cursor?.let { findNearestIndex(sampleTimes, it) } ?: sampleTimes.lastIndex
            val next = (cur - step).coerceAtLeast(0)
            view.stepCursor(sampleTimes[next])
            true
        }
        Key.DirectionRight -> {
            if (sampleTimes.isEmpty()) return false
            val cur = view.cursor?.let { findNearestIndex(sampleTimes, it) } ?: 0
            val next = (cur + step).coerceAtMost(sampleTimes.lastIndex)
            view.stepCursor(sampleTimes[next])
            true
        }
        Key.MoveHome -> {
            if (sampleTimes.isEmpty()) return false
            view.stepCursor(sampleTimes[0])
            true
        }
        Key.MoveEnd -> {
            if (sampleTimes.isEmpty()) return false
            view.stepCursor(sampleTimes[sampleTimes.lastIndex])
            true
        }
        Key.Plus, Key.Equals, Key.NumPadAdd -> {
            view.zoomAround(view.cursor ?: (view.from + view.span * 0.5), 0.8)
            true
        }
        Key.Minus, Key.NumPadSubtract -> {
            view.zoomAround(view.cursor ?: (view.from + view.span * 0.5), 1.25)
            true
        }
        Key.Backspace -> {
            view.zoomBack()
            true
        }
        Key.Enter, Key.NumPadEnter -> {
            val target = view.cursor ?: sampleTimes.lastOrNull()
            view.togglePin(target)
            true
        }
        Key.Escape -> {
            if (view.cursor == null && !view.cursorPinned) return false
            view.releaseCursor()
            true
        }
        else -> false
    }
}

/** Collects sorted distinct sample timestamps inside `[from, to]` from [series] (preferring the first non-empty band). */
internal fun collectWindowTimes(series: List<ChartSeries>, from: Double, to: Double): DoubleArray {
    val primary = series.firstOrNull { it.band.size > 0 } ?: return DoubleArray(0)
    val start = lowerBound(primary.band.times, from)
    val end = upperBound(primary.band.times, to)
    if (start >= end) return DoubleArray(0)
    return primary.band.times.copyOfRange(start, end)
}
