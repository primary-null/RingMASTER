package local.ringleader.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThemeAccentsTest {
    @AfterTest fun reset() = Appearance.preview(false)

    private val themes = listOf(DarkPalette, LightPalette, PitchBlackPalette)
    private val highContrast = listOf(HighContrastDarkPalette, HighContrastLightPalette)
    private val sky = Color(0xFF66B5FF)
    private val violet = Color(0xFFB79CFF)

    /** Hues all round, from washed out to full, from black to bright. */
    private val sample: List<Color> = buildList {
        for (hue in 0 until 360 step 10) for (saturation in listOf(0f, .3f, .7f, 1f)) for (value in listOf(0f, .25f, .5f, .75f, 1f)) {
            add(hsvColor(Hsv(hue.toFloat(), saturation, value)))
        }
    }

    private fun everywhere(color: Color) = AccentColors(AccentArea.entries.associateWith { color })

    /** [shown] with every accent token put back to [theme]'s: anything else that moved shows up as a difference. */
    private fun withoutAccentTokens(shown: TechPalette, theme: TechPalette) = shown.copy(amber = theme.amber, onAccent = theme.onAccent,
        amberWash = theme.amberWash, rail = theme.rail, onRail = theme.onRail, chart = theme.chart, motion = theme.motion)

    @Test fun withNoPicksEveryThemeIsAsItWas() {
        (themes + highContrast).forEach { theme ->
            assertEquals(theme, accentPalette(theme, AccentColors()))
            listOf(theme.caution, theme.rail, theme.chart, theme.motion).forEach { assertEquals(theme.amber, it) }
            assertEquals(theme.onAccent, theme.onRail)
            assertEquals(theme.onAccent, theme.onStatus)
        }
        listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack).forEach { mode ->
            Appearance.preview(mode)
            assertEquals(basePalette(mode, false), Appearance.palette)
            assertEquals(Appearance.palette.amber, Tech.Caution)
            assertEquals(Appearance.palette.amber, MetricColors.primary)
        }
    }

    @Test fun theSecondChartSeriesNeverLooksLikeAPickedFirst() {
        listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack).forEach { mode ->
            Appearance.preview(mode)
            val stock = MetricColors.categorical
            (sample + ACCENT_PRESETS.mapNotNull { it.color }).forEach { pick ->
                Appearance.previewAccents(AccentColors(mapOf(AccentArea.Charts to pick)))
                val shown = MetricColors.categorical
                assertTrue(!looksLike(shown[0], shown[1]), "$mode ${hexOf(pick)}: ${shown.map(::hexOf)}")
                assertEquals(shown.size, shown.toSet().size, "$mode ${hexOf(pick)}")
                assertTrue(shown.drop(1).zip(stock.drop(1)).count { (now, was) -> now != was } <= 1)
            }
            Appearance.previewAccents(AccentColors(mapOf(AccentArea.Charts to sky)))
            assertEquals(Appearance.palette.caution, MetricColors.secondary)
        }
    }

    @Test fun warningsStatusGroundsAndTextNeverMove() {
        themes.forEach { theme ->
            sample.filterIndexed { i, _ -> i % 7 == 0 }.forEach { pick ->
                (AccentArea.entries.map { AccentColors(mapOf(it to pick)) } + everywhere(pick)).forEach { accents ->
                    val shown = accentPalette(theme, accents)
                    assertEquals(theme, withoutAccentTokens(shown, theme), "a pick of ${hexOf(pick)} moved a fixed colour")
                    assertEquals(theme.caution, shown.caution)
                    assertEquals(theme.green, shown.green)
                    assertEquals(theme.red, shown.red)
                }
            }
        }
    }

    @Test fun everyPickReadsOnEveryTheme() {
        themes.forEach { theme ->
            sample.forEach { pick ->
                val shown = accentPalette(theme, everywhere(pick))
                listOf(shown.amber, shown.rail, shown.chart, shown.motion).forEach { color ->
                    assertTrue(contrastRatio(color, shown.materialPanel) >= 4.5f, "${hexOf(pick)} on panel")
                    assertTrue(contrastRatio(color, shown.materialRaised) >= 4.5f, "${hexOf(pick)} on raised")
                }
                assertTrue(contrastRatio(shown.amber, shown.amberWash) >= 4.5f, "${hexOf(pick)} on its wash")
                assertTrue(contrastRatio(shown.onAccent, shown.amber) >= 4.5f, "text on ${hexOf(pick)}")
                assertTrue(contrastRatio(shown.onRail, shown.rail) >= 4.5f, "badge text on ${hexOf(pick)}")
            }
        }
    }

    @Test fun aReadablePickIsKeptAndAnUnreadableOneKeepsItsHue() {
        assertEquals(sky, readableAccent(sky, DarkPalette))
        assertEquals(sky, accentPalette(DarkPalette, AccentColors(mapOf(AccentArea.Highlight to sky))).amber)
        val navy = Color(0xFF0000AA)
        val shown = readableAccent(navy, DarkPalette)
        assertNotEquals(navy, shown)
        assertTrue(abs(hsvOf(shown).hue - 240f) <= 2f, hexOf(shown))
        assertNotEquals(sky, readableAccent(sky, LightPalette))
    }

    @Test fun highContrastIgnoresPicks() {
        highContrast.forEach { assertEquals(it, accentPalette(it, everywhere(sky))) }
        Appearance.preview(ThemeMode.HighContrast)
        Appearance.previewAccents(everywhere(sky))
        assertEquals(HighContrastDarkPalette, Appearance.palette)
        Appearance.previewSystemContrast(null)
        Appearance.previewAccents(everywhere(sky))
        assertEquals(Appearance.themePalette, Appearance.palette)
    }

    @Test fun areasFollowTheHighlightUntilGivenTheirOwn() {
        var accents = AccentColors().with(AccentArea.Highlight, sky)
        AccentArea.entries.forEach { assertEquals(sky, accents.effective(it)) }
        accents = accents.with(AccentArea.Charts, violet)
        var shown = accentPalette(DarkPalette, accents)
        assertEquals(violet, shown.chart)
        assertEquals(sky, shown.rail); assertEquals(sky, shown.motion); assertEquals(sky, shown.amber)
        accents = accents.with(AccentArea.Charts, null)
        assertEquals(sky, accentPalette(DarkPalette, accents).chart)
        // Without a highlight, an area with its own colour changes alone.
        shown = accentPalette(DarkPalette, AccentColors().with(AccentArea.Motion, violet))
        assertEquals(violet, shown.motion)
        assertEquals(DarkPalette.amber, shown.amber); assertEquals(DarkPalette.rail, shown.rail); assertEquals(DarkPalette.amberWash, shown.amberWash)
        assertTrue(accents.with(AccentArea.Highlight, null).isDefault)
    }

    @Test fun presetsSetTheHighlightAndClearTheRest() {
        assertEquals(AccentColors(), ACCENT_PRESETS.first().accents)
        ACCENT_PRESETS.drop(1).forEach {
            assertEquals(setOf(AccentArea.Highlight), it.accents.picks.keys)
            assertEquals(it.color, readableAccent(it.color!!, DarkPalette), "${it.name} is drawn as picked on Dark")
            assertNull(statusLikeness(it.color!!).takeIf { like -> like == StatusLikeness.Error }, it.name)
        }
    }

    @Test fun likenessNamesTheStatusColourItResembles() {
        assertEquals(StatusLikeness.Error, statusLikeness(DarkPalette.red))
        assertEquals(StatusLikeness.Caution, statusLikeness(DarkPalette.amber))
        assertEquals(StatusLikeness.Running, statusLikeness(DarkPalette.green))
        assertNull(statusLikeness(sky))
        assertNull(statusLikeness(Color.White))
        assertNull(statusLikeness(Color(0xFF807A74)))
    }

    @Test fun hexAcceptsShortAndLongFormsOnly() {
        listOf("#66B5FF", "66b5ff", "  #66B5FF  ").forEach { assertEquals(sky, parseHex(it), it) }
        assertEquals(Color(0xFFAABBCC), parseHex("#abc"))
        assertEquals(Color(0xFFAABBCC), parseHex("ABC"))
        listOf(null, "", "#", "#12", "#1234", "#12345", "#1234567", "#12345678", "red", "#GGGGGG", "##123456", "0x123456", "#12 456", "１２３")
            .forEach { assertNull(parseHex(it), "$it") }
    }

    @Test fun themeCodeRoundTripsAndRefusesAnythingElse() {
        val accents = AccentColors().with(AccentArea.Highlight, sky).with(AccentArea.Charts, Color(0xFF58C9CD))
        assertEquals("ringmaster-theme:1;highlight=#66B5FF;charts=#58C9CD", ThemeCode.encode(accents))
        assertEquals(accents, ThemeCode.decode(ThemeCode.encode(accents)))
        assertEquals(accents, ThemeCode.decode("  ${ThemeCode.encode(accents)}\n"))
        assertEquals(AccentColors(), ThemeCode.decode(ThemeCode.encode(AccentColors())))
        assertTrue(ThemeCode.encode(everywhere(sky)).length <= ThemeCode.MAX_LENGTH)
        val head = "ringmaster-theme:1"
        listOf(null, "", "hello", "ringmaster-theme:2;highlight=#66B5FF", "$head;", "$head;highlight", "$head;highlight=", "$head;highlight=#FFF",
            "$head;highlight=66B5FF", "$head;Highlight=#66B5FF", "$head;caution=#000000", "$head;highlight=#66B5FF;highlight=#000000",
            "$head;highlight=#66B5FF;DROP", "$head;highlight=#66B5FF\n;charts=#000000", "$head highlight=#66B5FF", head + " ".repeat(ThemeCode.MAX_LENGTH),
            head + ";highlight=#66B5FF".repeat(10_000),
        ).forEach { assertNull(ThemeCode.decode(it), it?.take(80)) }
    }

    @Test fun hsvRoundTripsEveryColour() {
        val steps = (0..255 step 15).toList()
        for (r in steps) for (g in steps) for (b in steps) Color(r, g, b).let { assertEquals(it, hsvColor(hsvOf(it)), hexOf(it)) }
        assertEquals(Color(255, 0, 0), hsvColor(Hsv(360f, 1f, 1f)))
    }

    @Test fun aPreviewIsDrawnAtOnceAndCanBeDropped() {
        Appearance.preview(ThemeMode.Dark)
        Appearance.previewAccents(AccentColors().with(AccentArea.Highlight, sky))
        assertEquals(sky, Appearance.palette.amber)
        assertEquals(sky, ringColors.primary)
        assertEquals(DarkPalette.amber, Tech.Caution)
        assertEquals(AccentColors(), Appearance.accents, "a preview is not a saved pick")
        Appearance.cancelAccentPreview()
        assertEquals(DarkPalette, Appearance.palette)
        Appearance.previewAccents(everywhere(violet))
        Appearance.preview(ThemeMode.Light)
        assertEquals(LightPalette, Appearance.palette)
    }

    // ---- the file -------------------------------------------------------------------------------------------------------

    private fun withHome(block: (Path) -> Unit) {
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("accent-home")
        System.setProperty("user.home", sandbox.toString())
        try { Appearance.preview(false); block(sandbox) } finally { System.setProperty("user.home", home); sandbox.toFile().deleteRecursively() }
    }

    private fun settingsFile() = local.ringleader.core.profileFile().resolveSibling("appearance.properties")
    private fun stored() = Properties().also { p -> Files.newBufferedReader(settingsFile()).use { p.load(it) } }

    /** Reads the file as a start of the app would; [Appearance.load] otherwise runs once. */
    private fun reload() {
        Appearance.preview(false)
        Appearance.javaClass.getDeclaredField("loaded").apply { isAccessible = true }.setBoolean(Appearance, false)
        Appearance.load()
    }

    @Test fun picksAndRecentColoursAreSavedAndReadBack() = withHome {
        val accents = AccentColors().with(AccentArea.Highlight, sky).with(AccentArea.Sidebar, violet)
        Appearance.chooseFollowContrast(false)
        Appearance.chooseAccents(accents)
        Appearance.rememberColor(sky); Appearance.rememberColor(violet); Appearance.rememberColor(sky)
        assertEquals("#66B5FF", stored().getProperty("accent.Highlight"))
        assertEquals("#B79CFF", stored().getProperty("accent.Sidebar"))
        assertNull(stored().getProperty("accent.Charts"))
        reload()
        assertEquals(accents, Appearance.accents)
        assertEquals(listOf(sky, violet), Appearance.recentColors)
        assertEquals(sky, Appearance.palette.amber)
        assertEquals(violet, Appearance.palette.rail)
        Appearance.chooseAccents(AccentColors())
        assertTrue(stored().stringPropertyNames().none { it.startsWith("accent.") })
    }

    @Test fun onlyTheLatestRecentColoursAreKept() = withHome {
        (1..12).forEach { Appearance.rememberColor(Color(it, it, it)) }
        assertEquals(Appearance.MAX_RECENT_COLORS, Appearance.recentColors.size)
        assertEquals(Color(12, 12, 12), Appearance.recentColors.first())
    }

    @Test fun badValuesAreIgnoredWithoutLosingTheRest() = withHome {
        Files.createDirectories(settingsFile().parent)
        Files.writeString(settingsFile(), "schema=1\ntheme=PitchBlack\nfollowContrast=false\naccent.Highlight=blue\naccent.Sidebar=#12\n" +
            "accent.Charts=\\#B79CFF\naccent.Panels=\\#FF0000\naccentRecent=junk,,\\#66B5FF\n")
        reload()
        assertEquals(ThemeMode.PitchBlack, Appearance.theme)
        assertEquals(AccentColors().with(AccentArea.Charts, violet), Appearance.accents)
        assertEquals(listOf(sky), Appearance.recentColors)
        assertEquals(PitchBlackPalette.copy(chart = violet), Appearance.palette)
    }

    @Test fun theWashIsAFaintBlendOfTheAccentIntoThePanel() {
        themes.forEach { theme ->
            val shown = accentPalette(theme, AccentColors().with(AccentArea.Highlight, sky))
            assertEquals(lerp(theme.panel, shown.amber, if (theme.light) .16f else .14f), shown.amberWash)
        }
    }
}
