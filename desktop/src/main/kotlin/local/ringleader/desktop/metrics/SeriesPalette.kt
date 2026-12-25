package local.ringleader.desktop.metrics

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.TechPalette

/**
 * Categorical and sequential palettes for the metrics charts, independent of [local.ringleader.desktop.Tech.Chart].
 *
 * Hue order is fixed (amber, blue, teal, violet, rose) so each series keeps its own slot across redraws and rankings.
 * Dark, Pitch Black, Light and High Contrast Light pass all five `validate_palette.js` checks; High Contrast Dark keeps
 * >= 7:1 WCAG text contrast against pure black (which puts OKLCH L above dark mode's 0.70 ceiling) while passing the
 * chroma, CVD and normal-vision separation gates.
 */
object SeriesPalette {
    private val dark = listOf(
        Color(0xFFE08200),
        Color(0xFF2F86E8),
        Color(0xFF1A9E86),
        Color(0xFFA566E8),
        Color(0xFFD94F86),
    )

    private val light = listOf(
        Color(0xFFB35C00),
        Color(0xFF135EC4),
        Color(0xFF00856F),
        Color(0xFF743CC2),
        Color(0xFFB0255D),
    )

    private val highContrastDark = listOf(
        Color(0xFFFFB020),
        Color(0xFF61B8FF),
        Color(0xFF2CE0BD),
        Color(0xFFC98AFF),
        Color(0xFFFF6EA8),
    )

    private val highContrastLight = listOf(
        Color(0xFF803B00),
        Color(0xFF004AB3),
        Color(0xFF007559),
        Color(0xFF6121AD),
        Color(0xFF960E48),
    )

    private val darkHeat = listOf(
        Color(0xFF1B1A17),
        Color(0xFF6B3F06),
        Color(0xFFE08200),
        Color(0xFFFFD9A0),
    )

    private val pitchHeat = listOf(
        Color(0xFF14120F),
        Color(0xFF6B3F06),
        Color(0xFFE08200),
        Color(0xFFFFD9A0),
    )

    private val lightHeat = listOf(
        Color(0xFFD5D4CF),
        Color(0xFFE2A85A),
        Color(0xFFC46600),
        Color(0xFF6E2C00),
    )

    private val highContrastDarkHeat = listOf(
        Color(0xFF1C1810),
        Color(0xFF7A4A00),
        Color(0xFFE69100),
        Color(0xFFFFF0A8),
    )

    private val highContrastLightHeat = listOf(
        Color(0xFFF2ECE2),
        Color(0xFFD99226),
        Color(0xFF9C4800),
        Color(0xFF4A1C00),
    )

    /** Number of distinct categorical slots before hues repeat. */
    val size: Int = dark.size

    /** Categorical colour for [slot]; wraps safely for any integer. */
    fun color(slot: Int): Color {
        val set = categoricalFor(Appearance.palette)
        return set[Math.floorMod(slot, set.size)]
    }

    /** Context series colour ("previous period", "host and other"): quiet, never a status tone. */
    val muted: Color
        get() = mutedFor(Appearance.palette)

    /** Single-hue heat colour for [fraction] in 0..1, running from near-panel to bright/deep per theme. */
    fun heat(fraction: Float): Color = sampleRamp(heatRampFor(Appearance.palette), fraction)

    internal fun categoricalFor(palette: TechPalette): List<Color> = when {
        palette.highContrast && palette.light -> highContrastLight
        palette.highContrast -> highContrastDark
        palette.light -> light
        else -> dark
    }

    internal fun mutedFor(palette: TechPalette): Color = when {
        palette.highContrast && palette.light -> Color(0xFF2E2E2E)
        palette.highContrast -> Color(0xFFD9D9D9)
        palette.light -> Color(0xFF5A6268)
        else -> Color(0xFF8B938F)
    }

    internal fun heatRampFor(palette: TechPalette): List<Color> = when {
        palette.highContrast && palette.light -> highContrastLightHeat
        palette.highContrast -> highContrastDarkHeat
        palette.light -> lightHeat
        palette.panel == Color(0xFF000000) -> pitchHeat
        else -> darkHeat
    }

    private fun sampleRamp(stops: List<Color>, fraction: Float): Color {
        val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        val scaled = clamped * (stops.size - 1)
        val lo = scaled.toInt().coerceIn(0, stops.lastIndex - 1)
        return lerp(stops[lo], stops[lo + 1], (scaled - lo).coerceIn(0f, 1f))
    }
}
