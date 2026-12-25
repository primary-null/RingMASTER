@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.desktop.HelpTip
import local.ringleader.desktop.HistorySegments
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechField

private const val CUSTOM_KEY = "CUSTOM"

/**
 * Shared time-range toolbar for a metrics screen: preset segments, inline Custom date-time fields with validation,
 * Live / Paused status with a direct return to live, zoom Back button, optional Export action and trailing content.
 */
@Composable
fun MetricToolbar(
    view: MetricTimeView,
    modifier: Modifier = Modifier,
    liveLabel: String?,
    onExport: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    var customOpen by remember { mutableStateOf(false) }
    var fromText by remember { mutableStateOf(formatMetricDateTime(view.from)) }
    var toText by remember { mutableStateOf(formatMetricDateTime(view.to)) }

    val segmentItems = remember {
        MetricTimePreset.entries.map { it.name to it.label } + (CUSTOM_KEY to "Custom")
    }
    val selectedKey = when {
        customOpen || view.preset == null -> CUSTOM_KEY
        else -> view.preset!!.name
    }

    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.5f)
    var widthPx by remember { mutableIntStateOf(0) }
    val fitsSingleRow = widthPx > 0 && with(density) { widthPx.toDp() } >= 560.dp * fontScale && fontScale <= 1.15f
    Column(
        modifier.fillMaxWidth().onSizeChanged { widthPx = it.width },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val onSelectSegment: (String) -> Unit = { key ->
                if (key == CUSTOM_KEY) {
                    fromText = formatMetricDateTime(view.from)
                    toText = formatMetricDateTime(view.to)
                    customOpen = !customOpen
                } else {
                    customOpen = false
                    MetricTimePreset.entries.firstOrNull { it.name == key }?.let { view.selectPreset(it) }
                }
            }
            if (fitsSingleRow) {
                HistorySegments(segmentItems, selectedKey, onSelectSegment)
            } else {
                WrappingSegments(segmentItems, selectedKey, onSelectSegment)
            }

            if (view.canZoomBack) {
                HelpTip("Undo last zoom (Backspace)") {
                    MiniAction("Back") { view.zoomBack() }
                }
            }

            if (view.live) {
                if (!liveLabel.isNullOrBlank()) {
                    HelpTip("Pause live updates") {
                        StatusChip(
                            text = liveLabel,
                            ink = Tech.Green,
                            edge = Tech.Green.copy(alpha = 0.55f),
                            onClick = { view.pauseLive() },
                        )
                    }
                }
            } else {
                StatusChip(
                    text = "Paused",
                    ink = Tech.Caution,
                    edge = Tech.Caution.copy(alpha = 0.65f),
                    onClick = null,
                )
                MiniAction("Resume live", primary = true) {
                    customOpen = false
                    view.resumeLive()
                }
            }

            if (onExport != null) {
                MiniAction("Export", onClick = onExport)
            }

            trailing()
        }

        if (customOpen) {
            val check = remember(fromText, toText) { validateCustomRange(fromText, toText) }
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .background(Tech.Panel, Tech.Control)
                    .border(1.dp, Tech.Edge, Tech.Control)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.Bottom,
            ) {
                Box(Modifier.widthIn(min = 180.dp, max = 230.dp)) {
                    TechField(
                        value = fromText,
                        onValue = { fromText = it },
                        label = "From",
                        placeholder = "YYYY-MM-DD HH:MM",
                        error = check.fromError,
                    )
                }
                Box(Modifier.widthIn(min = 180.dp, max = 230.dp)) {
                    TechField(
                        value = toText,
                        onValue = { toText = it },
                        label = "To",
                        placeholder = "YYYY-MM-DD HH:MM",
                        error = check.toError,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiniAction("Apply", primary = true, enabled = check.valid) {
                        val s = check.from; val e = check.to
                        if (s != null && e != null && view.setCustomRange(s, e)) {
                            customOpen = false
                        }
                    }
                    MiniAction("Cancel") { customOpen = false }
                }
            }
        }
    }
}

@Composable
private fun WrappingSegments(items: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { (key, label) ->
            val active = key == selected
            Box(
                Modifier
                    .heightIn(min = 26.dp)
                    .background(if (active) Tech.Amber.copy(alpha = 0.16f) else Color.Transparent, Tech.Control)
                    .border(1.dp, if (active) Tech.Amber else Tech.Edge, Tech.Control)
                    .clickable(role = Role.Button) { onSelect(key) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, fontSize = 11.sp, fontFamily = Tech.Mono, color = if (active) Tech.Amber else Tech.Ink, maxLines = 1)
            }
        }
    }
}

@Composable
private fun StatusChip(text: String, ink: Color, edge: Color, onClick: (() -> Unit)?) {
    Box(
        Modifier
            .heightIn(min = 26.dp)
            .border(1.dp, edge, Tech.Control)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 11.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.Medium, color = ink, maxLines = 1)
    }
}
