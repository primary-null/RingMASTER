package local.ringleader.desktop

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.Typeface

class AppFontsTest {
    @AfterTest fun reset() = Appearance.preview(false)

    private val bundled = TextFont.entries.mapNotNull { it.file } + CodeFont.entries.mapNotNull { it.file }
    private fun typeface(name: String): Typeface =
        assertNotNull(FontMgr.default.makeFromData(Data.makeFromBytes(assertNotNull(AppFonts.bytes(name), "$name is missing"))), name)

    @Test fun everyWeightShipsAndIsWhatItsNameSays() {
        for (file in bundled) {
            val normal = AppFonts.filesFor(file, FontThickness.Normal)
            val light = AppFonts.filesFor(file, FontThickness.Light)
            for ((asked, name) in normal) assertEquals(asked.weight, typeface(name).fontStyle.weight, name)
            for ((asked, name) in light) {
                val drawn = typeface(name).fontStyle.weight
                assertEquals(asked.weight - 100, drawn, "$name: one step lighter, never two, or the renderer thickens it again")
            }
        }
    }

    @Test fun labelFontsAreEquallyWide() {
        val text = "iIlL1mMwW0.:/%_-┌─│█├┼═║▀░"
        for (file in CodeFont.entries.mapNotNull { it.file }) for (t in FontThickness.entries) for (name in AppFonts.filesFor(file, t).values) {
            val font = Font(typeface(name), 100f)
            val glyphs = font.getStringGlyphs(text)
            assertTrue(glyphs.none { it.toInt() == 0 }, "$name lacks a character of $text")
            assertEquals(1, font.getWidths(glyphs).map { Math.round(it) }.distinct().size, name)
        }
    }

    @Test fun everyFontCarriesItsLicence() {
        for (name in listOf("Inter", "Roboto", "Manrope", "JetBrainsMono", "FiraCode", "IBMPlex"))
            assertTrue(AppFonts.bytes("$name-OFL.txt")?.decodeToString().orEmpty().contains("SIL OPEN FONT LICENSE"), name)
    }

    @Test fun theSystemFontsStayTheDefault() {
        Appearance.preview(false)
        assertSame<FontFamily>(FontFamily.Default, Tech.Sans)
        assertSame<FontFamily>(FontFamily.Monospace, Tech.Mono)
        assertEquals(FontFamily.Default, ringTypography.bodyLarge.fontFamily)
    }

    @Test fun aPickedFontReachesLabelsAndPlainText() {
        Appearance.preview(false)
        val system = ringTypography
        withHome {
            Appearance.chooseFonts(FontChoice(TextFont.Inter, CodeFont.JetBrainsMono, FontThickness.Light))
            assertEquals(AppFonts.code(CodeFont.JetBrainsMono, FontThickness.Light), Tech.Mono)
            assertEquals(AppFonts.text(TextFont.Inter, FontThickness.Light), ringTypography.bodyLarge.fontFamily)
            assertEquals(system.bodyLarge.fontSize, ringTypography.bodyLarge.fontSize)
            assertSame(Tech.Mono, Tech.Mono, "the family is made once, not for every text")
        }
        val asked = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
        assertEquals(asked, AppFonts.filesFor("Inter", FontThickness.Light).keys.toList())
    }

    @Test fun theChoiceIsSavedAndAnUnknownOneFallsBack() = withHome {
        val choice = FontChoice(TextFont.PlexSans, CodeFont.PlexMono, FontThickness.Light)
        Appearance.chooseFonts(choice)
        reload()
        assertEquals(choice, Appearance.fonts)
        val file = local.ringleader.core.profileFile().resolveSibling("appearance.properties")
        val stored = Properties().also { p -> Files.newBufferedReader(file).use { p.load(it) } }
        stored.setProperty("font.text", "FromTheFuture")
        Files.newBufferedWriter(file).use { stored.store(it, null) }
        reload()
        assertEquals(choice.copy(text = TextFont.System), Appearance.fonts)
    }

    private fun reload() {
        Appearance.preview(false)
        Appearance.javaClass.getDeclaredField("loaded").apply { isAccessible = true }.setBoolean(Appearance, false)
        Appearance.load()
    }

    private fun withHome(block: () -> Unit) {
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("font-home")
        System.setProperty("user.home", sandbox.toString())
        try { block() } finally { System.setProperty("user.home", home); sandbox.toFile().deleteRecursively() }
    }
}
