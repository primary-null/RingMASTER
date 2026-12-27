package local.ringleader.desktop

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font

/*
 * The fonts of Settings > Appearance > Fonts. Each comes with the app in five weights (resources/fonts), so it looks the
 * same on every computer; "System" leaves the choice to the operating system, as RingMASTER always did.
 */

/** Names, headings and sentences. [file] is the start of the file names in resources/fonts; null is the system's font. */
enum class TextFont(val label: String, val file: String?) {
    System("System", null), Inter("Inter", "Inter"), PlexSans("IBM Plex Sans", "IBMPlexSans"), Roboto("Roboto", "Roboto"), Manrope("Manrope", "Manrope")
}

/** Labels, buttons, numbers and terminals: every character is equally wide. */
enum class CodeFont(val label: String, val file: String?) {
    System("System", null), JetBrainsMono("JetBrains Mono", "JetBrainsMono"), PlexMono("IBM Plex Mono", "IBMPlexMono"), FiraCode("Fira Code", "FiraCode")
}

/** How heavy the bundled fonts are drawn. [Light] takes every text one weight down. */
enum class FontThickness(val label: String) { Normal("Normal"), Light("Light") }

/** The person's choice, as kept in the appearance settings. */
data class FontChoice(val text: TextFont = TextFont.System, val code: CodeFont = CodeFont.System, val thickness: FontThickness = FontThickness.Normal) {
    /** The system's fonts keep their own weights, so the thickness needs at least one bundled font. */
    val thicknessApplies: Boolean get() = text.file != null || code.file != null
}

internal object AppFonts {
    /** Lightest first. One step down keeps the bold close enough to its request that the renderer does not thicken it itself. */
    private val files = listOf("Light", "Regular", "Medium", "SemiBold", "Bold")
    private val weights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
    private val families = java.util.concurrent.ConcurrentHashMap<Pair<String, FontThickness>, FontFamily>()
    private val typographies = java.util.concurrent.ConcurrentHashMap<FontFamily, Typography>()

    /** The file drawn for each weight a screen can ask for. */
    fun filesFor(file: String, thickness: FontThickness): Map<FontWeight, String> =
        weights.withIndex().associate { (i, weight) -> weight to "$file-${files[if (thickness == FontThickness.Light) i else i + 1]}.ttf" }

    fun bytes(name: String): ByteArray? = AppFonts::class.java.getResourceAsStream("/fonts/$name")?.use { it.readBytes() }

    /** [system] when no font was chosen, or when its files cannot be read. */
    private fun family(file: String?, thickness: FontThickness, system: FontFamily): FontFamily {
        if (file == null) return system
        return families.getOrPut(file to thickness) {
            FontFamily(filesFor(file, thickness).map { (weight, name) ->
                Font("$name@${weight.weight}", bytes(name) ?: return system, weight, FontStyle.Normal)
            })
        }
    }

    fun text(font: TextFont, thickness: FontThickness): FontFamily = family(font.file, thickness, FontFamily.Default)
    fun code(font: CodeFont, thickness: FontThickness): FontFamily = family(font.file, thickness, FontFamily.Monospace)

    /** Material's text styles in [family]; texts that name no font take it from here. */
    fun typography(family: FontFamily): Typography = typographies.getOrPut(family) {
        Typography().run {
            fun TextStyle.own() = copy(fontFamily = family)
            copy(
                displayLarge = displayLarge.own(), displayMedium = displayMedium.own(), displaySmall = displaySmall.own(),
                headlineLarge = headlineLarge.own(), headlineMedium = headlineMedium.own(), headlineSmall = headlineSmall.own(),
                titleLarge = titleLarge.own(), titleMedium = titleMedium.own(), titleSmall = titleSmall.own(),
                bodyLarge = bodyLarge.own(), bodyMedium = bodyMedium.own(), bodySmall = bodySmall.own(),
                labelLarge = labelLarge.own(), labelMedium = labelMedium.own(), labelSmall = labelSmall.own(),
            )
        }
    }
}

/** The text styles of the chosen text font, for every [androidx.compose.material3.MaterialTheme] of the app. */
val ringTypography: Typography get() = AppFonts.typography(Tech.Sans)
