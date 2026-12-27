package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

/** A window that moves by less than this is called steady instead of naming its peak. */
private const val STEADY_SPAN = .05

/** "peak 27%" for the live window, "steady" when it hardly moved, or null when there is no window to describe yet. */
internal fun tileTrend(values: List<Double?>): String? {
    if (values.count { it != null } < 2) return null
    val range = gaugeRange(values) ?: return null
    return if (range.endInclusive - range.start < STEADY_SPAN) "steady" else "peak ${wholePercent(range.endInclusive)}%"
}

/**
 * One live metric: the value now, what it is out of, and its own history underneath, always on a 0 to 100 % scale so
 * the height of the line means the same on every tile. The edge and the line take the colour of the value's tone.
 * Hovering the number names the exact value with the window's minimum, average and maximum.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun LiveTile(
    value: Double?, caption: String, detail: String?, series: Series?, modifier: Modifier = Modifier,
    thresholds: MetricThresholds = MetricThresholds.Load, readout: SparkReadout = SparkReadout.Cpu,
    stale: Boolean = false, metric: (Sample) -> Double? = { it.cpu },
) {
    val shown = value?.takeIf { it.isFinite() && it >= 0.0 }
    val tone = thresholds.tone(shown).color
    val samples = series?.samples.orEmpty()
    val trend = remember(samples, metric) { tileTrend(samples.map(metric)) }
    var hovered by remember { mutableStateOf(false) }
    Column(
        modifier.fillMaxWidth().clip(Tech.Plate).background(Tech.Black.copy(alpha = .35f)).border(1.dp, Tech.Edge, Tech.Plate)
            .drawWithContent { drawContent(); drawRect(tone, size = Size(3.dp.toPx(), size.height)) }
            .padding(start = 13.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false },
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column {
                TileLabel(caption.uppercase())
                if (shown == null) Text("—", fontSize = 27.sp, lineHeight = 30.sp, color = Tech.Muted, fontFamily = Tech.Mono)
                else AnimatedNumber(shown, fontSize = 27.sp, thresholds = thresholds)
            }
            Column(Modifier.weight(1f).padding(bottom = 3.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                detail?.let {
                    Text(it, fontSize = 11.sp, lineHeight = 14.sp, color = Tech.Ink.dimmed(.85f), fontFamily = Tech.Mono,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                trend?.let { TileLabel(it) }
            }
            GaugeTip(hovered, value, detail, series, metric)
        }
        if (samples.size > 1) Sparkline(
            series!!, Modifier.fillMaxWidth().height(44.dp), floor = 1.0, readout = readout, color = tone,
            guides = listOf(thresholds.attention, thresholds.critical), stale = stale, metric = metric,
        ) else Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.CenterStart) { TileLabel("Collecting history") }
    }
}

@Composable private fun TileLabel(text: String) =
    Text(text, fontSize = 9.sp, lineHeight = 12.sp, letterSpacing = .6.sp, color = Tech.Muted, fontFamily = Tech.Mono, maxLines = 1, softWrap = false)

/** Network of the live window: both rates, then both lines on one scale. */
@Composable internal fun LiveNetwork(heading: String, series: Series, chart: Modifier, stale: Boolean) {
    val last = series.samples.lastOrNull()
    MetricHeading(heading, listOf(LegendEntry("IN", MetricColors.secondary), LegendEntry("OUT", MetricColors.primary)))
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        RateLine("IN", last?.netInRate, MetricColors.secondary, 12.sp)
        RateLine("OUT", last?.netOutRate, MetricColors.primary, 12.sp)
    }
    NetSparkline(series, chart.fillMaxWidth().height(40.dp).background(Tech.Black.copy(alpha = .35f)),
        pulse = false, ease = true, scaleLabel = true, stale = stale)
}

@Composable internal fun MiniHeading(label: String, trailing: String? = null) =
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 9.sp, letterSpacing = 1.sp, color = Tech.Muted, fontFamily = Tech.Mono, maxLines = 1)
        trailing?.let { Text(it, fontSize = 9.sp, color = Tech.Muted, fontFamily = Tech.Mono, maxLines = 1) }
    }
