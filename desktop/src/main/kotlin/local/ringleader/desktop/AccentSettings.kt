package local.ringleader.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Settings > Appearance > Accent colours: ready-made looks, one row per [AccentArea], a live sample and the theme code.
 */

/** The accent section of the appearance settings. [initialPick] opens the picker for that area at once, for screenshots. */
@Composable internal fun AccentSettingsSection(initialPick: AccentArea? = null) {
    var picking by remember { mutableStateOf(initialPick) }
    // High contrast draws its own colours; the picks stay stored.
    val ignored = Appearance.themePalette.highContrast
    SectionLabel("Accent colours")
    AccentNote("Recolour a few highlights. Backgrounds, text, running green, error red and warning amber stay with the theme.")
    if (ignored) AccentNote("High contrast is on, so custom colours are not used. Your picks are kept and return with another theme.", Tech.Ink)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ACCENT_PRESETS.forEach { PresetChip(it, !ignored) }
    }
    AccentArea.entries.forEach { area -> AreaRow(area, ignored) { picking = area } }
    MiniAction("Reset all", enabled = !Appearance.accents.isDefault) { Appearance.chooseAccents(AccentColors()) }
    AccentSample()
    ThemeCodeRow(!ignored)
    picking?.let { ColorPickerDialog(it) { picking = null } }
}

@Composable internal fun AccentNote(text: String, color: Color = Tech.Muted) =
    Text(text, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = Tech.Mono, color = color)

/** What to know about [pick] on this theme: that it is drawn lighter or darker, and whether it looks like a status colour. */
@Composable internal fun AccentPickNotes(pick: Color) {
    val theme = Appearance.themePalette
    if (!theme.highContrast) {
        val shown = readableAccent(pick, theme)
        if (shown != pick.opaqueRgb()) AccentNote("Adjusted for this theme so text stays readable: shown as ${hexOf(shown)}.", Tech.Ink)
    }
    statusLikeness(pick)?.let { AccentNote(it.note, Tech.Caution) }
}

@Composable private fun Swatch(color: Color, size: Int) =
    Box(Modifier.size(size.dp).clip(Tech.Control).background(color).border(1.dp, Tech.Edge, Tech.Control))

@Composable private fun PresetChip(preset: AccentPreset, enabled: Boolean) {
    val selected = Appearance.accents == preset.accents
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val theme = Appearance.themePalette
    val colour = preset.color?.let { if (theme.highContrast) it else readableAccent(it, theme) } ?: theme.amber
    Row(Modifier.heightIn(min = 28.dp).focusRing(focused, Tech.Control, gap = 2.dp)
        .border(1.dp, if (selected) Tech.Amber else Tech.Edge, Tech.Control)
        .background(if (selected) Tech.AmberWash else Color.Transparent, Tech.Control)
        .selectable(selected, interactionSource = interaction, indication = null, enabled = enabled, role = Role.RadioButton) {
            Appearance.chooseAccents(preset.accents)
        }
        .pointerHoverIcon(PointerIcon.Hand).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Swatch(colour, 14)
        Text(preset.name, fontSize = 12.sp, color = if (enabled) Tech.Ink else Tech.Muted)
    }
}

@Composable private fun AreaRow(area: AccentArea, ignored: Boolean, onChange: () -> Unit) {
    val own = Appearance.accents[area]
    val drawn = area.shown(Appearance.palette)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Swatch(drawn, 28)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(area.label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            AccentNote(area.description)
            AccentNote(when {
                own != null -> hexOf(own)
                area == AccentArea.Highlight -> "Theme amber · ${hexOf(drawn)}"
                else -> "Follows highlight · ${hexOf(drawn)}"
            }, Tech.Ink)
            if (own != null) AccentPickNotes(own)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MiniAction("Change", enabled = !ignored, onClick = onChange)
                MiniAction(if (area == AccentArea.Highlight) "Reset" else "Follow highlight", enabled = own != null) {
                    Appearance.chooseAccents(Appearance.accents.with(area, null))
                }
            }
        }
    }
}

/** A few real parts drawn with the live tokens. The caution tag is there to show that warnings do not move. */
@Composable internal fun AccentSample() {
    Column(Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Panel).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("SAMPLE", fontSize = 9.sp, letterSpacing = 1.sp, fontFamily = Tech.Mono, color = Tech.Muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.height(IntrinsicSize.Min).background(Tech.Raised, Tech.Control), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(Tech.Rail))
                Text("Fleet", Modifier.padding(vertical = 4.dp), fontSize = 12.sp, color = Tech.Rail)
                Box(Modifier.padding(end = 8.dp).background(Tech.Rail, Tech.Control).padding(horizontal = 5.dp, vertical = 1.dp)) {
                    Text("3", fontSize = 10.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.Bold, color = Tech.OnRail)
                }
            }
            Box(Modifier.border(1.dp, Tech.Amber, Tech.Control).background(Tech.AmberWash, Tech.Control).padding(horizontal = 12.dp, vertical = 5.dp)) {
                Text("BUTTON", fontSize = 11.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.Bold, color = Tech.Amber)
            }
            TechSwitch(true, null)
            SampleChart()
            Box(Modifier.width(96.dp).padding(vertical = 8.dp)) { TechProgress(fraction = .6f) }
            TechTag("Caution", Tech.Caution)
        }
    }
}

@Composable private fun SampleChart() {
    Canvas(Modifier.size(96.dp, 24.dp)) {
        fun line(color: Color, points: FloatArray) {
            val path = Path()
            points.forEachIndexed { i, v ->
                val at = Offset(size.width * i / (points.size - 1), size.height * (1f - v))
                if (i == 0) path.moveTo(at.x, at.y) else path.lineTo(at.x, at.y)
            }
            drawPath(path, color, style = Stroke(1.5.dp.toPx()))
        }
        line(MetricColors.secondary, floatArrayOf(.2f, .3f, .25f, .4f, .3f, .35f, .3f))
        line(MetricColors.primary, floatArrayOf(.45f, .7f, .55f, .85f, .6f, .9f, .75f))
    }
}

@Composable private fun ThemeCodeRow(canPaste: Boolean) {
    val clipboard = LocalClipboardManager.current
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    AccentNote("A theme code is a short line of text that shares these colours.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MiniAction("Copy theme code") {
            clipboard.setText(AnnotatedString(ThemeCode.encode(Appearance.accents)))
            failed = false; message = "Theme code copied."
        }
        MiniAction("Paste theme code", enabled = canPaste) {
            val pasted = ThemeCode.decode(clipboard.getText()?.text)
            failed = pasted == null
            message = if (pasted == null) "The clipboard does not hold a RingMASTER theme code." else "Theme code applied."
            pasted?.let { Appearance.chooseAccents(it) }
        }
    }
    message?.let { AccentNote(it, if (failed) Tech.Caution else Tech.Ink) }
}
