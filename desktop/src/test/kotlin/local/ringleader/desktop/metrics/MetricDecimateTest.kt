package local.ringleader.desktop.metrics

import local.ringleader.core.metrics.MetricBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricDecimateTest {
    @Test fun decimationPreservesPeaksValleysAndEndpoints() {
        val n = 2000
        val times = DoubleArray(n) { 1000.0 + it }
        val avg = DoubleArray(n) { 10.0 }
        // Narrow 1-sample spike and 1-sample valley well inside single pixel buckets.
        avg[413] = 98.5
        avg[1127] = 0.25
        val band = MetricBand(times, avg)

        val dec = decimateBand(band, from = 1000.0, to = 2999.0, columns = 100)
        assertTrue(dec.size <= 450, "expected <= 4 points per column, got ${dec.size}")
        assertEquals(1000.0, dec.times[0])
        assertEquals(2999.0, dec.times[dec.size - 1])
        val maxSeen = (0 until dec.size).maxOf { dec.avg[it] }
        val minSeen = (0 until dec.size).minOf { dec.avg[it] }
        assertEquals(98.5, maxSeen, 1e-9, "spike must survive decimation")
        assertEquals(0.25, minSeen, 1e-9, "valley must survive decimation")
        // Output timestamps must stay strictly rising.
        for (i in 1 until dec.size) {
            assertTrue(dec.times[i] >= dec.times[i - 1], "timestamps out of order at $i")
        }
    }

    @Test fun decimationPreservesGapsEvenInsideOnePixelColumn() {
        val n = 1000
        val times = DoubleArray(n) { it.toDouble() }
        val avg = DoubleArray(n) { 20.0 }
        // Single-sample gap inside bucket 50 of 100 columns.
        avg[505] = Double.NaN
        // Multi-sample gap later on.
        for (i in 700..720) avg[i] = Double.NaN
        val band = MetricBand(times, avg)

        val dec = decimateBand(band, from = 0.0, to = 999.0, columns = 50)
        val nanIndices = (0 until dec.size).filter { dec.avg[it].isNaN() }
        assertEquals(2, nanIndices.size, "both gaps must survive without merging or bridging")
        assertTrue(dec.avg[nanIndices[0] - 1].isFinite() && dec.avg[nanIndices[0] + 1].isFinite())
        assertTrue(dec.avg[nanIndices[1] - 1].isFinite() && dec.avg[nanIndices[1] + 1].isFinite())

        val spans = findGapSpans(band, 0.0, 999.0)
        assertEquals(2, spans.size)
        assertEquals(GapSpan(504.0, 506.0), spans[0])
        assertEquals(GapSpan(699.0, 721.0), spans[1])
    }

    @Test fun decimationPreservesEnvelopeExtremesAndIsolatedDots() {
        val times = DoubleArray(600) { it.toDouble() }
        val avg = DoubleArray(600) { 30.0 }
        val lo = DoubleArray(600) { 25.0 }
        val hi = DoubleArray(600) { 35.0 }
        hi[203] = 88.0
        lo[204] = 4.0
        // Isolated single sample surrounded by gaps.
        avg[400] = Double.NaN
        avg[401] = 55.0
        avg[402] = Double.NaN
        val dec = decimateBand(MetricBand(times, avg, lo, hi), 0.0, 599.0, columns = 60)

        val envMax = dec.envMax!!
        val envMin = dec.envMin!!
        val maxEnv = (0 until dec.size).filter { envMax[it].isFinite() }.maxOf { envMax[it] }
        val minEnv = (0 until dec.size).filter { envMin[it].isFinite() }.minOf { envMin[it] }
        assertEquals(88.0, maxEnv, 1e-9)
        assertEquals(4.0, minEnv, 1e-9)
        val dotIndex = (0 until dec.size).indexOfFirst { dec.avg[it] == 55.0 }
        assertTrue(dotIndex > 0 && dotIndex < dec.size - 1)
        assertTrue(dec.avg[dotIndex - 1].isNaN() && dec.avg[dotIndex + 1].isNaN())
    }

    @Test fun cursorBinarySearchFindsNearestSample() {
        val times = doubleArrayOf(10.0, 20.0, 35.0, 100.0)
        assertEquals(0, findNearestIndex(times, 0.0))
        assertEquals(0, findNearestIndex(times, 14.9))
        assertEquals(1, findNearestIndex(times, 15.1))
        assertEquals(1, findNearestIndex(times, 20.0))
        assertEquals(2, findNearestIndex(times, 30.0))
        assertEquals(3, findNearestIndex(times, 999.0))
        // Slice bounds respected.
        assertEquals(1, findNearestIndex(times, 0.0, fromIndex = 1, toIndex = 3))
        assertEquals(2, findNearestIndex(times, 999.0, fromIndex = 1, toIndex = 3))
        assertEquals(-1, findNearestIndex(DoubleArray(0), 10.0))
        assertEquals(-1, findNearestIndex(times, Double.NaN))
    }

    @Test fun stackedLayersTreatSingleMissingPartAsAbsentAndSumOthers() {
        val t = doubleArrayOf(0.0, 10.0, 20.0, 30.0)
        val a = MetricBand(t, doubleArrayOf(2.0, Double.NaN, 3.0, Double.NaN))
        val b = MetricBand(t, doubleArrayOf(5.0, 4.0, 1.0, Double.NaN))
        val c = MetricBand(t, doubleArrayOf(1.0, 2.0, Double.NaN, Double.NaN))

        val layers = buildStackedLayers(listOf(a, b, c), from = 0.0, to = 30.0, columns = 100)
        assertEquals(4, layers.size)
        // t=0: a=0..2, b=2..7, c=7..8, total=8
        assertEquals(0.0, layers.layerBottom[0][0])
        assertEquals(2.0, layers.layerTop[0][0])
        assertEquals(2.0, layers.layerBottom[1][0])
        assertEquals(7.0, layers.layerTop[1][0])
        assertEquals(7.0, layers.layerBottom[2][0])
        assertEquals(8.0, layers.layerTop[2][0])
        assertEquals(8.0, layers.total[0])

        // t=10: a is missing -> only a is NaN; b starts at 0..4, c is 4..6, total=6
        assertTrue(layers.layerTop[0][1].isNaN())
        assertEquals(0.0, layers.layerBottom[1][1])
        assertEquals(4.0, layers.layerTop[1][1])
        assertEquals(4.0, layers.layerBottom[2][1])
        assertEquals(6.0, layers.layerTop[2][1])
        assertEquals(6.0, layers.total[1])

        // t=20: c is missing -> total=4
        assertEquals(4.0, layers.total[2])
        assertTrue(layers.layerTop[2][2].isNaN())

        // t=30: all missing -> total is NaN
        assertTrue(layers.total[3].isNaN())

        assertEquals(6.0, stackedTotalAt(listOf(a, b, c), 10.0))
        assertNull(stackedTotalAt(listOf(a, b, c), 30.0))
        assertFalse(layers.total[0].isNaN())
    }

    /** Proxmox stamps the VMs and the containers of one node a second or more apart. */
    @Test fun aStackOfPartsReadAtDifferentMomentsDoesNotJump() {
        val vm = MetricBand(DoubleArray(30) { it * 10.0 }, DoubleArray(30) { 3.0 })
        val container = MetricBand(DoubleArray(30) { it * 10.0 + 2.0 }, DoubleArray(30) { 1.0 })
        val layers = buildStackedLayers(listOf(vm, container), from = 0.0, to = 300.0, columns = 100)
        assertEquals(60, layers.size)
        for (i in 0 until layers.size) assertEquals(4.0, layers.total[i], 1e-9, "at ${layers.times[i]}")
        assertEquals(4.0, stackedTotalAt(listOf(vm, container), 145.0))
    }

    @Test fun aStackDoesNotFillTheGapOfOnePart() {
        val a = MetricBand(doubleArrayOf(0.0, 10.0, 35.0, 60.0, 70.0), doubleArrayOf(3.0, 3.0, Double.NaN, 3.0, 3.0))
        val b = MetricBand(DoubleArray(8) { it * 10.0 + 1 }, DoubleArray(8) { 1.0 })
        val layers = buildStackedLayers(listOf(a, b), from = 0.0, to = 80.0, columns = 100)
        val at = layers.times.toList().indexOf(31.0)
        assertTrue(layers.layerTop[0][at].isNaN())
        assertEquals(1.0, layers.total[at])
        // Its last sample holds for one step and no longer.
        assertEquals(3.0, valueOnLine(a, 80.0))
        assertTrue(valueOnLine(a, 80.5).isNaN())
    }

    @Test fun aShortPeakOfTheStackIsNeverSkipped() {
        val times = DoubleArray(5000) { it * 10.0 }
        val flat = MetricBand(times, DoubleArray(5000) { 1.0 })
        for (at in listOf(1, 1233, 1234, 1235, 1236, 4998)) {
            val spiky = MetricBand(times, DoubleArray(5000) { if (it == at) 9.0 else if (it == at / 2) 0.5 else 2.0 })
            val layers = buildStackedLayers(listOf(flat, spiky), 0.0, times.last(), columns = 100)
            assertEquals(10.0, layers.total.max(), "peak at $at")
            assertEquals(1.5, layers.total.min(), "low before $at")
            assertEquals(10.0, layers.layerTop[1].max(), "the drawn edge reaches it")
            assertTrue(layers.size <= 400, "${layers.size} moments for 100 columns")
            assertEquals(times.last(), layers.times.last())
            val stats = computeBandStats(stackedTotal(listOf(flat, spiky), 0.0, times.last()), 0.0, times.last())
            assertEquals(10.0, stats.max)
            assertEquals(3.0, stats.avg!!, 0.01, "the average is of all moments")
        }
    }

    @Test fun aPointWithoutAKnownRangeStandsForItself() {
        val band = MetricBand(doubleArrayOf(0.0, 10.0), doubleArrayOf(5.0, 6.0), doubleArrayOf(4.0, Double.NaN), doubleArrayOf(7.0, Double.NaN))
        val drawn = decimateBand(band, 0.0, 10.0, columns = 100)
        assertEquals(listOf(4.0, 6.0), drawn.envMin!!.toList())
        assertEquals(listOf(7.0, 6.0), drawn.envMax!!.toList())
    }

    @Test fun anOldValueIsNotShownUnderTheCursorOrAsNow() {
        val band = MetricBand(DoubleArray(10) { it * 10.0 }, DoubleArray(10) { 1.0 })
        assertEquals(1.0, valueAtCursor(band, 98.0, 0.0, 600.0))
        assertNull(valueAtCursor(band, 400.0, 0.0, 600.0))
        assertFalse(outOfDate(band, 200.0))
        assertTrue(outOfDate(band, 400.0))
        // It went silent after 90 seconds; the gap up to now is no news.
        assertTrue(outOfDate(MetricBand(DoubleArray(60) { it * 10.0 }, DoubleArray(60) { if (it < 10) 1.0 else Double.NaN }), 600.0))
    }
}
