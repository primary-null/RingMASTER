package local.ringleader.desktop.metrics

import androidx.compose.ui.graphics.Color
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricFormatTest {
    @Test fun formatsEveryMetricUnitAndKeepsMirroredValuesPositive() {
        assertEquals("—", formatMetric(null, MetricUnit.Fraction))
        assertEquals("—", formatMetric(Double.NaN, MetricUnit.Bytes))
        assertEquals("—", formatMetric(Double.POSITIVE_INFINITY, MetricUnit.Milliseconds))

        assertEquals("0%", formatMetric(0.0, MetricUnit.Fraction))
        assertEquals("2.4%", formatMetric(0.024, MetricUnit.Fraction))
        assertEquals("29%", formatMetric(0.29, MetricUnit.Fraction))
        assertEquals("100%", formatMetric(1.0, MetricUnit.Fraction))

        assertEquals("2.4%", formatMetric(2.4, MetricUnit.Percent))
        assertEquals("38%", formatMetric(38.0, MetricUnit.Percent))

        assertEquals("512 B", formatMetric(512.0, MetricUnit.Bytes))
        assertEquals("11.1 GiB", formatMetric(11.1 * 1073741824.0, MetricUnit.Bytes))
        assertEquals("104 MiB/s", formatMetric(104.0 * 1048576.0, MetricUnit.BytesPerSecond))
        assertEquals("4.1 MiB/s", formatMetric(4.1 * 1048576.0, MetricUnit.BytesPerSecond))
        // Mirrored negative rates are always written as positive.
        assertEquals("12 MiB/s", formatMetric(-12.0 * 1048576.0, MetricUnit.BytesPerSecond))

        assertEquals("0/s", formatMetric(0.0, MetricUnit.OpsPerSecond))
        assertEquals("310/s", formatMetric(310.0, MetricUnit.OpsPerSecond))
        assertEquals("1.5k/s", formatMetric(1500.0, MetricUnit.OpsPerSecond))

        // Milliseconds: one decimal under 10, whole above.
        assertEquals("0.9 ms", formatMetric(0.9, MetricUnit.Milliseconds))
        assertEquals("9.4 ms", formatMetric(9.4, MetricUnit.Milliseconds))
        assertEquals("17 ms", formatMetric(17.0, MetricUnit.Milliseconds))

        assertEquals("5.20", formatMetric(5.2, MetricUnit.Load))
        assertEquals("16.4", formatMetric(16.4, MetricUnit.Load))

        assertEquals("4.4", formatMetric(4.4, MetricUnit.Cores))
    }

    @Test fun axisUsesOneUnitAndPositiveMirroredLabels() {
        val bytes = metricAxis(MetricUnit.Bytes, peak = 16.0 * 1073741824.0)
        assertTrue(bytes.ticks.all { bytes.label(it).endsWith("GiB") }, "${bytes.ticks.map(bytes::label)}")

        val mirrored = metricAxis(MetricUnit.BytesPerSecond, peak = 100.0 * 1048576.0, mirrored = true)
        assertTrue(mirrored.bottom < 0.0 && mirrored.top > 0.0)
        assertEquals(-mirrored.top, mirrored.bottom)
        assertTrue(mirrored.ticks.none { mirrored.label(it).startsWith("-") }, "mirrored labels must be positive")
        assertTrue(mirrored.ticks.all { mirrored.label(it).endsWith("MiB/s") })

        val ms = metricAxis(MetricUnit.Milliseconds, peak = 6.0)
        assertTrue(ms.ticks.all { ms.label(it).endsWith(" ms") })
    }

    @Test fun weightedAverageUsesTimeNotSampleCount() {
        // 10 samples at 60 s spacing (value 10.0), then 6 samples at 10 s spacing (value 70.0).
        val times = DoubleArray(16) { i -> if (i < 10) i * 60.0 else 600.0 + (i - 10) * 10.0 }
        val avg = DoubleArray(16) { i -> if (i < 10) 10.0 else 70.0 }
        val stretches = listOf(
            MetricStretch(0.0, 540.0, 60.0, MetricSource.Archive),
            MetricStretch(600.0, 650.0, 10.0, MetricSource.Export),
        )
        val withStretches = computeBandStats(MetricBand(times, avg, stretches = stretches), 0.0, 650.0)
        val expectedStretchAvg = (600.0 * 10.0 + 60.0 * 70.0) / 660.0
        assertEquals(expectedStretchAvg, withStretches.avg!!, 1e-6)

        // Without stretches, trapezoidal integration still weights by time rather than sample count (32.5).
        val withoutStretches = computeBandStats(MetricBand(times, avg), 0.0, 650.0)
        assertTrue(withoutStretches.avg!! < 20.0, "trapezoidal weighted avg should be near 17, got ${withoutStretches.avg}")
        assertEquals(70.0, withoutStretches.latest)
    }

    @Test fun minAndMaxComeFromBandMinMaxAndSkipGaps() {
        val band = MetricBand(
            times = doubleArrayOf(0.0, 10.0, 20.0, 30.0),
            avg = doubleArrayOf(20.0, Double.NaN, 40.0, 30.0),
            min = doubleArrayOf(5.0, Double.NaN, 35.0, 25.0),
            max = doubleArrayOf(22.0, Double.NaN, 95.0, 32.0),
        )
        val st = computeBandStats(band, 0.0, 30.0)
        assertEquals(30.0, st.latest)
        assertEquals(5.0, st.min)
        assertEquals(95.0, st.max)
        assertEquals(35.0, st.avg!!, 1e-6)

        val empty = computeBandStats(MetricBand(doubleArrayOf(0.0, 10.0), doubleArrayOf(Double.NaN, Double.NaN)), 0.0, 10.0)
        assertNull(empty.latest)
        assertNull(empty.min)
        assertNull(empty.avg)
        assertNull(empty.max)
    }

    @Test fun isolateAndToggleHideFollowClickRules() {
        val ids = listOf("a", "b", "c")
        // Click isolates one.
        val onlyB = isolateSeries(ids, emptySet(), "b")
        assertEquals(setOf("a", "c"), onlyB)
        // Clicking the isolated series again restores all.
        assertEquals(emptySet(), isolateSeries(ids, onlyB, "b"))
        // Clicking a different series switches isolation to it.
        assertEquals(setOf("a", "b"), isolateSeries(ids, onlyB, "c"))
        // Ctrl+click toggles one without touching others.
        val hidA = toggleSeriesHidden(emptySet(), "a")
        assertEquals(setOf("a"), hidA)
        val hidAC = toggleSeriesHidden(hidA, "c")
        assertEquals(setOf("a", "c"), hidAC)
        assertEquals(setOf("c"), toggleSeriesHidden(hidAC, "a"))
    }

    @Test fun tooltipSortsDescendingAndMarksClosestLineBold() {
        val t = doubleArrayOf(0.0, 10.0)
        val s1 = ChartSeries("s1", "Low", Color.Red, MetricBand(t, doubleArrayOf(10.0, 10.0)))
        val s2 = ChartSeries("s2", "High", Color.Blue, MetricBand(t, doubleArrayOf(80.0, 80.0)))
        val s3 = ChartSeries("s3", "Mid", Color.Green, MetricBand(t, doubleArrayOf(45.0, 45.0)))
        val geom = PlotGeometry(left = 40f, width = 200f, height = 100f, inset = 0f, bottom = 0.0, top = 100.0, from = 0.0, to = 10.0)
        // Pointer near value 45 -> y = 55f
        val (entries, total) = buildTooltipEntries(listOf(s1, s2, s3), ChartShape.Lines, MetricUnit.Percent, 10.0, 0.0, 10.0, geom, pointerY = 54f)
        assertEquals(listOf("s2", "s3", "s1"), entries.map { it.id })
        assertTrue(entries.first { it.id == "s3" }.closest)
        assertTrue(entries.filter { it.id != "s3" }.none { it.closest })
        assertNull(total)

        val (_, stackedTotal) = buildTooltipEntries(listOf(s1, s2, s3), ChartShape.Stacked, MetricUnit.Percent, 10.0, 0.0, 10.0, geom, pointerY = 50f)
        assertEquals(135.0, stackedTotal!!, 1e-6)
    }
}
