package local.ringleader.desktop.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.HoverReadoutPopup
import local.ringleader.desktop.Tech
import kotlin.math.abs

/** One row inside the floating multi-series tooltip. */
internal data class TooltipEntry(
    val id: String,
    val name: String,
    val color: Color,
    val value: Double?,
    val formatted: String,
    val closest: Boolean,
)

/**
 * Builds the floating tooltip entries for [series] at [cursorTime], sorted descending by absolute value
 * with the series visually closest to [pointerY] marked bold.
 */
internal fun buildTooltipEntries(
    series: List<ChartSeries>,
    shape: ChartShape,
    unit: MetricUnit,
    cursorTime: Double,
    from: Double,
    to: Double,
    geom: PlotGeometry?,
    pointerY: Float?,
): Pair<List<TooltipEntry>, Double?> {
    val raw = ArrayList<Triple<ChartSeries, Double?, Float?>>(series.size)
    var runningBase = 0.0
    var stackedSum = 0.0
    var anyStacked = false

    for (s in series) {
        val v = valueAtCursor(s.band, cursorTime, from, to)
        val drawnY = if (v != null && geom != null) {
            if (shape == ChartShape.Stacked) {
                val mag = maxOf(0.0, v)
                val mid = runningBase + mag * 0.5
                runningBase += mag
                stackedSum += mag
                anyStacked = true
                geom.y(mid)
            } else {
                geom.y(if (s.below) -abs(v) else v)
            }
        } else {
            if (shape == ChartShape.Stacked && v != null && v >= 0.0) {
                stackedSum += v
                anyStacked = true
            }
            null
        }
        raw.add(Triple(s, v, drawnY))
    }

    var closestId: String? = null
    if (pointerY != null && pointerY.isFinite()) {
        var bestDist = Float.POSITIVE_INFINITY
        for ((s, _, py) in raw) {
            if (py == null) continue
            val d = abs(py - pointerY)
            if (d < bestDist) {
                bestDist = d
                closestId = s.id
            }
        }
    }

    val sorted = raw
        .sortedWith(compareByDescending<Triple<ChartSeries, Double?, Float?>> { it.second != null }
            .thenByDescending { it.second?.let { v -> abs(v) } ?: Double.NEGATIVE_INFINITY })
        .map { (s, v, _) ->
            TooltipEntry(
                id = s.id,
                name = s.name,
                color = s.color,
                value = v,
                formatted = formatMetric(v, unit),
                closest = s.id == closestId,
            )
        }
    val total = if (shape == ChartShape.Stacked && anyStacked) stackedSum else null
    return sorted to total
}

/**
 * Floating readout for charts with 3 or more visible series: sorted descending by value, closest line in bold,
 * flips left/right near the plot edge and never leaves the window (reusing [HoverReadoutPopup]).
 */
@Composable
internal fun MetricTooltipPopup(
    view: MetricTimeView,
    series: List<ChartSeries>,
    shape: ChartShape,
    unit: MetricUnit,
    geom: PlotGeometry?,
    pointerX: Float?,
    pointerY: Float?,
    active: Boolean,
) {
    if (!active || series.size < 3) return
    val cursorTime = view.cursor ?: return
    val px = pointerX ?: geom?.x(cursorTime) ?: return
    val (entries, total) = buildTooltipEntries(series, shape, unit, cursorTime, view.from, view.to, geom, pointerY)
    if (entries.isEmpty()) return

    val timeText = formatCursorTime(cursorTime, view.span)
    HoverReadoutPopup(pointerX = px, above = false, gap = 12, besideTop = 8) {
        Column(
            Modifier.widthIn(min = 160.dp, max = 280.dp).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(timeText, fontSize = 10.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.SemiBold, color = Tech.Ink, maxLines = 1)
                if (view.cursorPinned) {
                    Text("PINNED", fontSize = 9.sp, fontFamily = Tech.Mono, color = Tech.Amber, maxLines = 1)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.5f)))
            entries.forEach { e ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Canvas(Modifier.size(8.dp)) {
                        val r = if (e.closest) size.minDimension * 0.48f else size.minDimension * 0.36f
                        drawCircle(e.color, radius = r, center = Offset(size.width / 2f, size.height / 2f))
                    }
                    Text(
                        e.name,
                        Modifier.weight(1f),
                        fontSize = 10.sp,
                        fontFamily = Tech.Mono,
                        fontWeight = if (e.closest) FontWeight.Bold else FontWeight.Normal,
                        color = if (e.closest) Tech.Ink else Tech.Ink.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        e.formatted,
                        fontSize = 10.sp,
                        fontFamily = Tech.Mono,
                        fontWeight = if (e.closest) FontWeight.Bold else FontWeight.Normal,
                        color = if (e.closest) Tech.Ink else Tech.Muted,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (total != null) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(Tech.Edge.copy(alpha = 0.5f)))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Total", fontSize = 10.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.SemiBold, color = Tech.Muted, maxLines = 1)
                    Text(formatMetric(total, unit), fontSize = 10.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.SemiBold, color = Tech.Ink, maxLines = 1)
                }
            }
        }
    }
}
