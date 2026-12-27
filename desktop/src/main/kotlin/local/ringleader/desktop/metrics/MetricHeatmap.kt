@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.ApartOrWrapped
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.MetricColors
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechPalette
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.abs

/** One entity row inside a [MetricHeatmap]. [marker] paints a colour bar beside the label when selected. */
data class HeatRow(
    val id: String,
    val name: String,
    val band: MetricBand,
    val marker: Color? = null,
)

/** Computed heatmap grid: `cells[row * cols + col]` holds the highest finite value in that time slot, or `NaN`. */
internal class HeatGrid(
    val rows: Int,
    val cols: Int,
    val cells: FloatArray,
) {
    fun at(row: Int, col: Int): Float = cells[row * cols + col]
}

/**
 * Buckets [rows] over `[from, to]` into [cols] time slots, keeping the highest value in each slot.
 *
 * Explicit `NaN` values or slots with no sample in range stay `Float.NaN` so missing data is visibly distinct from 0.
 */
internal fun computeHeatGrid(
    rows: List<HeatRow>,
    from: Double,
    to: Double,
    cols: Int,
): HeatGrid {
    val safeCols = cols.coerceAtLeast(1)
    val cells = FloatArray(rows.size * safeCols) { Float.NaN }
    if (rows.isEmpty() || !from.isFinite() || !to.isFinite() || to <= from) {
        return HeatGrid(rows.size, safeCols, cells)
    }
    val span = to - from

    for (r in rows.indices) {
        val band = rows[r].band
        if (band.size == 0) continue
        val start = lowerBound(band.times, from)
        val end = upperBound(band.times, to)
        val rowBase = r * safeCols

        // 1. Place every finite sample inside its column, taking the highest value in the slot.
        for (i in start until end) {
            val t = band.times[i]
            val avgV = band.avg[i]
            if (!t.isFinite() || !avgV.isFinite()) continue
            val peakV = band.max?.get(i)?.takeIf { it.isFinite() } ?: avgV
            val v = maxOf(avgV, peakV).toFloat()
            val c = (((t - from) / span) * safeCols).toInt().coerceIn(0, safeCols - 1)
            val prev = cells[rowBase + c]
            if (prev.isNaN() || v > prev) cells[rowBase + c] = v
        }

        // 2. A column between two neighbouring samples has none of its own: it belongs to both, unless there is a gap between them.
        for (i in start until (end - 1)) {
            val v0 = band.avg[i]
            val v1 = band.avg[i + 1]
            if (!v0.isFinite() || !v1.isFinite() || !neighbours(band.times, i, start, end)) continue
            val c0 = (((band.times[i] - from) / span) * safeCols).toInt().coerceIn(0, safeCols - 1)
            val c1 = (((band.times[i + 1] - from) / span) * safeCols).toInt().coerceIn(0, safeCols - 1)
            if (c1 - c0 < 2) continue
            val hi = maxOf(
                band.max?.get(i)?.takeIf { it.isFinite() } ?: v0,
                band.max?.get(i + 1)?.takeIf { it.isFinite() } ?: v1,
            ).toFloat()
            for (c in (c0 + 1) until c1) {
                if (cells[rowBase + c].isNaN()) cells[rowBase + c] = hi
            }
        }
    }
    return HeatGrid(rows.size, safeCols, cells)
}

/** True when samples [i] and the next one are about as far apart as the ones around them: one line can hold several resolutions. */
private fun neighbours(times: DoubleArray, i: Int, start: Int, end: Int): Boolean {
    val here = times[i + 1] - times[i]
    if (!(here > 0.0)) return false
    val before = if (i > start) times[i] - times[i - 1] else 0.0
    val after = if (i + 2 < end) times[i + 2] - times[i + 1] else 0.0
    val usual = maxOf(before, after)
    return usual <= 0.0 || here <= usual * 1.8
}

/**
 * Renders [grid] into a single [ImageBitmap] so scrolling and cursor motion never repaint individual cells.
 * Missing cells draw a faint diagonal hatch over the panel colour, visually distinct from 0%.
 */
internal fun renderHeatBitmap(
    grid: HeatGrid,
    top: Double,
    widthPx: Int,
    heightPx: Int,
    palette: TechPalette,
): ImageBitmap {
    val w = widthPx.coerceAtLeast(1)
    val h = heightPx.coerceAtLeast(1)
    val surface = Surface.makeRasterN32Premul(w, h)
    val canvas = surface.canvas
    val safeTop = if (top.isFinite() && top > 0.0) top else 1.0
    val panelPaint = Paint().apply { color = palette.panel.toArgb() }
    val hatchPaint = Paint().apply {
        color = palette.edge.copy(alpha = if (palette.highContrast) 0.55f else 0.38f).toArgb()
        strokeWidth = 1f
        isAntiAlias = false
    }
    val cellPaint = Paint().apply { isAntiAlias = false }
    canvas.drawRect(Rect.makeWH(w.toFloat(), h.toFloat()), panelPaint)

    if (grid.rows > 0 && grid.cols > 0) {
        val rowH = h.toFloat() / grid.rows
        val colW = w.toFloat() / grid.cols
        val vGap = if (rowH >= 6f) 1f else 0f
        for (r in 0 until grid.rows) {
            val y1 = r * rowH + vGap * 0.5f
            val y2 = ((r + 1) * rowH - vGap * 0.5f).coerceAtLeast(y1 + 1f)
            for (c in 0 until grid.cols) {
                val x1 = c * colW
                val x2 = ((c + 1) * colW + 0.25f).coerceAtMost(w.toFloat())
                val v = grid.at(r, c)
                if (v.isNaN()) {
                    canvas.save()
                    canvas.clipRect(Rect.makeLTRB(x1, y1, x2, y2))
                    val step = 5f
                    var sx = x1 - (y2 - y1)
                    while (sx < x2) {
                        canvas.drawLine(sx, y2, sx + (y2 - y1), y1, hatchPaint)
                        sx += step
                    }
                    canvas.restore()
                } else {
                    val frac = (v / safeTop).toFloat().coerceIn(0f, 1f)
                    cellPaint.color = SeriesPalette.heat(frac).toArgb()
                    canvas.drawRect(Rect.makeLTRB(x1, y1, x2, y2), cellPaint)
                }
            }
        }
    }
    val snapshot = surface.makeImageSnapshot()
    val result = snapshot.toComposeImageBitmap()
    snapshot.close()
    surface.close()
    panelPaint.close()
    hatchPaint.close()
    cellPaint.close()
    return result
}

private val HEAT_ROW_HEIGHT = 20.dp
private val HEAT_LABEL_WIDTH = 128.dp
private val HEAT_AXIS_HEIGHT = 16.dp

/**
 * Entity-by-time heat map backed by one cached [ImageBitmap], sharing [view] with sibling charts.
 *
 * Each cell shows the highest value in its time slot; missing slots are hatched so they never read as 0.
 * Clicking a row calls [onRow]; hovering moves the shared crosshair and names the busiest rows at that instant.
 */
@Composable
fun MetricHeatmap(
    title: String,
    rows: List<HeatRow>,
    unit: MetricUnit,
    view: MetricTimeView,
    top: Double,
    modifier: Modifier = Modifier,
    note: String? = null,
    hint: String = "Click a row to compare.",
    onRow: (String) -> Unit,
) {
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.5f)
    val palette = Appearance.palette
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val axisColor = MetricColors.axis
    val labelStyle = remember(axisColor, Tech.Mono) { TextStyle(fontSize = 9.sp, fontFamily = Tech.Mono, color = axisColor) }

    val from = view.from
    val to = view.to
    val rowHeightDp = HEAT_ROW_HEIGHT * fontScale
    val labelWidthDp = HEAT_LABEL_WIDTH * fontScale.coerceAtMost(1.25f)
    val gridHeightDp = rowHeightDp * rows.size.coerceAtLeast(1)
    val gridHeightPx = with(density) { gridHeightDp.toPx() }.toInt().coerceAtLeast(1)

    var plotWidthPx by remember { mutableIntStateOf(360) }
    val cols = remember(plotWidthPx) { (plotWidthPx / 5).coerceIn(24, 180) }
    val grid = remember(rows, from, to, cols) { computeHeatGrid(rows, from, to, cols) }
    val bitmap = remember(grid, top, plotWidthPx, gridHeightPx, palette) {
        renderHeatBitmap(grid, top, plotWidthPx, gridHeightPx, palette)
    }

    val timeLabels = remember(from, to, plotWidthPx, density, labelStyle) {
        placeTimeLabels(
            from = from,
            to = to,
            plotWidth = plotWidthPx.toFloat(),
            gutter = 0f,
            measurer = measurer,
            style = labelStyle,
            minGapPx = with(density) { 8.dp.toPx() },
            spacingPx = with(density) { 18.dp.toPx() },
        )
    }
    val sampleTimes = remember(rows, from, to) {
        val first = rows.firstOrNull { it.band.size > 0 }?.band ?: return@remember DoubleArray(0)
        val s = lowerBound(first.times, from)
        val e = upperBound(first.times, to)
        if (s >= e) DoubleArray(0) else first.times.copyOfRange(s, e)
    }

    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var dragFrom by remember { mutableStateOf<Float?>(null) }
    var dragTo by remember { mutableStateOf<Float?>(null) }
    // Live readings change the rows during a drag, so the gesture looks these up instead of starting again.
    val shownRows by rememberUpdatedState(rows)
    val shownHeight by rememberUpdatedState(gridHeightPx)
    val open by rememberUpdatedState(onRow)

    MetricPanel(modifier.fillMaxWidth(), padding = 10.dp) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = ApartOrWrapped,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!note.isNullOrBlank()) {
                    Text(note, fontSize = 11.sp, color = Tech.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HeatScaleLegend(unit, top, palette)
        }
        Spacer(Modifier.height(6.dp))

        if (rows.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment = Alignment.Center) {
                Text("No rows to show", fontSize = 11.sp, fontFamily = Tech.Mono, color = Tech.Muted)
            }
            return@MetricPanel
        }

        Row(Modifier.fillMaxWidth()) {
            // Left column: clickable row names with optional selection colour marker.
            Column(Modifier.width(labelWidthDp)) {
                rows.forEach { row ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(rowHeightDp)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .clickable(role = Role.Button) { onRow(row.id) }
                            .padding(end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            Modifier
                                .width(4.dp)
                                .height((rowHeightDp - 6.dp).coerceAtLeast(8.dp))
                                .background(row.marker ?: Color.Transparent),
                        )
                        Text(
                            row.name,
                            fontSize = 10.sp,
                            fontFamily = Tech.Mono,
                            color = if (row.marker != null) Tech.Ink else Tech.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Right column: cached ImageBitmap, cursor overlay and time axis.
            Column(Modifier.weight(1f)) {
                fun liveTimeAt(px: Float): Double =
                    view.from + (px / plotWidthPx.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f) * view.span

                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(gridHeightDp)
                        .onSizeChanged { plotWidthPx = it.width.coerceAtLeast(1) }
                        .semantics { contentDescription = "$title heat map, ${rows.size} rows." }
                        .onFocusChanged { st ->
                            if (st.isFocused && view.cursor == null && sampleTimes.isNotEmpty()) {
                                view.stepCursor(sampleTimes[sampleTimes.lastIndex])
                            }
                        }
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            handleChartKey(event.key, event.isShiftPressed, view, sampleTimes)
                        }
                        .focusable(interactionSource = interaction)
                        .onPointerEvent(PointerEventType.Move) { event ->
                            val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
                            view.hoverCursor(liveTimeAt(x))
                        }
                        .onPointerEvent(PointerEventType.Exit) { if (!focused) view.clearHover() }
                        .onPointerEvent(PointerEventType.Scroll) { event ->
                            val change = event.changes.firstOrNull() ?: return@onPointerEvent
                            if (!event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
                            val factor = if (change.scrollDelta.y < 0f) 0.8 else 1.25
                            view.zoomAround(liveTimeAt(change.position.x), factor)
                            change.consume()
                        }
                        .pointerInput(view) {
                            awaitPointerEventScope {
                                while (true) {
                                    val down = awaitPointerEvent()
                                    if (down.type != PointerEventType.Press) continue
                                    val primary = down.buttons.isPrimaryPressed
                                    val middle = down.buttons.isTertiaryPressed
                                    if (!primary && !middle) continue
                                    val pos = down.changes.firstOrNull()?.position ?: continue
                                    val isPan = middle || down.keyboardModifiers.isShiftPressed
                                    val startX = pos.x
                                    val startY = pos.y
                                    var lastX = startX
                                    var dragged = false

                                    while (true) {
                                        val next = awaitPointerEvent()
                                        val change = next.changes.firstOrNull() ?: break
                                        if (!(next.buttons.isPrimaryPressed || next.buttons.isTertiaryPressed) || next.type == PointerEventType.Release) break
                                        if (next.type == PointerEventType.Move) {
                                            val x = change.position.x
                                            if (!dragged && abs(x - startX) >= 6f) dragged = true
                                            if (dragged) {
                                                if (isPan) {
                                                    val dx = x - lastX
                                                    if (dx != 0f) view.panBy(-(dx / plotWidthPx.toFloat().coerceAtLeast(1f)) * view.span)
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
                                        val a = dragFrom; val b = dragTo
                                        dragFrom = null; dragTo = null
                                        if (a != null && b != null && abs(b - a) >= 6f) {
                                            view.zoomTo(liveTimeAt(a), liveTimeAt(b))
                                        }
                                    } else if (!dragged && primary && !isPan) {
                                        val shown = shownRows
                                        val rowIdx = (startY / (shownHeight.toFloat() / shown.size)).toInt().coerceIn(0, shown.lastIndex)
                                        open(shown[rowIdx].id)
                                    } else {
                                        dragFrom = null; dragTo = null
                                    }
                                }
                            }
                        },
                ) {
                    Image(bitmap, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    HeatmapCursorOverlay(view, dragFrom, dragTo, focused)
                }

                // Time axis aligned to the bitmap width.
                val gridColor = MetricColors.grid
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(HEAT_AXIS_HEIGHT * fontScale)
                        .drawBehind {
                            val span = (to - from).coerceAtLeast(1.0)
                            val tickLen = 3.dp.toPx()
                            timeLabels.forEach { t ->
                                val cx = (((t.time - from) / span) * size.width).toFloat()
                                drawLine(gridColor, Offset(cx, 0f), Offset(cx, tickLen), 1f)
                                drawText(t.layout, topLeft = Offset(t.left, tickLen))
                            }
                        },
                ) {
                    val tickPx = with(density) { 3.dp.toPx() }.toInt()
                    timeLabels.forEach { t ->
                        Box(
                            Modifier
                                .offset { IntOffset(t.left.toInt(), tickPx) }
                                .size(with(density) { t.layout.size.width.toDp() }, with(density) { t.layout.size.height.toDp() })
                                .semantics { text = AnnotatedString(t.label) },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        HeatmapReadoutLine(rows, unit, view, hint)
    }
}

@Composable
private fun HeatmapCursorOverlay(view: MetricTimeView, dragFrom: Float?, dragTo: Float?, focused: Boolean) {
    val ink = Tech.Ink
    val amber = Tech.Amber
    Box(Modifier.fillMaxSize().drawBehind {
        if (dragFrom != null && dragTo != null) {
            val a = minOf(dragFrom, dragTo).coerceIn(0f, size.width)
            val b = maxOf(dragFrom, dragTo).coerceIn(0f, size.width)
            if (b > a) drawRect(amber.copy(alpha = 0.20f), Offset(a, 0f), Size(b - a, size.height))
        }
        val cursor = view.cursor
        if (cursor != null && cursor in view.from..view.to) {
            val cx = (((cursor - view.from) / view.span) * size.width).toFloat().coerceIn(0f, size.width)
            val color = if (view.cursorPinned) amber else ink
            drawLine(color, Offset(cx, 0f), Offset(cx, size.height), if (view.cursorPinned) 2.dp.toPx() else 1.2.dp.toPx())
        }
        if (focused) {
            drawRect(amber, Offset.Zero, size, style = Stroke(1.5.dp.toPx()))
        }
    })
}

@Composable
private fun HeatmapReadoutLine(rows: List<HeatRow>, unit: MetricUnit, view: MetricTimeView, hint: String) {
    val cursor = view.cursor
    val summary = if (cursor == null) {
        hint
    } else {
        val topRows = rows
            .mapNotNull { r -> valueAtCursor(r.band, cursor, view.from, view.to)?.let { r.name to it } }
            .sortedByDescending { it.second }
            .take(3)
        val clock = formatCursorTime(cursor, view.span)
        if (topRows.isEmpty()) "$clock   no samples"
        else "$clock   busiest: " + topRows.joinToString(", ") { (name, v) -> "$name ${formatMetric(v, unit)}" }
    }
    Text(summary, fontSize = 11.sp, fontFamily = Tech.Mono, color = Tech.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun HeatScaleLegend(unit: MetricUnit, top: Double, palette: TechPalette) {
    val ramp = remember(palette) { SeriesPalette.heatRampFor(palette) }
    val hatchColor = palette.edge.copy(alpha = if (palette.highContrast) 0.55f else 0.45f)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(formatMetric(0.0, unit), fontSize = 10.sp, fontFamily = Tech.Mono, color = Tech.Muted, maxLines = 1)
        Box(Modifier.size(96.dp, 8.dp).background(Brush.horizontalGradient(ramp)))
        Text(formatMetric(top, unit), fontSize = 10.sp, fontFamily = Tech.Mono, color = Tech.Muted, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        Canvas(Modifier.size(10.dp, 8.dp).background(palette.panel)) {
            drawLine(hatchColor, Offset(0f, size.height), Offset(size.width, 0f), 1f)
            drawLine(hatchColor, Offset(0f, size.height * 0.5f), Offset(size.width * 0.5f, 0f), 1f)
            drawLine(hatchColor, Offset(size.width * 0.5f, size.height), Offset(size.width, size.height * 0.5f), 1f)
            drawRect(hatchColor, style = Stroke(0.75f))
        }
        Text("Gap", fontSize = 9.sp, fontFamily = Tech.Mono, color = Tech.Muted, maxLines = 1)
    }
}
