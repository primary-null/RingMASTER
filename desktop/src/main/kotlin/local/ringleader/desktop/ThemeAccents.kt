package local.ringleader.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The accent engine: the few places a person may recolour, and the pure functions that apply their picks to a theme's
 * palette. Grounds, panels, edges, text, green, red and the caution amber are the theme's own and are never touched.
 */

/**
 * One place that can have its own colour. [paint] writes a readable colour into the palette and [shown] reads what the
 * place is drawn with now. Adding or removing a place is one entry here plus its palette token.
 */
enum class AccentArea(
    val label: String,
    val description: String,
    internal val shown: (TechPalette) -> Color,
    internal val paint: (TechPalette, Color) -> TechPalette,
) {
    Highlight("Highlight", "Selected items and tabs, main buttons, switches, sliders and focus rings.", { it.amber },
        { p, c -> p.copy(amber = c, onAccent = textOn(c), amberWash = washOf(p, c)) }),
    Sidebar("Sidebar", "The open page's mark and icon, count badges and the focus outline.", { it.rail },
        { p, c -> p.copy(rail = c, onRail = textOn(c)) }),
    Charts("Charts", "The first series in charts and live lines. Other series keep their colours.", { it.chart }, { p, c -> p.copy(chart = c) }),
    Motion("Motion", "Scan sweeps, progress bars and loading pulses.", { it.motion }, { p, c -> p.copy(motion = c) }),
}

/** The picked colours, as picked: readability is applied per theme when drawing. An area without one follows [AccentArea.Highlight]. */
data class AccentColors(val picks: Map<AccentArea, Color> = emptyMap()) {
    val isDefault: Boolean get() = picks.isEmpty()
    operator fun get(area: AccentArea): Color? = picks[area]
    /** The colour [area] is drawn from: its own, else the highlight's, else none (the theme's amber). */
    fun effective(area: AccentArea): Color? = picks[area] ?: picks[AccentArea.Highlight]
    /** A copy with [color] for [area]; null lets the area follow the highlight again (for the highlight: the theme's amber). */
    fun with(area: AccentArea, color: Color?): AccentColors = AccentColors(if (color == null) picks - area else picks + (area to color.opaqueRgb()))
}

/** A ready-made look: it sets the highlight and every other area follows. A null [color] is the theme's own amber. */
data class AccentPreset(val name: String, val color: Color?) {
    val accents: AccentColors get() = color?.let { AccentColors(mapOf(AccentArea.Highlight to it)) } ?: AccentColors()
}

val ACCENT_PRESETS: List<AccentPreset> = listOf(
    AccentPreset("RingMASTER amber", null),
    AccentPreset("Sky", Color(0xFF66B5FF)),
    AccentPreset("Teal", Color(0xFF3FD0C9)),
    AccentPreset("Violet", Color(0xFFB79CFF)),
    AccentPreset("Rose", Color(0xFFFF8FC0)),
    AccentPreset("Lime", Color(0xFFB8E04A)),
    AccentPreset("Copper", Color(0xFFC9907A)),
    AccentPreset("Ice", Color(0xFFBFE6F7)),
)

/** The least contrast a picked colour keeps against a panel and a raised surface (WCAG AA for text). */
internal const val ACCENT_CONTRAST = 4.5f
private const val WASH_DARK = .14f
private const val WASH_LIGHT = .16f
private const val LIGHTNESS_STEPS = 512

/** The faint fill behind a selected item: the accent blended into the panel. */
private fun washOf(theme: TechPalette, accent: Color): Color = lerp(theme.panel, accent, if (theme.light) WASH_LIGHT else WASH_DARK)

/** [base] with [accents] applied. High contrast ignores custom colours entirely, and no picks leave the palette as it is. */
internal fun accentPalette(base: TechPalette, accents: AccentColors): TechPalette {
    if (base.highContrast || accents.isDefault) return base
    return AccentArea.entries.fold(base) { palette, area ->
        accents.effective(area)?.let { area.paint(palette, readableAccent(it, base)) } ?: palette
    }
}

/** Black or white, whichever reads better on [fill]; one of the two always reaches 4.5:1. */
internal fun textOn(fill: Color): Color = if (contrastRatio(Color.Black, fill) >= contrastRatio(Color.White, fill)) Color.Black else Color.White

/**
 * [pick] as [theme] can show it: the same hue and saturation, with the lightness moved by the smallest step that gives
 * 4.5:1 on the panel, on the raised surface and on its own selection wash. A pick that already reads is returned unchanged.
 */
internal fun readableAccent(pick: Color, theme: TechPalette): Color {
    fun reads(c: Color) = listOf(theme.materialPanel, theme.materialRaised, washOf(theme, c)).all { contrastRatio(c, it) >= ACCENT_CONTRAST }
    val exact = pick.opaqueRgb()
    if (reads(exact)) return exact
    val (hue, saturation, lightness) = hslOf(exact)
    // Away from the ground first: lighter on a dark theme, darker on a light one.
    val directions = if (theme.light) floatArrayOf(-1f, 1f) else floatArrayOf(1f, -1f)
    for (step in 1..LIGHTNESS_STEPS) for (direction in directions) {
        val next = lightness + direction * step / LIGHTNESS_STEPS
        if (next !in 0f..1f) continue
        val candidate = hslColor(hue, saturation, next)
        if (reads(candidate)) return candidate
    }
    return if (theme.light) Color.Black else Color.White
}

private const val ALIKE_DEGREES = 25f

/** Whether two chart lines in [a] and [b] would be taken for one colour: the same hue family, and neither of them grey. */
internal fun looksLike(a: Color, b: Color): Boolean {
    val one = hsvOf(a); val two = hsvOf(b)
    val apart = abs(one.hue - two.hue).let { minOf(it, 360f - it) }
    return one.saturation > .1f && two.saturation > .1f && apart < ALIKE_DEGREES
}

/** The status colour a pick could be mistaken for. */
enum class StatusLikeness(val note: String) {
    Error("Looks like the red used for errors."),
    Caution("Looks like the amber used for warnings."),
    Running("Looks like the green used for running."),
}

/** By hue family, for colours strong enough to read as one: red, amber or green. Never blocks a pick. */
internal fun statusLikeness(pick: Color): StatusLikeness? {
    val hsv = hsvOf(pick)
    if (hsv.saturation < .45f || hsv.value < .35f) return null
    return when {
        hsv.hue >= 345f || hsv.hue < 14f -> StatusLikeness.Error
        hsv.hue <= 50f -> StatusLikeness.Caution
        hsv.hue in 95f..165f -> StatusLikeness.Running
        else -> null
    }
}

// ---- colour models ----------------------------------------------------------------------------------------------------

/** Hue 0..360, saturation and value 0..1. */
data class Hsv(val hue: Float, val saturation: Float, val value: Float)

private fun channel(v: Float): Int = (v * 255f).roundToInt().coerceIn(0, 255)

/** The same colour, opaque and on whole 8-bit steps, so a saved hex gives back exactly what was drawn. */
internal fun Color.opaqueRgb(): Color = Color(channel(red), channel(green), channel(blue))

private fun hueOf(r: Float, g: Float, b: Float, max: Float, delta: Float): Float {
    if (delta == 0f) return 0f
    val sector = when (max) { r -> (g - b) / delta; g -> (b - r) / delta + 2f; else -> (r - g) / delta + 4f }
    return (sector * 60f + 360f) % 360f
}

/** Chroma [c] at [hue], before the lightness offset [m] is added. */
private fun fromChroma(hue: Float, c: Float, m: Float): Color {
    val h = ((hue % 360f) + 360f) % 360f / 60f
    val x = c * (1f - abs(h % 2f - 1f))
    val (r, g, b) = when (h.toInt()) {
        0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x); 3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
    }
    return Color(channel(r + m), channel(g + m), channel(b + m))
}

internal fun hsvOf(color: Color): Hsv {
    val r = color.red; val g = color.green; val b = color.blue
    val max = maxOf(r, g, b); val delta = max - minOf(r, g, b)
    return Hsv(hueOf(r, g, b, max, delta), if (max == 0f) 0f else delta / max, max)
}

internal fun hsvColor(hsv: Hsv): Color {
    val c = hsv.value * hsv.saturation
    return fromChroma(hsv.hue, c, hsv.value - c)
}

private fun hslOf(color: Color): Triple<Float, Float, Float> {
    val r = color.red; val g = color.green; val b = color.blue
    val max = maxOf(r, g, b); val min = minOf(r, g, b); val delta = max - min
    val lightness = (max + min) / 2f
    val saturation = if (delta == 0f) 0f else delta / (1f - abs(2f * lightness - 1f))
    return Triple(hueOf(r, g, b, max, delta), saturation.coerceIn(0f, 1f), lightness)
}

private fun hslColor(hue: Float, saturation: Float, lightness: Float): Color {
    val c = (1f - abs(2f * lightness - 1f)) * saturation
    return fromChroma(hue, c, lightness - c / 2f)
}

// ---- text forms -------------------------------------------------------------------------------------------------------

/** `#RRGGBB`. */
internal fun hexOf(color: Color): String = String.format(Locale.ROOT, "#%02X%02X%02X", channel(color.red), channel(color.green), channel(color.blue))

private val HEX = Regex("#?([0-9A-Fa-f]{3}|[0-9A-Fa-f]{6})")

/** `#RGB` or `#RRGGBB`, with or without the `#`; null for anything else. */
internal fun parseHex(text: String?): Color? {
    val digits = HEX.matchEntire(text?.trim().orEmpty())?.groupValues?.get(1) ?: return null
    val full = if (digits.length == 3) digits.map { "$it$it" }.joinToString("") else digits
    return Color(full.substring(0, 2).toInt(16), full.substring(2, 4).toInt(16), full.substring(4, 6).toInt(16))
}

/** The text that shares a look, such as `ringmaster-theme:1;highlight=#66B5FF;charts=#58C9CD`. */
internal object ThemeCode {
    private const val HEADER = "ringmaster-theme:1"
    /** Longer than any code this version can write; a longer text is not read at all. */
    const val MAX_LENGTH = 200
    private val PAIR = Regex("([a-z]+)=(#[0-9A-Fa-f]{6})")

    fun encode(accents: AccentColors): String = HEADER + AccentArea.entries.mapNotNull { area ->
        accents[area]?.let { ";${area.name.lowercase(Locale.ROOT)}=${hexOf(it)}" }
    }.joinToString("")

    /** Strict: the header, then each known area at most once. Null for anything else; surrounding space is allowed. */
    fun decode(text: String?): AccentColors? {
        val code = text?.takeIf { it.length <= MAX_LENGTH }?.trim() ?: return null
        val parts = code.split(';')
        if (parts.first() != HEADER) return null
        val picks = LinkedHashMap<AccentArea, Color>()
        for (part in parts.drop(1)) {
            val (name, hex) = PAIR.matchEntire(part)?.destructured ?: return null
            val area = AccentArea.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == name } ?: return null
            if (picks.put(area, parseHex(hex) ?: return null) != null) return null
        }
        return AccentColors(picks)
    }
}
