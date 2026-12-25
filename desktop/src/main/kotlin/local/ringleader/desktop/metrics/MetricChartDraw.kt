package local.ringleader.desktop.metrics

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.metrics.MetricBand
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.MetricColors
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.Tech
import local.ringleader.desktop.color
import local.ringleader.desktop.historyTickStride
import local.ringleader.desktop.timeTicks
import kotlin.math.abs
import kotlin.math.ceil

/** Measured plot geometry shared between the cached drawing layer, pointer input and cursor overlay. */
internal data class PlotGeometry(
    val left: Float,
    val width: Float,
    val height: Float,
    val inset: Float,
    val bottom: Double,
    val top: Double,
    val from: Double,
    val to: Double,
) {
    val span: Double get() = (to - from).coerceAtLeast(1.0)
    val valueSpan: Double get() = (top - bottom).coerceAtLeast(1e-9)

    fun x(time: Double): Float = left + (((time - from) / span) * width).toFloat()

    fun y(value: Double): Float {
        val frac = ((value - bottom) / valueSpan).coerceIn(0.0, 1.0)
        return (inset + (height - 2f * inset) * (1.0 - frac)).toFloat()
    }

    fun timeAt(px: Float): Double = from + (((px - left) / width.coerceAtLeast(1f)).coerceIn(0f, 1f)) * span
}

/** Placed time-axis label with measured layout for both drawing and screen-reader semantics. */
internal data class MetricTimeLabel(
    val time: Double,
    val label: String,
    val layout: TextLayoutResult,
    val left: Float,
)

/** Computes the left Y-axis gutter width from the actual tick labels so wide units never clip. */
internal fun measureYAxisGutter(
    axis: MetricAxis,
    measurer: TextMeasurer,
    style: TextStyle,
    padPx: Float,
    minGutterPx: Float,
): Float {
    var widest = 0
    for (tick in axis.ticks) {
        val w = measurer.measure(axis.label(tick), style).size.width
        if (w > widest) widest = w
    }
    return maxOf(minGutterPx, widest + padPx)
}

/** Places round local time ticks across `[from, to]`, dropping labels that would touch the previous one. */
internal fun placeTimeLabels(
    from: Double,
    to: Double,
    plotWidth: Float,
    gutter: Float,
    measurer: TextMeasurer,
    style: TextStyle,
    minGapPx: Float,
    spacingPx: Float,
): List<MetricTimeLabel> {
    if (!from.isFinite() || !to.isFinite() || to <= from || plotWidth <= 1f) return emptyList()
    val probe = measurer.measure("00 Nov", style).size.width
    val maxTicks = (plotWidth / (probe + spacingPx)).toInt().coerceIn(2, 8)
    val span = (to - from).coerceAtLeast(1.0)
    val out = ArrayList<MetricTimeLabel>()
    var lastRight = Float.NEGATIVE_INFINITY
    for (t in timeTicks(from, to, maxTicks)) {
        val layout = measurer.measure(t.label, style)
        val cx = gutter + (((t.time - from) / span) * plotWidth).toFloat()
        val lx = (cx - layout.size.width / 2f).coerceIn(gutter, (gutter + plotWidth - layout.size.width).coerceAtLeast(gutter))
        if (lx > lastRight + minGapPx) {
            out += MetricTimeLabel(t.time, t.label, layout, lx)
            lastRight = lx + layout.size.width
        }
    }
    return out
}

/** The data as it is drawn, so words can keep clear of it. When [filled], everything under a line counts too. */
internal class DrawnData(private val lines: List<List<Offset>>, private val filled: Boolean = false) {
    fun touches(place: Rect): Boolean = lines.any { line ->
        if (line.size == 1) crosses(line[0], line[0], place) else (1 until line.size).any { crosses(line[it - 1], line[it], place) }
    }

    private fun crosses(a: Offset, b: Offset, place: Rect): Boolean {
        if (b.x < place.left || a.x > place.right) return false
        val slope = if (b.x > a.x) (b.y - a.y) / (b.x - a.x) else 0f
        val y1 = if (a.x < place.left) a.y + (place.left - a.x) * slope else a.y
        val y2 = if (b.x > place.right) b.y - (b.x - place.right) * slope else b.y
        return minOf(y1, y2) <= place.bottom && (filled || maxOf(y1, y2) >= place.top)
    }
}

/**
 * Where a task's label goes: at the top of its band, else the first place further down that no data, no limit line and no
 * other label touches. When there is none it stays at the top.
 */
internal fun placeTaskLabel(at: Offset, size: Size, bottom: Float, limits: List<Float>, taken: List<Rect>, data: DrawnData): Rect {
    val first = Rect(at, size)
    return generateSequence(first) { it.translate(0f, size.height / 2) }.takeWhile { it == first || it.bottom <= bottom }
        .firstOrNull { place -> limits.none { it >= place.top && it <= place.bottom } && taken.none { it.overlaps(place) } && !data.touches(place) }
        ?: first
}

/**
 * Where each limit's label goes, in the order of [lines] (height of the line, size of its label): above its line, else below,
 * else on it, and further left when that is taken or covers [data]. A label is never crossed by another limit's line while a
 * clear place is left, because it would then name the wrong line. [area] is the plot; [taken] holds labels already placed.
 */
internal fun placeLimitLabels(lines: List<Pair<Float, Size>>, area: Rect, gap: Float, taken: List<Rect>, data: DrawnData): List<Rect> {
    val placed = ArrayList(taken)
    return lines.mapIndexed { index, (y, size) ->
        val right = (area.right - size.width - gap).coerceAtLeast(area.left)
        val lefts = generateSequence(right) { it - size.width - 2 * gap }.takeWhile { it == right || it >= area.left }.toList()
        val heights = listOf(y - size.height - gap, y + gap, (y - size.height / 2).coerceIn(area.top, maxOf(area.top, area.bottom - size.height)))
            .filter { it >= area.top && it + size.height <= area.bottom + .5f }
        val places = lefts.flatMap { x -> heights.map { Rect(Offset(x, it), size) } }.ifEmpty { listOf(Rect(Offset(right, area.top), size)) }
        val free = places.filter { place -> placed.none { it.overlaps(place) } }
        val clear = free.filter { place ->
            lines.withIndex().none { (other, line) -> other != index && line.first != y && line.first > place.top && line.first < place.bottom }
        }
        (clear.firstOrNull { !data.touches(it) } ?: clear.firstOrNull() ?: free.firstOrNull() ?: places.first()).also { placed += it }
    }
}

/**
 * Cached plot body: Y grid/labels, task spans, gaps, envelopes, straight series strokes/fills, limits and time axis.
 *
 * Never reads `view.cursor` or drag state so pointer motion does not rebuild paths or text layouts.
 */
@Composable
internal fun MetricPlotStaticLayer(
    series: List<ChartSeries>,
    shape: ChartShape,
    axis: MetricAxis,
    from: Double,
    to: Double,
    spans: List<ChartSpan>,
    limits: List<ChartLimit>,
    hoveredSeriesId: String?,
    plotHeight: Dp,
    gutterPx: Float,
    timeLabels: List<MetricTimeLabel>,
    measurer: TextMeasurer,
) {
    val density = LocalDensity.current
    val palette = Appearance.palette
    val highContrast = palette.highContrast
    val axisColor = MetricColors.axis
    val gridColor = MetricColors.grid
    val faintColor = MetricColors.gridFaint
    val ink = Tech.Ink
    val muted = Tech.Muted
    val panel = Tech.Panel
    val axisTopPx = with(density) { plotHeight.toPx() + 3.dp.toPx() }

    Box(Modifier.fillMaxSize().drawWithCache {
        val left = gutterPx
        val plotH = plotHeight.toPx().coerceAtLeast(1f)
        val plotW = (size.width - left).coerceAtLeast(1f)
        val inset = 2.dp.toPx()
        val geom = PlotGeometry(left, plotW, plotH, inset, axis.bottom, axis.top, from, to)
        val columns = ceil(plotW.toDouble()).toInt().coerceIn(32, 2048)

        val labelStyle = TextStyle(fontSize = 9.sp, fontFamily = Tech.Mono, color = axisColor)
        val labelH = measurer.measure("0", labelStyle).size.height
        val ySpacing = if (axis.ticks.size > 1) plotH / (axis.ticks.size - 1) else plotH
        val stride = historyTickStride(ySpacing, labelH + 4.dp.toPx())
        val yLabels = axis.ticks.filterIndexed { i, _ ->
            i % stride == 0 || (axis.mirrored && axis.ticks[i] == 0.0)
        }.map { v -> v to measurer.measure(axis.label(v), labelStyle) }

        val gapSpans = series.firstOrNull()?.let { findGapSpans(it.band, from, to) }.orEmpty()
        val limitDash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
        val seriesDash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
        val dotDash = PathEffect.dashPathEffect(floatArrayOf(1.dp.toPx(), 3.dp.toPx()))
        val tickLen = 3.dp.toPx()
        val spanBarH = 2.dp.toPx()
        val dotRadius = 2.5.dp.toPx()
        val zeroY = geom.y(0.0)

        val limitLayouts = limits.filter { it.value.isFinite() && it.value in axis.bottom..axis.top }.map { lim ->
            val color = if (lim.tone == MetricTone.Neutral) muted else lim.tone.color
            val layout = if (lim.label.isNotEmpty()) {
                measurer.measure(lim.label, TextStyle(fontSize = 9.sp, fontFamily = Tech.Mono, color = color))
            } else null
            Triple(lim, color, layout)
        }

        val spanDraws = spans.mapNotNull { sp ->
            val spEnd = sp.to ?: to
            if (!sp.from.isFinite() || !spEnd.isFinite() || spEnd <= from || sp.from >= to) return@mapNotNull null
            val x1 = geom.x(maxOf(from, sp.from))
            val x2 = geom.x(minOf(to, spEnd))
            if (x2 <= x1) return@mapNotNull null
            val barColor = if (sp.tone == MetricTone.Neutral) muted else sp.tone.color
            val fillColor = if (sp.tone == MetricTone.Neutral) ink.copy(alpha = 0.05f) else sp.tone.color.copy(alpha = 0.09f)
            val labelLayout = if (sp.label.isNotEmpty()) {
                measurer.measure(sp.label, TextStyle(fontSize = 9.sp, fontFamily = Tech.Mono, color = ink))
            } else null
            SpanDraw(x1, x2, barColor, fillColor, labelLayout, running = sp.to == null)
        }

        val linePaths = if (shape == ChartShape.Lines) {
            buildLineDraws(series, geom, columns, zeroY, highContrast, hoveredSeriesId)
        } else {
            emptyList()
        }

        val stackedPaths = if (shape == ChartShape.Stacked) {
            buildStackedDraws(series, geom, columns, highContrast, hoveredSeriesId)
        } else {
            emptyList()
        }

        val data = if (shape == ChartShape.Stacked) DrawnData(stackedPaths.flatMap { it.edges }, filled = true) else DrawnData(linePaths.flatMap { it.edges })
        fun sizeOf(layout: TextLayoutResult) = Size(layout.size.width.toFloat(), layout.size.height.toFloat())
        val words = ArrayList<Pair<TextLayoutResult, Rect>>()
        val limitHeights = limitLayouts.map { (lim, _, _) -> geom.y(lim.value) }
        spanDraws.forEach { sp ->
            val lbl = sp.label ?: return@forEach
            val lx = (sp.x1 + 4.dp.toPx()).coerceAtMost((size.width - lbl.size.width - 4.dp.toPx()).coerceAtLeast(left))
            words += lbl to placeTaskLabel(Offset(lx, inset + spanBarH + 3.dp.toPx()), sizeOf(lbl), plotH, limitHeights, words.map { it.second }, data)
        }
        val limitLabels = limitLayouts.mapNotNull { (lim, _, layout) -> layout?.let { geom.y(lim.value) to it } }
        val limitPlaces = placeLimitLabels(
            limitLabels.map { (y, lbl) -> y to sizeOf(lbl) }, Rect(left, inset, size.width, plotH), 3.dp.toPx(), words.map { it.second }, data,
        )
        limitLabels.forEachIndexed { i, (_, lbl) -> words += lbl to limitPlaces[i] }
        // Where a label has to lie on the data, the data still shows through.
        val plates = words.map { (_, place) -> panel.copy(alpha = if (data.touches(place)) 0.4f else 0.86f) }

        val lineStroke = Stroke(1.8.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Round)
        val boldStroke = Stroke(2.4.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Round)
        val dashedStroke = Stroke(1.6.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Round, pathEffect = seriesDash)
        val mutedStroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Round)
        val stackEdgeStroke = Stroke(1.5.dp.toPx(), join = StrokeJoin.Round)

        onDrawBehind {
            // 1. Horizontal grid and Y labels.
            yLabels.forEach { (v, layout) ->
                val gy = geom.y(v)
                if (gy < -1f || gy > plotH + 1f) return@forEach
                val lineColor = if (v == 0.0) gridColor else faintColor
                drawLine(lineColor, Offset(left, gy), Offset(size.width, gy), 1f)
                val ly = (gy - layout.size.height / 2f).coerceIn(0f, (plotH - layout.size.height).coerceAtLeast(0f))
                drawText(layout, topLeft = Offset((left - 6.dp.toPx() - layout.size.width).coerceAtLeast(0f), ly))
            }

            // 2. Task spans behind data.
            clipRect(left, 0f, size.width, plotH) {
                spanDraws.forEach { sp ->
                    drawRect(sp.fillColor, Offset(sp.x1, inset), Size(sp.x2 - sp.x1, (plotH - inset).coerceAtLeast(0f)))
                    drawLine(sp.barColor, Offset(sp.x1, inset + spanBarH / 2f), Offset(sp.x2, inset + spanBarH / 2f), spanBarH)
                    if (sp.running) {
                        drawLine(sp.barColor.copy(alpha = 0.7f), Offset(sp.x2 - 1f, inset), Offset(sp.x2 - 1f, plotH), 1f, pathEffect = dotDash)
                    }
                }
            }

            // 3. Gap shading.
            clipRect(left, 0f, size.width, plotH) {
                gapSpans.forEach { g ->
                    val x1 = geom.x(maxOf(from, g.from))
                    val x2 = geom.x(minOf(to, g.to))
                    if (x2 > x1) {
                        drawRect(muted.copy(alpha = 0.07f), Offset(x1, inset), Size(x2 - x1, (plotH - inset).coerceAtLeast(0f)))
                        drawLine(muted.copy(alpha = 0.55f), Offset(x1, zeroY), Offset(x2, zeroY), 1f, pathEffect = dotDash)
                    }
                }
            }

            // 4. Data series (straight segments or stacked bands).
            clipRect(left, 0f, size.width, plotH) {
                if (shape == ChartShape.Stacked) {
                    stackedPaths.forEach { st ->
                        drawPath(st.area, st.color.copy(alpha = st.fillAlpha))
                        drawPath(st.topEdge, panel, style = stackEdgeStroke)
                    }
                } else {
                    linePaths.forEach { lp ->
                        lp.envelope?.let { env -> drawPath(env, lp.color.copy(alpha = lp.envAlpha)) }
                        lp.area?.let { area -> drawPath(area, lp.color.copy(alpha = lp.fillAlpha)) }
                        val stroke = when {
                            lp.emphasized -> boldStroke
                            lp.style == SeriesStyle.Dashed -> dashedStroke
                            lp.style == SeriesStyle.Muted -> mutedStroke
                            else -> lineStroke
                        }
                        drawPath(lp.line, lp.color.copy(alpha = lp.strokeAlpha), style = stroke)
                        lp.dots.forEach { pt -> drawCircle(lp.color.copy(alpha = lp.strokeAlpha), dotRadius, pt) }
                    }
                }
            }

            // 5. Threshold / limit lines above data, then every label, so no line runs through the words.
            limitLayouts.forEach { (lim, color, _) ->
                val ly = geom.y(lim.value)
                drawLine(color.copy(alpha = 0.85f), Offset(left, ly), Offset(size.width, ly), 1.2.dp.toPx(), pathEffect = limitDash)
            }
            clipRect(left, 0f, size.width, plotH) {
                val margin = 2.dp.toPx()
                words.forEachIndexed { i, (layout, place) ->
                    drawRect(plates[i], Offset(place.left - margin, place.top), Size(place.width + 2 * margin, place.height))
                    drawText(layout, topLeft = place.topLeft)
                }
            }

            // 6. Time-axis ticks and labels.
            timeLabels.forEach { t ->
                val cx = geom.x(t.time)
                drawLine(gridColor, Offset(cx, plotH), Offset(cx, plotH + tickLen), 1f)
                drawText(t.layout, topLeft = Offset(t.left, axisTopPx))
            }
        }
    }) {
        // Screen-reader nodes for time-axis ticks, matching HistoryChart.
        timeLabels.forEach { t ->
            Box(
                Modifier
                    .offset { IntOffset(t.left.toInt(), axisTopPx.toInt()) }
                    .size(with(density) { t.layout.size.width.toDp() }, with(density) { t.layout.size.height.toDp() })
                    .semantics { text = AnnotatedString(t.label) },
            )
        }
    }
}

/**
 * Interactive overlay layer: alone reads [view.cursor], [view.cursorPinned], drag selection and focus state.
 */
@Composable
internal fun MetricPlotOverlayLayer(
    view: MetricTimeView,
    series: List<ChartSeries>,
    shape: ChartShape,
    axis: MetricAxis,
    plotHeight: Dp,
    gutterPx: Float,
    dragFrom: Float?,
    dragTo: Float?,
    focused: Boolean,
) {
    val ink = Tech.Ink
    val amber = Tech.Amber
    val panel = Tech.Panel

    Box(Modifier.fillMaxSize().drawBehind {
        val left = gutterPx
        val plotH = plotHeight.toPx().coerceAtLeast(1f)
        val plotW = (size.width - left).coerceAtLeast(1f)
        val inset = 2.dp.toPx()
        val geom = PlotGeometry(left, plotW, plotH, inset, axis.bottom, axis.top, view.from, view.to)

        // Drag zoom selection box.
        if (dragFrom != null && dragTo != null) {
            val a = minOf(dragFrom, dragTo).coerceIn(left, size.width)
            val b = maxOf(dragFrom, dragTo).coerceIn(left, size.width)
            if (b > a) {
                drawRect(amber.copy(alpha = 0.16f), Offset(a, inset), Size(b - a, (plotH - inset).coerceAtLeast(0f)))
                drawLine(amber.copy(alpha = 0.8f), Offset(a, inset), Offset(a, plotH), 1f)
                drawLine(amber.copy(alpha = 0.8f), Offset(b, inset), Offset(b, plotH), 1f)
            }
        }

        // Shared cursor crosshair and markers.
        val cursorTime = view.cursor
        if (cursorTime != null && cursorTime in view.from..view.to) {
            val cx = geom.x(cursorTime).coerceIn(left, size.width)
            val pinned = view.cursorPinned
            val lineColor = if (pinned) amber else ink.copy(alpha = 0.72f)
            drawLine(lineColor, Offset(cx, inset), Offset(cx, plotH), if (pinned) 1.5.dp.toPx() else 1.dp.toPx())

            val markerR = 4.dp.toPx()
            val markerRing = Stroke(1.8.dp.toPx())
            if (shape == ChartShape.Stacked) {
                var runningBase = 0.0
                for (s in series) {
                    val v = valueAtCursor(s.band, cursorTime, view.from, view.to)
                    if (v != null && v >= 0.0) {
                        runningBase += v
                        val py = geom.y(runningBase)
                        drawCircle(s.color, markerR, Offset(cx, py))
                        drawCircle(panel, markerR, Offset(cx, py), style = markerRing)
                    }
                }
            } else {
                for (s in series) {
                    val v = valueAtCursor(s.band, cursorTime, view.from, view.to) ?: continue
                    val signed = if (s.below) -abs(v) else v
                    val py = geom.y(signed)
                    drawCircle(s.color, markerR, Offset(cx, py))
                    drawCircle(panel, markerR, Offset(cx, py), style = markerRing)
                }
            }
        }

        if (focused) {
            drawRect(amber, Offset(left, inset), Size((size.width - left).coerceAtLeast(0f), (plotH - inset).coerceAtLeast(0f)), style = Stroke(1.5.dp.toPx()))
        }
    })
}

/**
 * The finite value of the sample of [band] nearest to [cursorTime] in the visible window. Null when that sample is further away
 * than one and a half steps: an old value is never shown as the one under the cursor.
 */
internal fun valueAtCursor(band: MetricBand, cursorTime: Double, from: Double, to: Double): Double? {
    if (band.size == 0) return null
    val start = lowerBound(band.times, from)
    val end = upperBound(band.times, to)
    val idx = findNearestIndex(band.times, cursorTime, start, end)
    if (idx < 0) return null
    if (abs(band.times[idx] - cursorTime) > maxOf(1.5 * stepAround(band.times, idx), (to - from) / 200.0)) return null
    val v = band.avg[idx]
    return if (v.isFinite()) v else null
}

/** True when the last value is so old that it does not say how things are at [now]: more than three steps and three minutes. */
internal fun outOfDate(band: MetricBand, now: Double): Boolean {
    // A line that ends in a gap ended where the gap begins.
    val last = band.avg.indexOfLast { it.isFinite() }
    return last < 0 || now - band.times[last] > maxOf(180.0, 3 * stepAround(band.times, last))
}

private class SpanDraw(
    val x1: Float,
    val x2: Float,
    val barColor: Color,
    val fillColor: Color,
    val label: TextLayoutResult?,
    val running: Boolean,
)

private class LineDraw(
    val color: Color,
    val style: SeriesStyle,
    val line: Path,
    val area: Path?,
    val envelope: Path?,
    val dots: List<Offset>,
    val strokeAlpha: Float,
    val fillAlpha: Float,
    val envAlpha: Float,
    val emphasized: Boolean,
    val edges: List<List<Offset>>,
)

private class StackedDraw(
    val color: Color,
    val area: Path,
    val topEdge: Path,
    val fillAlpha: Float,
    val edges: List<List<Offset>>,
)

private fun buildLineDraws(
    series: List<ChartSeries>,
    geom: PlotGeometry,
    columns: Int,
    zeroY: Float,
    highContrast: Boolean,
    hoveredSeriesId: String?,
): List<LineDraw> {
    val fillSingle = series.count { it.style == SeriesStyle.Line } == 1
    val out = ArrayList<LineDraw>(series.size)
    for (s in series) {
        val dec = decimateBand(s.band, geom.from, geom.to, columns)
        val line = Path()
        val wantFill = fillSingle && s.style == SeriesStyle.Line
        val area = if (wantFill) Path() else null
        val hasEnv = dec.envMin != null && dec.envMax != null
        val env = if (hasEnv) Path() else null
        val dots = ArrayList<Offset>()
        val edges = ArrayList<List<Offset>>()

        var runStart = -1
        fun flushRun(runEnd: Int) {
            val len = runEnd - runStart
            if (len <= 0) return
            listOfNotNull(dec.avg, dec.envMin, dec.envMax).forEach { values ->
                edges += (runStart until runEnd).map { Offset(geom.x(dec.times[it]), geom.y(signedValue(values[it], s.below))) }
            }
            if (len == 1) {
                val v = signedValue(dec.avg[runStart], s.below)
                dots.add(Offset(geom.x(dec.times[runStart]), geom.y(v)))
                return
            }
            val x0 = geom.x(dec.times[runStart])
            val y0 = geom.y(signedValue(dec.avg[runStart], s.below))
            line.moveTo(x0, y0)
            for (k in (runStart + 1) until runEnd) {
                line.lineTo(geom.x(dec.times[k]), geom.y(signedValue(dec.avg[k], s.below)))
            }
            if (area != null) {
                area.moveTo(x0, zeroY)
                area.lineTo(x0, y0)
                for (k in (runStart + 1) until runEnd) {
                    area.lineTo(geom.x(dec.times[k]), geom.y(signedValue(dec.avg[k], s.below)))
                }
                area.lineTo(geom.x(dec.times[runEnd - 1]), zeroY)
                area.close()
            }
            if (env != null && dec.envMin != null && dec.envMax != null) {
                val hi0 = signedValue(dec.envMax[runStart], s.below)
                env.moveTo(x0, geom.y(hi0))
                for (k in (runStart + 1) until runEnd) {
                    env.lineTo(geom.x(dec.times[k]), geom.y(signedValue(dec.envMax[k], s.below)))
                }
                for (k in (runEnd - 1) downTo runStart) {
                    env.lineTo(geom.x(dec.times[k]), geom.y(signedValue(dec.envMin[k], s.below)))
                }
                env.close()
            }
        }

        for (i in 0 until dec.size) {
            if (dec.avg[i].isFinite()) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                flushRun(i)
                runStart = -1
            }
        }
        if (runStart >= 0) flushRun(dec.size)

        val dimmed = hoveredSeriesId != null && hoveredSeriesId != s.id
        val emphasized = hoveredSeriesId != null && hoveredSeriesId == s.id
        val baseStrokeAlpha = when {
            dimmed -> if (highContrast) 0.35f else 0.22f
            s.style == SeriesStyle.Muted && !highContrast -> 0.78f
            else -> 1f
        }
        val fillAlpha = if (dimmed) 0.04f else 0.13f
        val envAlpha = if (dimmed) 0.04f else 0.16f
        out.add(LineDraw(s.color, s.style, line, area, env, dots, baseStrokeAlpha, fillAlpha, envAlpha, emphasized, edges))
    }
    return out
}

private fun buildStackedDraws(
    series: List<ChartSeries>,
    geom: PlotGeometry,
    columns: Int,
    highContrast: Boolean,
    hoveredSeriesId: String?,
): List<StackedDraw> {
    val layers = buildStackedLayers(series.map { it.band }, geom.from, geom.to, columns)
    val out = ArrayList<StackedDraw>(series.size)
    for (sIdx in series.indices) {
        val s = series[sIdx]
        val lo = layers.layerBottom[sIdx]
        val hi = layers.layerTop[sIdx]
        val area = Path()
        val topEdge = Path()
        val edges = ArrayList<List<Offset>>()

        var runStart = -1
        fun flushRun(runEnd: Int) {
            val len = runEnd - runStart
            if (len < 2) return
            edges += (runStart until runEnd).map { Offset(geom.x(layers.times[it]), geom.y(hi[it])) }
            val x0 = geom.x(layers.times[runStart])
            topEdge.moveTo(x0, geom.y(hi[runStart]))
            area.moveTo(x0, geom.y(hi[runStart]))
            for (k in (runStart + 1) until runEnd) {
                val px = geom.x(layers.times[k])
                val py = geom.y(hi[k])
                topEdge.lineTo(px, py)
                area.lineTo(px, py)
            }
            for (k in (runEnd - 1) downTo runStart) {
                area.lineTo(geom.x(layers.times[k]), geom.y(lo[k]))
            }
            area.close()
        }

        for (i in 0 until layers.size) {
            if (hi[i].isFinite() && lo[i].isFinite()) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                flushRun(i)
                runStart = -1
            }
        }
        if (runStart >= 0) flushRun(layers.size)

        val dimmed = hoveredSeriesId != null && hoveredSeriesId != s.id
        val fillAlpha = when {
            dimmed -> if (highContrast) 0.30f else 0.22f
            highContrast -> 0.90f
            else -> 0.78f
        }
        out.add(StackedDraw(s.color, area, topEdge, fillAlpha, edges))
    }
    return out
}

private fun signedValue(value: Double, below: Boolean): Double = if (below) -abs(value) else value
