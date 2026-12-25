package local.ringleader.desktop.metrics

import androidx.compose.ui.graphics.Color
import local.ringleader.core.metrics.MetricBand
import local.ringleader.desktop.AccentArea
import local.ringleader.desktop.AccentColors
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.DarkPalette
import local.ringleader.desktop.HighContrastDarkPalette
import local.ringleader.desktop.HighContrastLightPalette
import local.ringleader.desktop.LightPalette
import local.ringleader.desktop.PitchBlackPalette
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.contrastRatio
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SeriesPaletteTest {
    @Test fun categoricalPalettesAreDistinctReadableAndIndependentOfCustomChartAccent() {
        val checks = listOf(
            Triple("Dark", DarkPalette, 3.0f),
            Triple("PitchBlack", PitchBlackPalette, 3.0f),
            Triple("Light", LightPalette, 3.0f),
            Triple("HighContrastDark", HighContrastDarkPalette, 7.0f),
            Triple("HighContrastLight", HighContrastLightPalette, 4.5f),
        )
        for ((name, pal, minContrast) in checks) {
            val colors = SeriesPalette.categoricalFor(pal)
            assertEquals(SeriesPalette.size, colors.size, name)
            assertEquals(SeriesPalette.size, colors.distinct().size, "$name must have 5 distinct slots")
            colors.forEachIndexed { idx, c ->
                val cr = contrastRatio(c, pal.panel)
                assertTrue(cr >= minContrast, "$name slot $idx contrast $cr < $minContrast")
            }
            assertTrue(contrastRatio(SeriesPalette.mutedFor(pal), pal.panel) >= 3.0f, "$name muted contrast")
        }

        // Custom Tech.Chart must not alter SeriesPalette.
        Appearance.preview(ThemeMode.Dark)
        val before = SeriesPalette.color(0)
        Appearance.previewAccents(AccentColors(mapOf(AccentArea.Charts to Color(0xFF00FF00))))
        assertEquals(before, SeriesPalette.color(0))
        // Wrapping works for positive and negative slots.
        assertEquals(SeriesPalette.color(0), SeriesPalette.color(SeriesPalette.size))
        assertEquals(SeriesPalette.color(SeriesPalette.size - 1), SeriesPalette.color(-1))
        Appearance.preview(ThemeMode.Dark)
    }

    @Test fun heatScaleIsClampedAndDistinguishesLowFromHigh() {
        for (theme in listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack, ThemeMode.HighContrast)) {
            Appearance.preview(theme)
            val low = SeriesPalette.heat(0f)
            val mid = SeriesPalette.heat(0.5f)
            val high = SeriesPalette.heat(1f)
            assertNotEquals(low, high, "$theme heat endpoints must differ")
            assertNotEquals(low, mid, "$theme heat mid must differ from low")
            assertEquals(low, SeriesPalette.heat(-5f))
            assertEquals(high, SeriesPalette.heat(5f))
            assertEquals(low, SeriesPalette.heat(Float.NaN))
        }
        Appearance.preview(ThemeMode.Dark)
    }

    @Test fun heatGridUsesHighestValuePerSlotAndKeepsMissingAsNaN() {
        val band = MetricBand(
            times = doubleArrayOf(0.0, 5.0, 10.0, 50.0, 90.0),
            avg = doubleArrayOf(10.0, 75.0, 20.0, Double.NaN, 0.0),
        )
        val row = HeatRow("g1", "db", band)
        val grid = computeHeatGrid(listOf(row), from = 0.0, to = 100.0, cols = 5)
        // Slot 0 covers [0, 20): samples 0, 5, 10 -> highest is 75.0.
        assertEquals(75f, grid.at(0, 0), 1e-4f)
        // Slot 2 covers [40, 60): only NaN -> missing (NaN), NOT zero!
        assertTrue(grid.at(0, 2).isNaN(), "missing slot must stay NaN")
        // Slot 4 covers [80, 100]: value 0.0 -> finite zero, visibly distinct from NaN.
        assertEquals(0f, grid.at(0, 4), 1e-4f)
    }

    @Test fun aHeatRowHasNoStripesWhereNothingIsMissing() {
        fun row(times: List<Double>) = HeatRow("a", "a", MetricBand(times.toDoubleArray(), DoubleArray(times.size) { 0.5 }))
        // About as many columns as samples, so some columns have no sample of their own.
        for (cols in listOf(150, 179, 180, 181, 200, 400)) {
            val grid = computeHeatGrid(listOf(row(List(181) { it * 10.0 })), 0.0, 1800.0, cols)
            assertEquals(0, grid.cells.count { it.isNaN() }, "$cols columns")
        }
        // One minute apart, then ten seconds apart, with five minutes missing in the second part.
        val mixed = List(16) { it * 60.0 } + List(91) { 900.0 + it * 10 }.filter { it !in 1201.0..1499.0 }
        val grid = computeHeatGrid(listOf(row(mixed.distinct())), 0.0, 1800.0, 180)
        assertEquals((121..149).toList(), grid.cells.indices.filter { grid.cells[it].isNaN() })
    }
}
