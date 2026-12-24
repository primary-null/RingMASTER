package local.ringleader.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Arrow-key steps: saturation and brightness as fractions, hue in degrees. Shift takes the coarse one. */
private const val FINE = .01f
private const val COARSE = .1f
private const val HUE_FINE = 1f
private const val HUE_COARSE = 15f
private const val HEX_INPUT_LIMIT = 16

internal const val PICKER_SQUARE_TAG = "picker-square"
internal const val PICKER_HUE_TAG = "picker-hue"

/** What the picker did to the saved picks, read when it goes away. Not state: nothing draws from it. */
private class PickerSession { var saved = false; var applied = false }

private fun channelTexts(color: Color): List<String> = listOf(color.red, color.green, color.blue).map { (it * 255f).roundToInt().toString() }

private fun channelValue(text: String): Int? = text.toIntOrNull()?.takeIf { it in 0..255 }

/**
 * The colour picker for one [area]. Every change previews on the whole app; letting go of the square or the hue strip
 * saves it. Apply keeps the colour; Cancel and Escape put back what was there when the picker opened.
 */
@Composable internal fun ColorPickerDialog(area: AccentArea, onClose: () -> Unit) {
    val original = remember { Appearance.accents }
    val start = remember { (original.effective(area) ?: area.shown(Appearance.themePalette)).opaqueRgb() }
    var hsv by remember { mutableStateOf(hsvOf(start)) }
    var picked by remember { mutableStateOf(start) }
    var hex by remember { mutableStateOf(hexOf(start)) }
    var channels by remember { mutableStateOf(channelTexts(start)) }
    val session = remember { PickerSession() }
    val focus = remember { FocusRequester() }

    fun preview(color: Color) { picked = color; Appearance.previewAccents(original.with(area, color)) }
    fun move(next: Hsv) { hsv = next; preview(hsvColor(next)); hex = hexOf(picked); channels = channelTexts(picked) }
    // A grey or black has no hue of its own, so the strip stays where it was.
    fun take(color: Color) { hsv = hsvOf(color).let { if (it.saturation == 0f || it.value == 0f) it.copy(hue = hsv.hue) else it }; preview(color) }
    fun commit() { session.saved = true; Appearance.chooseAccents(original.with(area, picked)) }
    fun restore() { if (session.saved) Appearance.chooseAccents(original) else Appearance.cancelAccentPreview() }
    fun accept() {
        session.applied = true
        // Nothing moved: an area that was following the highlight keeps following it.
        if (picked == start) restore() else { Appearance.chooseAccents(original.with(area, picked)); Appearance.rememberColor(picked) }
        onClose()
    }
    DisposableEffect(Unit) { onDispose { if (!session.applied) restore() } }

    val valid = parseHex(hex) != null && channels.all { channelValue(it) != null }
    TechDialog("${area.label} colour", onClose, width = 520.dp, subtitle = area.description, dismiss = Dismiss.Soft, initialFocus = focus,
        actions = {
            TechAction("Apply", active = true, enabled = valid) { accept() }
            TechAction("Cancel", onClick = onClose)
        }) {
        // The dialog's body is composed during layout, after the dialog first hands out the keyboard: the square asks once it exists.
        LaunchedEffect(Unit) { withFrameNanos { }; focus.requestFocus() }
        PickerPad("Saturation and brightness", "Saturation ${percent(hsv.saturation)}, brightness ${percent(hsv.value)}, ${hexOf(picked)}",
            Modifier.fillMaxWidth().height(160.dp).testTag(PICKER_SQUARE_TAG), focus,
            onPoint = { x, y -> move(Hsv(hsv.hue, x, 1f - y)) },
            onStep = { dx, dy, coarse ->
                val step = if (coarse) COARSE else FINE
                move(Hsv(hsv.hue, (hsv.saturation + dx * step).coerceIn(0f, 1f), (hsv.value + dy * step).coerceIn(0f, 1f)))
            },
            onRelease = { commit() }) { drawSquare(hsv) }
        PickerPad("Hue", "${hsv.hue.roundToInt()} degrees, ${hexOf(picked)}",
            Modifier.fillMaxWidth().height(24.dp).testTag(PICKER_HUE_TAG), null,
            onPoint = { x, _ -> move(hsv.copy(hue = x * 360f)) },
            onStep = { dx, dy, coarse ->
                move(hsv.copy(hue = (hsv.hue + (dx + dy) * if (coarse) HUE_COARSE else HUE_FINE).coerceIn(0f, 360f)))
            },
            onRelease = { commit() }) { drawHue(hsv.hue) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1.8f)) {
                TechField(hex, { typed ->
                    if (typed.length <= HEX_INPUT_LIMIT) {
                        hex = typed
                        parseHex(typed)?.let { take(it); channels = channelTexts(it) }
                    }
                }, "Hex", error = if (parseHex(hex) == null) "Not a colour. Use #RGB or #RRGGBB." else null)
            }
            listOf("R", "G", "B").forEachIndexed { index, name ->
                Box(Modifier.weight(1f)) {
                    TechNumberField(channels[index], { typed ->
                        channels = channels.toMutableList().also { it[index] = typed }
                        val rgb = channels.map { channelValue(it) }
                        if (rgb.all { it != null }) Color(rgb[0]!!, rgb[1]!!, rgb[2]!!).let { take(it); hex = hexOf(it) }
                    }, name, error = if (channelValue(channels[index]) == null) "0 to 255" else null)
                }
            }
        }
        Comparison(start, picked)
        AccentPickNotes(picked)
        if (Appearance.recentColors.isNotEmpty()) RecentColors { color ->
            take(color); hex = hexOf(color); channels = channelTexts(color); commit()
        }
        AccentSample()
    }
}

private fun percent(fraction: Float) = "${(fraction * 100).roundToInt()} %"

/** The colour the picker opened with beside the new one, and what the theme draws when it has to adjust the new one. */
@Composable private fun Comparison(before: Color, after: Color) {
    val theme = Appearance.themePalette
    val shown = if (theme.highContrast) after else readableAccent(after, theme)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val parts = listOfNotNull("Before" to before, "New" to after, if (shown != after) "Shown" to shown else null)
        parts.forEach { (label, color) ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.fillMaxWidth().height(28.dp).background(color, Tech.Control).border(1.dp, Tech.Edge, Tech.Control))
                AccentNote("$label ${hexOf(color)}")
            }
        }
    }
}

@Composable private fun RecentColors(onPick: (Color) -> Unit) {
    AccentNote("Recent colours")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Appearance.recentColors.forEach { color ->
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            Box(Modifier.size(24.dp).focusRing(focused, Tech.Control, gap = 2.dp).background(color, Tech.Control).border(1.dp, Tech.Edge, Tech.Control)
                .semantics { contentDescription = "Recent colour ${hexOf(color)}" }
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) { onPick(color) }
                .pointerHoverIcon(PointerIcon.Hand))
        }
    }
}

/**
 * A surface that is pointed at, dragged over or stepped with the arrow keys. [onPoint] gets fractions of its width and
 * height; [onStep] gets -1, 0 or 1 to the right and upwards; [onRelease] runs when the pointer or the key is let go.
 */
@Composable private fun PickerPad(label: String, state: String, modifier: Modifier, focus: FocusRequester?,
    onPoint: (Float, Float) -> Unit, onStep: (Float, Float, Boolean) -> Unit, onRelease: () -> Unit, draw: DrawScope.() -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val own = remember { FocusRequester() }
    val requester = focus ?: own
    val point by rememberUpdatedState(onPoint)
    val release by rememberUpdatedState(onRelease)
    // The padding keeps the handle and the focus ring inside the dialog's scrolling body at the edges.
    Box(Modifier.padding(horizontal = 8.dp, vertical = 5.dp)) {
        Canvas(modifier.semantics { contentDescription = label; stateDescription = state }
            .focusRing(focused, gap = 3.dp)
            .focusRequester(requester)
            .onKeyEvent { e ->
                val dx = when (e.key) { Key.DirectionLeft -> -1f; Key.DirectionRight -> 1f; else -> 0f }
                val dy = when (e.key) { Key.DirectionUp -> 1f; Key.DirectionDown -> -1f; else -> 0f }
                if (dx == 0f && dy == 0f) false else {
                    if (e.type == KeyEventType.KeyDown) onStep(dx, dy, e.isShiftPressed) else if (e.type == KeyEventType.KeyUp) release()
                    true
                }
            }
            .focusable(interactionSource = interaction)
            .pointerHoverIcon(PointerIcon.Crosshair)
            .pointerInput(Unit) {
                fun at(position: Offset) = point((position.x / size.width).coerceIn(0f, 1f), (position.y / size.height).coerceIn(0f, 1f))
                awaitEachGesture {
                    val down = awaitFirstDown()
                    requester.requestFocus()
                    down.consume()
                    at(down.position)
                    drag(down.id) { at(it.position); it.consume() }
                    release()
                }
            }, onDraw = draw)
    }
}

private fun DrawScope.drawSquare(hsv: Hsv) {
    drawRect(Brush.horizontalGradient(listOf(Color.White, hsvColor(Hsv(hsv.hue, 1f, 1f)))))
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
    val at = Offset(hsv.saturation * size.width, (1f - hsv.value) * size.height)
    // Black around white, so the handle shows on any colour under it.
    drawCircle(Color.Black, 7.dp.toPx(), at, style = Stroke(4.dp.toPx()))
    drawCircle(Color.White, 7.dp.toPx(), at, style = Stroke(2.dp.toPx()))
}

private fun DrawScope.drawHue(hue: Float) {
    drawRect(Brush.horizontalGradient((0..6).map { hsvColor(Hsv(it * 60f, 1f, 1f)) }))
    val width = 6.dp.toPx()
    val at = Offset(hue / 360f * size.width - width / 2, -2.dp.toPx())
    val handle = Size(width, size.height + 4.dp.toPx())
    drawRect(Color.Black, at, handle, style = Stroke(4.dp.toPx()))
    drawRect(Color.White, at, handle, style = Stroke(2.dp.toPx()))
}
