package local.ringleader.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.interaction.*
import androidx.compose.animation.core.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

// The desktop component set: square-cut frames, mono labels, amber accents.
object Tech {
    val Space4 = 4.dp; val Space8 = 8.dp; val Space12 = 12.dp; val Space16 = 12.dp; val Space24 = 16.dp; val Space32 = 32.dp
    val Title = 18.sp; val Section = 16.sp; val Body = 13.sp; val Label = 11.sp
    /** Fonts come from the settings too: [Mono] for labels, numbers and terminals, [Sans] for everything else. */
    val Mono: FontFamily get() = AppFonts.code(Appearance.fonts.code, Appearance.fonts.thickness)
    val Sans: FontFamily get() = AppFonts.text(Appearance.fonts.text, Appearance.fonts.thickness)
    // Colours come from the active palette (Appearance), so every screen follows the theme and background settings.
    val Canvas: Color get() = Appearance.palette.canvas
    val Black: Color get() = Appearance.palette.black
    val Panel: Color get() = Appearance.palette.panel
    val Raised: Color get() = Appearance.palette.raised
    val Edge: Color get() = Appearance.palette.edge
    val Ink: Color get() = Appearance.palette.ink
    val Muted: Color get() = Appearance.palette.muted
    val Amber: Color get() = Appearance.palette.amber
    val Green: Color get() = Appearance.palette.green
    val Red: Color get() = Appearance.palette.red
    val OnAccent: Color get() = Appearance.palette.onAccent
    val AmberWash: Color get() = Appearance.palette.amberWash
    // [Amber] is the highlight and follows the person's pick. A warning, stale or pending state uses [Caution], which never does.
    val Caution: Color get() = Appearance.palette.caution
    val Rail: Color get() = Appearance.palette.rail
    val OnRail: Color get() = Appearance.palette.onRail
    val Chart: Color get() = Appearance.palette.chart
    val Motion: Color get() = Appearance.palette.motion
    val OnStatus: Color get() = Appearance.palette.onStatus
    val Light: Boolean get() = Appearance.palette.light
    /** A disabled control's label. High contrast keeps it readable (at least 4.5:1) instead of fading it out. */
    val Disabled: Color get() = Appearance.palette.disabled
    val Plate = CutCornerShape(bottomEnd = 18.dp)
    val Control = CutCornerShape(bottomEnd = 8.dp)
}

/** Dimmed text (secondary values, placeholders, hints). High contrast never dims text. */
fun Color.dimmed(alpha: Float): Color = if (Appearance.palette.highContrast) this else copy(alpha = alpha)

/** Material colours from the active palette. Surfaces stay opaque even over a background image, so menus and dialogs read cleanly. */
val ringColors: ColorScheme get() = Appearance.palette.let { p ->
    val base = if (p.light) lightColorScheme() else darkColorScheme()
    base.copy(primary = p.amber, onPrimary = p.onAccent, primaryContainer = p.amberWash, onPrimaryContainer = p.amber,
        secondary = p.muted, secondaryContainer = p.materialRaised, onSecondaryContainer = p.ink,
        background = p.canvas, onBackground = p.ink, surface = p.materialPanel, onSurface = p.ink,
        surfaceVariant = p.materialRaised, onSurfaceVariant = p.muted, outline = p.edge, outlineVariant = p.edge.copy(alpha = .6f),
        surfaceContainer = p.materialPanel, surfaceContainerHigh = p.materialRaised, surfaceContainerHighest = p.materialRaised,
        surfaceContainerLow = p.materialPanel, surfaceContainerLowest = p.materialPanel, inverseSurface = p.ink, inverseOnSurface = p.materialPanel,
        error = p.red, onError = p.onStatus)
}

@Composable fun TechAction(label: String, modifier: Modifier = Modifier, active: Boolean = false,
    enabled: Boolean = true, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val tint by animateColorAsState(if(active || hovered || pressed || focused) Tech.Amber else Tech.Edge, LocalMotion.current.fade(MotionDur.Quick))
    OutlinedButton(interactionSource = interaction, onClick = onClick, enabled = enabled, modifier = modifier.heightIn(min = 32.dp),
        shape = Tech.Control, border = BorderStroke(1.dp, tint),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (active) Tech.AmberWash else Color.Transparent,
            contentColor = if (active) Tech.Amber else Tech.Ink, disabledContentColor = if (Appearance.palette.highContrast) Tech.Disabled else Tech.Ink.copy(alpha = .38f)),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label.uppercase(), fontFamily = Tech.Mono, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 0.6.sp)
    }
}

/** For a title and its buttons in a FlowRow: pushed to opposite sides, and wrapped before the gap gets smaller than [spacing]. */
internal object ApartOrWrapped : Arrangement.Horizontal {
    override val spacing = Tech.Space12
    override fun androidx.compose.ui.unit.Density.arrange(
        totalSize: Int, sizes: IntArray, layoutDirection: androidx.compose.ui.unit.LayoutDirection, outPositions: IntArray,
    ) = with(Arrangement.SpaceBetween) { arrange(totalSize, sizes, layoutDirection, outPositions) }
}

@Composable fun SectionLabel(label: String, modifier: Modifier = Modifier, suffix: String? = null) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(14.dp, 3.dp).background(Tech.Amber))
        Text(label.uppercase(), fontFamily = Tech.Mono, fontSize = 12.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Bold, color = Tech.Muted)
        if (suffix != null) Text(suffix, fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Ink)
    }
}

@Composable fun TechPanel(modifier: Modifier = Modifier, rail: Color = Tech.Edge, selected: Boolean = false,
    onClick: (() -> Unit)? = null, background: Color = Tech.Panel, padding: androidx.compose.ui.unit.Dp = Tech.Space12, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = modifier.clip(Tech.Plate).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        color = if (selected) Tech.Raised else background, shape = Tech.Plate,
        border = BorderStroke(1.dp, if (selected) Tech.Amber else Tech.Edge)) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(rail))
            Column(Modifier.weight(1f).padding(padding), content = content)
        }
    }
}

@Composable fun StatusTag(label: String, healthy: Boolean = false) {
    val reduce = LocalReduceMotion.current
    val phase = LocalMotionPhase.current
    val pulsing = healthy && !reduce && phase.active.value
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Canvas(Modifier.size(5.dp)) {
            val alpha = if (!pulsing) 1f else 0.4f + 0.6f * ((phase.pulse.floatValue - 0.15f) / 0.45f).coerceIn(0f, 1f)
            drawRect(if (healthy) Tech.Green.copy(alpha = alpha) else Tech.Muted)
        }
        Text(label.uppercase(), fontFamily = Tech.Mono, fontSize = 11.sp, color = if (healthy) Tech.Green else Tech.Muted)
    }
}

@Composable fun RingMark() {
    Canvas(Modifier.size(34.dp)) {
        drawCircle(Tech.Edge, radius = size.minDimension * 0.42f, style = Stroke(2.dp.toPx()))
        drawArc(Tech.Amber, -90f, 240f, false, style = Stroke(3.dp.toPx()))
        drawCircle(Tech.Ink, radius = 3.dp.toPx())
        drawCircle(Tech.Amber, radius = 3.dp.toPx(), center = Offset(size.width * 0.5f, size.height * 0.08f))
    }
}

@Composable fun Appear(content: @Composable () -> Unit) {
    val reduce=LocalReduceMotion.current
    var visible by remember { mutableStateOf(reduce) }
    LaunchedEffect(Unit) { visible=true }
    androidx.compose.animation.AnimatedVisibility(visible,enter=androidx.compose.animation.fadeIn(tween(if(reduce) 0 else 180)),exit=androidx.compose.animation.fadeOut(tween(0))) { content() }
}

/**
 * Hover-only tooltip near the pointer. Material's TooltipBox opens a popup that takes the next click
 * outside it as a dismiss, so a quick click on a neighbouring control only closed the tooltip.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun HelpTip(text: String, identity: Boolean = false, content: @Composable () -> Unit) {
    androidx.compose.foundation.TooltipArea(
        tooltip = {
            Surface(color = Tech.Raised, shape = Tech.Control, border = BorderStroke(1.dp, Tech.Edge), shadowElevation = 4.dp) {
                Text(text, Modifier.widthIn(max = 360.dp).padding(horizontal = 8.dp, vertical = 5.dp).then(if (identity) Modifier.identity() else Modifier), fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Ink)
            }
        },
        delayMillis = 450,
        tooltipPlacement = androidx.compose.foundation.TooltipPlacement.CursorPoint(offset = androidx.compose.ui.unit.DpOffset(4.dp, 18.dp)),
    ) { content() }
}
/** Title-bar control marks. [Restore] is shown while the window is maximised. */
enum class WindowGlyph(val label: String) { Minimize("Minimise"), Maximize("Maximise"), Restore("Restore"), Close("Close") }

@Composable fun WindowControl(
    glyph: WindowGlyph,
    outsideHovered: Boolean = false,
    outsidePressed: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val close = glyph == WindowGlyph.Close
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    // The native frame owns the maximise button's pointer, so Compose never sees that hover or press.
    val hot = hovered || pressed || outsideHovered || outsidePressed
    val ink = if (close && hot) Tech.OnStatus else Tech.Ink
    val fill = if (hot) { if (close) Tech.Red else Tech.Edge } else Color.Transparent
    val modifier = Modifier.width(40.dp).height(32.dp).semantics { contentDescription = glyph.label }
    val mark = @Composable {
        // Drawn, not font glyphs: a crisp 1dp mark at every scale, and no missing-glyph box on a Linux font set.
        Canvas(Modifier.size(10.dp)) { drawWindowGlyph(glyph, ink) }
    }
    if (onClick != null) {
        TextButton(onClick = onClick, interactionSource = interaction, modifier = modifier,
            shape = androidx.compose.ui.graphics.RectangleShape, contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.textButtonColors(containerColor = fill, contentColor = ink)) { mark() }
    } else {
        Box(modifier.background(fill), contentAlignment = Alignment.Center) { mark() }
    }
}

/** The old text labels ("—", "□", "×"), still used by the screenshot scenes that rebuild the title bar. */
@Composable fun WindowControl(label: String, onClick: () -> Unit) =
    WindowControl(when (label) { "—", "-" -> WindowGlyph.Minimize; "×", "x" -> WindowGlyph.Close; else -> WindowGlyph.Maximize }, onClick = onClick)

internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawWindowGlyph(glyph: WindowGlyph, color: Color) {
    val stroke = 1.dp.toPx().coerceAtLeast(1f)
    val half = stroke / 2
    val w = size.width; val h = size.height
    when (glyph) {
        // Centred on a pixel row, so the 1px bar stays solid instead of smearing over two rows.
        WindowGlyph.Minimize -> { val y = (h / 2).toInt() + half; drawLine(color, Offset(0f, y), Offset(w, y), stroke) }
        WindowGlyph.Maximize -> drawRect(color, Offset(half, half), androidx.compose.ui.geometry.Size(w - stroke, h - stroke), style = Stroke(stroke))
        WindowGlyph.Restore -> {
            // A front square low left, and the edge of the one behind it showing above and to the right.
            val back = w * .2f
            drawRect(color, Offset(half, back + half), androidx.compose.ui.geometry.Size(w - back - stroke, h - back - stroke), style = Stroke(stroke))
            val behind = androidx.compose.ui.graphics.Path().apply {
                moveTo(back + half, back); lineTo(back + half, half); lineTo(w - half, half); lineTo(w - half, h - back - half); lineTo(w - back, h - back - half)
            }
            drawPath(behind, color, style = Stroke(stroke))
        }
        WindowGlyph.Close -> {
            drawLine(color, Offset(0f, 0f), Offset(w, h), stroke)
            drawLine(color, Offset(w, 0f), Offset(0f, h), stroke)
        }
    }
}

/**
 * Keyboard focus ring: a 1dp amber outline in [shape], drawn [gap] outside the element so it still shows on an amber
 * control. Rail rows draw the same mark at their own edge.
 */
fun Modifier.focusRing(focused: Boolean, shape: androidx.compose.ui.graphics.Shape = androidx.compose.ui.graphics.RectangleShape, gap: androidx.compose.ui.unit.Dp = 0.dp): Modifier =
    if (!focused) this else this.drawWithContent {
        drawContent()
        val g = gap.toPx(); val stroke = 1.dp.toPx()
        val ring = androidx.compose.ui.geometry.Size(size.width + 2 * g - stroke, size.height + 2 * g - stroke)
        val outline = shape.createOutline(ring, layoutDirection, this)
        translate(-g + stroke / 2, -g + stroke / 2) { drawOutline(outline, Tech.Amber, style = Stroke(stroke)) }
    }

/**
 * Compact 28dp desktop action for toolbars and cards. [glow] (0 to 1) blends the plain style towards the amber one;
 * it is for an action that lights up for a moment and then settles (see [ArrivalAction]). [danger] writes it in red.
 */
@Composable fun MiniAction(label: String, primary: Boolean = false, enabled: Boolean = true, width: androidx.compose.ui.unit.Dp? = null, glow: Float = 0f, danger: Boolean = false, onClick: () -> Unit) =
    // Desktop pointer target: drop Material's 48dp touch minimum so the button stays 28dp tall.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides androidx.compose.ui.unit.Dp.Unspecified) {
    val lit = if (primary) 1f else glow.coerceIn(0f, 1f)
    // Keyboard focus draws the amber ring 2dp outside, as on the Settings tabs, so it shows on a primary (amber) action too.
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    TextButton(onClick=onClick, enabled=enabled, shape=Tech.Control, contentPadding=PaddingValues(horizontal=if (width != null) 0.dp else 10.dp, vertical=0.dp), interactionSource=interaction,
        modifier=Modifier.heightIn(min = 26.dp).then(if (width != null) Modifier.width(width) else Modifier).focusRing(focused, Tech.Control, gap = 2.dp).border(1.dp, if (enabled) androidx.compose.ui.graphics.lerp(Tech.Edge, Tech.Amber, lit) else Tech.Edge, Tech.Control),
        colors=ButtonDefaults.textButtonColors(contentColor=if (danger) Tech.Red else androidx.compose.ui.graphics.lerp(Tech.Ink, Tech.Amber, lit),
            disabledContentColor=Tech.Disabled)) {
        Text(label.uppercase(), fontFamily=Tech.Mono, fontSize=11.sp, fontWeight=FontWeight.Bold, letterSpacing=.5.sp)
    }
}

internal const val ARRIVAL_HOLD_MS = 900
internal const val ARRIVAL_FADE_MS = 700

/**
 * 1 when [arrival] changes while [lit], held for a moment, then faded to 0. Amber that announces something (a guest
 * was selected, the console took the keyboard) and then gets out of the way instead of staying lit. With reduced
 * motion it is on for the hold and then off, with no fade.
 */
@Composable fun rememberArrivalGlow(arrival: Any?, lit: Boolean = true): State<Float> {
    val glow = remember { androidx.compose.animation.core.Animatable(0f) }
    val reduced = LocalReduceMotion.current
    LaunchedEffect(arrival, lit) {
        if (!lit) { glow.snapTo(0f); return@LaunchedEffect }
        glow.snapTo(1f)
        // One millisecond, not zero, under reduced motion: a zero-length tween ignores its delay and ends at once.
        glow.animateTo(0f, tween(if (reduced) 1 else ARRIVAL_FADE_MS, delayMillis = ARRIVAL_HOLD_MS, easing = LinearOutSlowInEasing))
    }
    return glow.asState()
}

/** An action that lights up amber when [arrival] changes, then settles to the plain style. Only this button redraws while it fades. */
@Composable fun ArrivalAction(label: String, arrival: Any?, enabled: Boolean = true, onClick: () -> Unit) {
    val glow by rememberArrivalGlow(arrival)
    MiniAction(label, enabled = enabled, glow = glow, onClick = onClick)
}

@Composable fun IdentityTile(label: String, template: Boolean = false) {
    // Grows with the text size: a fixed 22 units cut "VM" to its top half ("VI") at 150 % text.
    Box(Modifier.heightIn(min = 22.dp).widthIn(min = 26.dp).background(Tech.Raised, Tech.Control).border(1.dp, Tech.Edge, Tech.Control).padding(start = 3.dp, end = 5.dp), contentAlignment = Alignment.Center) {
        Text(if(template) "$label*" else label, fontFamily=Tech.Mono, fontSize=9.sp, lineHeight=11.sp, color=Tech.Muted, maxLines=1, softWrap=false)
    }
}

/**
 * On/off control in the Tech language: a cut-corner track with a square thumb that slides to the amber side.
 * Pass a null [onChange] when a parent row already handles the click (menus), so the switch only shows state.
 */
@Composable fun TechSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val motion = LocalMotion.current
    // The thumb slide is movement (it snaps under Reduce motion); the colours are tints and keep their short fade.
    val travel by animateFloatAsState(if (checked) 1f else 0f, if (motion.reduced) snap() else tween(MotionDur.Short, easing = MotionEase.Standard))
    val edge by animateColorAsState(when {
        !enabled -> Tech.Edge.copy(alpha = .5f)
        checked -> Tech.Amber
        hovered || focused -> Tech.Amber.copy(alpha = .6f)
        else -> Tech.Edge
    }, motion.fade(MotionDur.Quick))
    val fill by animateColorAsState(if (checked && enabled) Tech.AmberWash else Color.Transparent, motion.fade(MotionDur.Quick))
    val thumb by animateColorAsState(when { !enabled -> Tech.Muted.copy(alpha = .4f); checked -> Tech.Amber; else -> Tech.Muted }, motion.fade(MotionDur.Quick))
    val shape = CutCornerShape(bottomEnd = 6.dp)
    // The drawn track stays 36 by 18; an interactive switch takes a 24dp tall pointer target around it (WCAG 2.5.8).
    val target = if (onChange != null) Modifier.height(SWITCH_TARGET.dp).toggleable(checked, interactionSource = interaction, indication = null, enabled = enabled, role = Role.Switch) { onChange(it) }
        .hoverable(interaction).pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand) else Modifier
    Box(modifier.width(36.dp).then(target), contentAlignment = Alignment.Center) {
    Box(Modifier.size(36.dp, 18.dp).focusRing(focused && onChange != null, shape, gap = 3.dp).clip(shape).background(fill).border(1.dp, edge, shape)
        .padding(3.dp)) {
        // The thumb is a 12dp square; the off side shows a faint tick so both states read without colour.
        Canvas(Modifier.fillMaxSize()) {
            val side = size.height
            val x = (size.width - side) * travel
            if (!checked) drawRect(Tech.Edge, Offset(size.width - side / 2 - 1.dp.toPx(), side * .25f), androidx.compose.ui.geometry.Size(2.dp.toPx(), side * .5f))
            drawRect(thumb, Offset(x, 0f), androidx.compose.ui.geometry.Size(side, side))
        }
    }
    }
}

/** Pointer target height of an interactive [TechSwitch], in dp. */
internal const val SWITCH_TARGET = 24

/** Check box in the Tech language: a cut-corner square that fills amber with a dark tick. The whole [label] row toggles it. */
@Composable fun TechCheck(checked: Boolean, onChange: (Boolean) -> Unit, label: String, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val motion = LocalMotion.current
    val fill by animateColorAsState(if (checked && enabled) Tech.Amber else Color.Transparent, motion.fade(MotionDur.Quick))
    val edge by animateColorAsState(when { !enabled -> Tech.Edge.copy(alpha = .5f); checked || hovered -> Tech.Amber; else -> Tech.Edge }, motion.fade(MotionDur.Quick))
    val shape = CutCornerShape(bottomEnd = 4.dp)
    Row(modifier.heightIn(min = 28.dp).toggleable(checked, interactionSource = interaction, indication = null, enabled = enabled, role = Role.Checkbox) { onChange(it) }
        .hoverable(interaction).pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(16.dp).focusRing(focused, shape, gap = 3.dp).clip(shape).background(fill).border(1.dp, edge, shape)) {
            if (checked) Canvas(Modifier.fillMaxSize().padding(3.dp)) {
                val tick = androidx.compose.ui.graphics.Path().apply {
                    moveTo(size.width * .08f, size.height * .52f); lineTo(size.width * .4f, size.height * .82f); lineTo(size.width * .94f, size.height * .18f)
                }
                drawPath(tick, Tech.OnAccent, style = Stroke(2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Square))
            }
        }
        Text(label, fontSize = 13.sp, color = if (enabled) Tech.Ink else Tech.Muted)
    }
}

/** Slider in the Tech language: a 2dp track, amber up to the value, and an upright cut-corner thumb. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun TechSlider(value: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    range: ClosedFloatingPointRange<Float> = 0f..1f, onDone: (() -> Unit)? = null) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val dragged by interaction.collectIsDraggedAsState()
    val accent = if (enabled) Tech.Amber else Tech.Muted.copy(alpha = .5f)
    Slider(value, onChange, modifier.hoverable(interaction), enabled = enabled, valueRange = range, onValueChangeFinished = onDone, interactionSource = interaction,
        thumb = {
            val shape = CutCornerShape(bottomEnd = 4.dp)
            Box(Modifier.size(10.dp, if (hovered || dragged) 20.dp else 16.dp).clip(shape).background(if (dragged) Tech.Amber else Tech.Raised).border(1.dp, accent, shape))
        },
        track = { state ->
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction = if (span == 0f) 0f else ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f)
            Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                drawRect(Tech.Edge)
                drawRect(accent, size = androidx.compose.ui.geometry.Size(size.width * fraction, size.height))
            }
        })
}

/**
 * How a modal ends without one of its own buttons. Escape always cancels; only [Light] also closes on a click outside.
 * [Light]: read-only or instant-apply content (Settings, Pinned, Permissions). [Soft]: a form whose typed input must
 * survive a stray click. [Confirm]: a confirmation; Escape is Cancel and never the commit. Confirm is the default, so a
 * new dialog that forgets to choose is the safe kind.
 */
enum class Dismiss { Light, Soft, Confirm }

/** What an open overlay is, for the window shortcuts. [Shell] is open but owns Escape itself (the node terminal). */
enum class ModalKind { Settings, Dialog, Overlay, Shell }

/**
 * The in-window overlays that are open, newest last. Window shortcuts, the browser key path and the overlays share it:
 * while anything is open, page shortcuts stay still, and Escape closes only the top one.
 */
@Stable class ModalStack {
    class Entry internal constructor(val kind: ModalKind, internal val close: (() -> Unit)?)
    private val entries = mutableStateListOf<Entry>()
    val open: Boolean get() = entries.isNotEmpty()
    val top: Entry? get() = entries.lastOrNull()
    internal fun push(kind: ModalKind, close: (() -> Unit)?): Entry = Entry(kind, close).also { entries.add(it) }
    internal fun remove(entry: Entry) { entries.remove(entry) }
    /** Closes the top overlay when it can be closed by Escape. Nothing beneath it is touched. */
    fun closeTop(): Boolean { val close = top?.close ?: return false; close(); return true }
}

val LocalModalStack = staticCompositionLocalOf<ModalStack?> { null }

/** Records an open overlay in [LocalModalStack] for as long as this is composed. [onClose] null: Escape is not ours. */
@Composable internal fun RegisterModal(kind: ModalKind, onClose: (() -> Unit)?) {
    val stack = LocalModalStack.current ?: return
    val close = rememberUpdatedState(onClose)
    val closable = onClose != null
    DisposableEffect(stack, kind, closable) {
        val entry = stack.push(kind, if (closable) ({ close.value?.invoke(); Unit }) else null)
        onDispose { stack.remove(entry) }
    }
}

/** The dialog properties for one dismiss class. The open and close animation is off under Reduce motion and Lite. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun techDialogProperties(dismiss: Dismiss, reduce: Boolean) = androidx.compose.ui.window.DialogProperties(
    dismissOnBackPress = true, dismissOnClickOutside = dismiss == Dismiss.Light, usePlatformDefaultWidth = false, animateTransition = !reduce)

/**
 * The shared modal frame under [TechDialog] and Settings: an in-window dialog whose direct child is [content] at its
 * own size, so the scrim around it is outside and a full click there closes a [Dismiss.Light] modal. A press that starts
 * inside (a slider drag) and ends outside does not. Escape is handled inside the dialog as well, because a browser
 * session and the scene tests have no platform back key. [initialFocus] takes the keyboard on open (Cancel, a first
 * field, the active tab); without one the frame takes it, so Escape still arrives.
 */
@Composable internal fun TechModal(onDismiss: () -> Unit, dismiss: Dismiss, kind: ModalKind = ModalKind.Dialog,
    initialFocus: androidx.compose.ui.focus.FocusRequester? = null, content: @Composable () -> Unit) {
    val reduce = LocalReduceMotion.current || LocalMotion.current.reduced
    val close = rememberUpdatedState(onDismiss)
    RegisterModal(kind) { close.value() }
    androidx.compose.ui.window.Dialog(onDismissRequest = { close.value() }, properties = techDialogProperties(dismiss, reduce)) { SessionClipboardScope {
        val frame = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(Unit) {
            // The dialog layer can attach a frame after its first composition; ask again until the focus holds.
            repeat(3) {
                val held = initialFocus?.let { runCatching { it.requestFocus(androidx.compose.ui.focus.FocusDirection.Enter) }.getOrDefault(false) } == true ||
                    runCatching { frame.requestFocus(androidx.compose.ui.focus.FocusDirection.Enter) }.getOrDefault(false)
                if (held) return@LaunchedEffect
                withFrameNanos { }
            }
        }
        Box(Modifier.focusRequester(frame).focusable().onPreviewKeyEvent { event ->
            if (event.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && event.key == androidx.compose.ui.input.key.Key.Escape) { close.value(); true } else false
        }) { content() }
    } }
}

/**
 * Modal dialog in the Tech language, drawn inside the RingMASTER window (never an OS window with a light title bar).
 * Escape calls [onDismiss]; a click outside does too only for [Dismiss.Light]. [actions] sit bottom right, primary
 * action first. [initialFocus], when given, is attached by the caller to the control that takes the keyboard on open:
 * Cancel for a confirmation, the first field for a form.
 */
@Composable fun TechDialog(title: String, onDismiss: () -> Unit, width: androidx.compose.ui.unit.Dp = 520.dp, subtitle: String? = null,
    dismiss: Dismiss = Dismiss.Confirm, initialFocus: androidx.compose.ui.focus.FocusRequester? = null,
    actions: @Composable RowScope.() -> Unit = {},
    /** Kept in view above [actions] while the body scrolls: an input an action depends on, such as a typed confirmation. */
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit) {
    TechModal(onDismiss, dismiss, ModalKind.Dialog, initialFocus) {
        BoxWithConstraints {
            // A short window (a laptop at a large interface size, or large text): the title scrolls with the body and the
            // frame widens where the window allows, so the fields get the height; the actions and footer stay in view.
            val textScale = androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
            val short = maxHeight < 440.dp * textScale
            val frameWidth = if (short && maxWidth > width + 48.dp) minOf(maxWidth - 48.dp, width * 1.35f) else width
            val pad = if (short) 14.dp else 20.dp
            val body = rememberScrollState()
            val scope = rememberCoroutineScope()
            val heading: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, fontSize = Tech.Title, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
                    // The theme's body line height is loose for an 11-point subtitle; a short window cannot spare it.
                    if (subtitle != null) Text(subtitle, fontSize = Tech.Label, color = Tech.Muted, lineHeight = if (short) 15.sp else TextUnit.Unspecified)
                }
            }
            Surface(Modifier.width(frameWidth).heightIn(max = 760.dp), color = ringColors.surface, shape = Tech.Plate, border = BorderStroke(1.dp, Tech.Edge), shadowElevation = 12.dp) {
                // The amber edge is drawn, not measured: an intrinsic-height row cannot hold the body's scrollbar.
                Column(Modifier.drawBehind { drawRect(Tech.Amber, size = androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height)) }
                    .padding(start = 3.dp + pad, top = pad, end = pad, bottom = pad), verticalArrangement = Arrangement.spacedBy(if (short) 10.dp else 12.dp)) {
                        if (!short) heading()
                        Box(Modifier.weight(1f, fill = false)) {
                            Column(Modifier.verticalScroll(body), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (short) heading()
                                content()
                            }
                            if (body.maxValue > 0) {
                                // Visible before it is hovered, in the frame's padding, so it never covers the content.
                                androidx.compose.foundation.VerticalScrollbar(androidx.compose.foundation.rememberScrollbarAdapter(body),
                                    Modifier.matchParentSize().wrapContentWidth(Alignment.End).offset(x = pad - 4.dp), style = visibleScrollbarStyle())
                            }
                        }
                        if (body.canScrollForward) {
                            // More lies below: say so under the body (never over it), and let a click move it on. Gone at the end.
                            Row(Modifier.fillMaxWidth().drawBehind { drawLine(Tech.Edge, Offset(0f, 0f), Offset(size.width, 0f), 1f) }
                                .clickable { scope.launch { body.animateScrollTo(body.value + (body.viewportSize * 3 / 4).coerceAtLeast(1)) } }
                                .then(Modifier.testTag(DIALOG_MORE_TAG)).padding(top = 3.dp),
                                horizontalArrangement = Arrangement.End) {
                                Text("MORE BELOW ▾", fontFamily = Tech.Mono, fontSize = 10.sp, lineHeight = 12.sp, letterSpacing = .8.sp, color = Tech.Amber, maxLines = 1)
                            }
                        }
                        if (footer != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = footer)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Tech.Space8, Alignment.End), verticalAlignment = Alignment.CenterVertically, content = actions)
                }
            }
        }
    }
}

/** Test tag of a dialog's "more below" cue, present only while its body can scroll further. */
internal const val DIALOG_MORE_TAG = "dialog-more-below"

/** A tab strip in the Tech language: mono capitals, an amber underline under the chosen tab, a hairline under the rest. */
@Composable fun TechTabs(tabs: List<String>, selected: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val motion = LocalMotion.current
    FlowRow(modifier.fillMaxWidth().drawBehind { drawLine(Tech.Edge, Offset(0f, size.height - .5f), Offset(size.width, size.height - .5f), 1f) },
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        tabs.forEach { title ->
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val focused by interaction.collectIsFocusedAsState()
            val active = title == selected
            val ink by animateColorAsState(when { active -> Tech.Amber; hovered || focused -> Tech.Ink; else -> Tech.Muted }, motion.fade(MotionDur.Quick))
            val bar by animateColorAsState(when { active -> Tech.Amber; hovered -> Tech.Edge; else -> Color.Transparent }, motion.fade(MotionDur.Quick))
            Box(Modifier.heightIn(min = 32.dp).focusRing(focused).hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, role = Role.Tab) { onSelect(title) }
                .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
                .drawBehind { drawRect(bar, Offset(0f, size.height - 2.dp.toPx()), androidx.compose.ui.geometry.Size(size.width, 2.dp.toPx())) }
                .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                Text(title.uppercase(), fontFamily = Tech.Mono, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, letterSpacing = .8.sp, color = ink, maxLines = 1)
            }
        }
    }
}

/** Text field in the Tech language: mono label above, a cut-corner box that turns amber when focused and red with an [error]. */
@Composable fun TechField(value: String, onValue: (String) -> Unit, label: String, modifier: Modifier = Modifier, placeholder: String? = null,
    error: String? = null, hint: String? = null, singleLine: Boolean = true, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val edge = when { error != null -> Tech.Red; focused -> Tech.Amber; else -> Tech.Edge }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label.uppercase(), fontFamily = Tech.Mono, fontSize = 10.sp, letterSpacing = .8.sp, color = Tech.Muted, maxLines = 1)
        Box(Modifier.fillMaxWidth().then(if (singleLine) Modifier.height(32.dp) else Modifier.heightIn(min = 64.dp, max = 140.dp))
            .border(1.dp, edge, Tech.Control).padding(horizontal = 8.dp, vertical = if (singleLine) 0.dp else 7.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
            if (value.isEmpty() && placeholder != null) Text(placeholder, fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Muted.dimmed(.55f), maxLines = 1)
            androidx.compose.foundation.text.BasicTextField(value, onValue, Modifier.fillMaxWidth(), enabled = enabled, singleLine = singleLine,
                textStyle = androidx.compose.ui.text.TextStyle(color = if (enabled) Tech.Ink else Tech.Muted, fontSize = 12.sp, fontFamily = Tech.Mono),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(Tech.Amber), interactionSource = interaction)
        }
        (error ?: hint)?.let { Text(it, fontSize = 11.sp, color = if (error != null) Tech.Red else Tech.Muted) }
    }
}

/**
 * Thin progress bar in the Tech language. With a [fraction] it fills amber smoothly to that point, and while
 * [waiting] is true a soft highlight travels along the filled part only (never past it). Without a [fraction] an
 * amber segment sweeps along the hairline (a still half bar under Reduce motion).
 */
@Composable fun TechProgress(modifier: Modifier = Modifier, fraction: Float? = null, waiting: Boolean = false) {
    // Still (not sweeping) under Reduce motion and while the window is in the background: an endless animation would
    // otherwise keep repainting an unfocused window.
    val reduce = LocalReduceMotion.current || LocalMotion.current.reduced || !LocalWindowActive.current
    if (fraction != null) {
        val smooth = rememberSmoothFraction(fraction)
        val waitSweep = if (waiting && !reduce && clampProgress(fraction) > 0f) {
            rememberInfiniteTransition(label = "progress-wait").animateFloat(
                0f, 1f, infiniteRepeatable(tween(WAITING_SWEEP_MS, easing = LinearEasing)), label = "wait"
            )
        } else null
        Canvas(modifier.fillMaxWidth().height(2.dp)) {
            drawRect(Tech.Edge)
            val fill = size.width * smooth.value
            if (fill > 0f) {
                drawRect(Tech.Motion, size = androidx.compose.ui.geometry.Size(fill, size.height))
                if (waitSweep != null) {
                    val (start, end) = sweepSpan(fill, waitSweep.value)
                    if (end > start) {
                        drawRect(
                            Tech.Ink.copy(alpha = .35f),
                            Offset(start, 0f),
                            androidx.compose.ui.geometry.Size(end - start, size.height),
                        )
                    }
                }
            }
        }
    } else {
        val sweep = if (!reduce) {
            rememberInfiniteTransition(label = "progress").animateFloat(
                0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "sweep"
            )
        } else null
        Canvas(modifier.fillMaxWidth().height(2.dp)) {
            drawRect(Tech.Edge)
            if (sweep == null) {
                drawRect(Tech.Motion.copy(alpha = .7f), size = androidx.compose.ui.geometry.Size(size.width * .5f, size.height))
            } else {
                val (start, end) = sweepSpan(size.width, sweep.value)
                if (end > start) drawRect(Tech.Motion, Offset(start, 0f), androidx.compose.ui.geometry.Size(end - start, size.height))
            }
        }
    }
}

/**
 * "Web UI" toolbar action: opens [url] (a Proxmox web page) in the system browser. Hidden when there is no link
 * (PDM), in browser mode, or when the desktop has no browser; a failed launch says so in the tooltip.
 */
@Composable fun WebUiAction(url: String?) {
    if (url == null || LocalAppHost.current.web) return
    // null: idle. Failed copies the link. Pending means xdg-open is still running and was left alone.
    var outcome by remember(url) { mutableStateOf<BrowserLaunch?>(null) }
    var opening by remember(url) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    HelpTip(when (outcome) {
        BrowserLaunch.Failed -> "No browser opened on this computer, so the link was copied. Paste it into a browser."
        BrowserLaunch.Pending -> "Browser launch still running."
        else -> "Open this page in the Proxmox web interface (it asks for its own login)"
    }) {
        MiniAction(when { opening -> "Opening…"; outcome == BrowserLaunch.Failed -> "Link copied"; else -> "Web UI ↗" }, enabled = !opening) {
            opening = true
            scope.launch {
                val launch = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { openInBrowser(url) }
                if (launch == BrowserLaunch.Failed) runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(url), null) }
                outcome = launch; opening = false
            }
        }
    }
}

/** Small busy mark: three amber squares that light in turn (all lit under Reduce motion). */
@Composable fun TechBusy(modifier: Modifier = Modifier) {
    val reduce = LocalReduceMotion.current || !LocalWindowActive.current
    val step = if (reduce) -1f else rememberInfiniteTransition(label = "busy").animateFloat(0f, 3f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "step").value
    Canvas(modifier.size(18.dp, 6.dp)) {
        val side = size.height
        val gap = (size.width - 3 * side) / 2
        repeat(3) { i -> drawRect(Tech.Motion.copy(alpha = if (step < 0 || step.toInt() == i) 1f else .25f), Offset(i * (side + gap), 0f), androidx.compose.ui.geometry.Size(side, side)) }
    }
}
