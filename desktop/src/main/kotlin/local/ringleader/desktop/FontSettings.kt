package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Settings > Appearance > Fonts. Each choice is drawn in its own font, and the whole app changes as soon as one is picked. */
@Composable internal fun FontSettingsSection() {
    val fonts = Appearance.fonts
    SectionLabel("Fonts")
    FontNote("Text font, for names, headings and sentences.")
    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TextFont.entries.forEach { font ->
            FontCard(font.label, "Fleet overview", AppFonts.text(font, fonts.thickness), fonts.text == font) {
                Appearance.chooseFonts(Appearance.fonts.copy(text = font))
            }
        }
    }
    FontNote("Label font, for buttons, labels, numbers and terminals.")
    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CodeFont.entries.forEach { font ->
            FontCard(font.label, "10.0.0.15:8006", AppFonts.code(font, fonts.thickness), fonts.code == font) {
                Appearance.chooseFonts(Appearance.fonts.copy(code = font))
            }
        }
    }
    FontNote("Thickness")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FontThickness.entries.forEach { t ->
            MiniAction(t.label, primary = fonts.thicknessApplies && fonts.thickness == t, enabled = fonts.thicknessApplies) {
                Appearance.chooseFonts(Appearance.fonts.copy(thickness = t))
            }
        }
        MiniAction("Reset fonts", enabled = fonts != FontChoice()) { Appearance.chooseFonts(FontChoice()) }
    }
    FontNote(if (fonts.thicknessApplies) "Light draws all text one step thinner. System fonts keep their own thickness."
        else "System fonts keep their own thickness. Pick another font to change it.")
    Column(Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Panel).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("SAMPLE", fontSize = 9.sp, letterSpacing = 1.sp, fontFamily = Tech.Mono, color = Tech.Muted)
        Text("debian-workbench", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text("The guest started 2 days ago and is running normally.", fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("CLUSTER CPU", fontSize = 10.sp, letterSpacing = 1.sp, fontFamily = Tech.Mono, color = Tech.Muted)
            Text("25%", fontSize = 13.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.Bold, color = Tech.Green)
            Text("502.2 KiB/s", fontSize = 11.sp, fontFamily = Tech.Mono)
            Text("OPEN DETAILS", fontSize = 11.sp, fontFamily = Tech.Mono, fontWeight = FontWeight.Bold, color = Tech.Amber)
        }
    }
}

@Composable private fun FontNote(text: String) = Text(text, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = Tech.Mono, color = Tech.Muted)

@Composable private fun FontCard(name: String, sample: String, family: FontFamily, selected: Boolean, onSelect: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Column(Modifier.widthIn(min = 132.dp).focusRing(focused, Tech.Control, gap = 2.dp)
        .border(1.dp, if (selected) Tech.Amber else Tech.Edge, Tech.Control)
        .background(if (selected) Tech.AmberWash else Color.Transparent, Tech.Control)
        .selectable(selected, interactionSource = interaction, indication = null, role = Role.RadioButton, onClick = onSelect)
        .pointerHoverIcon(PointerIcon.Hand).padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(name, fontSize = 14.sp, fontFamily = family, fontWeight = FontWeight.SemiBold, color = if (selected) Tech.Amber else Tech.Ink)
        Text(sample, fontSize = 12.sp, fontFamily = family, color = Tech.Muted)
    }
}
