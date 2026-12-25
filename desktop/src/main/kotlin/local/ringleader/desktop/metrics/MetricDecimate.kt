package local.ringleader.desktop.metrics

import local.ringleader.core.metrics.MetricBand
import kotlin.math.abs

/**
 * Primitive-array decimation output ready for cached path construction.
 *
 * `Double.NaN` in [avg] marks a gap that breaks strokes, fills and envelopes.
 */
class DecimatedBand(
    val times: DoubleArray,
    val avg: DoubleArray,
    val envMin: DoubleArray?,
    val envMax: DoubleArray?,
    val size: Int,
)

/** A time span inside the visible plot where data is missing. */
data class GapSpan(val from: Double, val to: Double)

/** First index in sorted [times] with `times[i] >= target`, or `times.size`. */
fun lowerBound(times: DoubleArray, target: Double): Int {
    var lo = 0
    var hi = times.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (times[mid] < target) lo = mid + 1 else hi = mid
    }
    return lo
}

/** First index in sorted [times] with `times[i] > target`, or `times.size`. */
fun upperBound(times: DoubleArray, target: Double): Int {
    var lo = 0
    var hi = times.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (times[mid] <= target) lo = mid + 1 else hi = mid
    }
    return lo
}

/**
 * Binary search for the sample closest to [target] inside `[fromIndex, toIndex)`.
 * Returns `-1` when the slice is empty.
 */
fun findNearestIndex(
    times: DoubleArray,
    target: Double,
    fromIndex: Int = 0,
    toIndex: Int = times.size,
): Int {
    val loBound = fromIndex.coerceIn(0, times.size)
    val hiBound = toIndex.coerceIn(loBound, times.size)
    if (loBound >= hiBound || !target.isFinite()) return -1
    var lo = loBound
    var hi = hiBound
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (times[mid] < target) lo = mid + 1 else hi = mid
    }
    if (lo == loBound) return loBound
    if (lo == hiBound) return hiBound - 1
    val before = lo - 1
    return if (abs(times[before] - target) <= abs(times[lo] - target)) before else lo
}

/**
 * Decimates [band] over `[from, to]` into at most 4 points per pixel column (first, min, max, last).
 *
 * Gaps (`Double.NaN`) are never bridged: every gap flushes the current bucket and emits a NaN separator so
 * line breaks, isolated dots and shaded gap spans survive at any zoom level. Zero per-point object allocation.
 */
fun decimateBand(
    band: MetricBand,
    from: Double,
    to: Double,
    columns: Int,
): DecimatedBand {
    val hasEnv = band.min != null && band.max != null
    if (band.size == 0 || columns <= 0 || !from.isFinite() || !to.isFinite() || to <= from) {
        return DecimatedBand(DoubleArray(0), DoubleArray(0), if (hasEnv) DoubleArray(0) else null, if (hasEnv) DoubleArray(0) else null, 0)
    }
    val start = lowerBound(band.times, from)
    val end = upperBound(band.times, to)
    val visible = end - start
    if (visible <= 0) {
        return DecimatedBand(DoubleArray(0), DoubleArray(0), if (hasEnv) DoubleArray(0) else null, if (hasEnv) DoubleArray(0) else null, 0)
    }

    // When the slice already fits within two points per column, keep every sample verbatim.
    if (visible <= columns * 2) {
        val outT = DoubleArray(visible)
        val outV = DoubleArray(visible)
        val outLo = if (hasEnv) DoubleArray(visible) else null
        val outHi = if (hasEnv) DoubleArray(visible) else null
        for (k in 0 until visible) {
            val idx = start + k
            outT[k] = band.times[idx]
            outV[k] = band.avg[idx]
            if (hasEnv) {
                // A point without a known range stands for itself: one NaN would make the whole range invalid.
                outLo!![k] = band.min!![idx].takeIf { it.isFinite() } ?: band.avg[idx]
                outHi!![k] = band.max!![idx].takeIf { it.isFinite() } ?: band.avg[idx]
            }
        }
        return DecimatedBand(outT, outV, outLo, outHi, visible)
    }

    val span = to - from
    var cap = minOf(visible, columns * 4 + 16).coerceAtLeast(16)
    var outT = DoubleArray(cap)
    var outV = DoubleArray(cap)
    var outLo = if (hasEnv) DoubleArray(cap) else null
    var outHi = if (hasEnv) DoubleArray(cap) else null
    var count = 0

    fun ensure(needed: Int) {
        if (count + needed <= cap) return
        cap = maxOf(cap * 2, count + needed)
        outT = outT.copyOf(cap)
        outV = outV.copyOf(cap)
        if (hasEnv) {
            outLo = outLo!!.copyOf(cap)
            outHi = outHi!!.copyOf(cap)
        }
    }

    fun emit(t: Double, v: Double, lo: Double, hi: Double) {
        ensure(1)
        outT[count] = t
        outV[count] = v
        if (hasEnv) {
            outLo!![count] = lo
            outHi!![count] = hi
        }
        count++
    }

    var activeCol = -1
    var firstIdx = -1
    var lastIdx = -1
    var minIdx = -1
    var maxIdx = -1
    var minAvg = Double.POSITIVE_INFINITY
    var maxAvg = Double.NEGATIVE_INFINITY
    var bucketLo = Double.POSITIVE_INFINITY
    var bucketHi = Double.NEGATIVE_INFINITY
    var lastWasGap = false

    fun emitIndex(idx: Int) {
        val v = band.avg[idx]
        val lo = if (hasEnv) band.min!![idx].takeIf { it.isFinite() } ?: v else v
        val hi = if (hasEnv) band.max!![idx].takeIf { it.isFinite() } ?: v else v
        val eLo = if (idx == minIdx && bucketLo.isFinite()) minOf(lo, bucketLo) else lo
        val eHi = if (idx == maxIdx && bucketHi.isFinite()) maxOf(hi, bucketHi) else hi
        emit(band.times[idx], v, eLo, eHi)
    }

    fun flushBucket() {
        if (firstIdx < 0) return
        // Emit up to 4 indices in strictly ascending order without allocations.
        val a = firstIdx
        val b = minOf(minIdx, maxIdx)
        val c = maxOf(minIdx, maxIdx)
        val d = lastIdx
        var prev = -1
        if (a != prev) { emitIndex(a); prev = a }
        if (b != prev) { emitIndex(b); prev = b }
        if (c != prev) { emitIndex(c); prev = c }
        if (d != prev) { emitIndex(d) }
        firstIdx = -1
        lastIdx = -1
        minIdx = -1
        maxIdx = -1
        minAvg = Double.POSITIVE_INFINITY
        maxAvg = Double.NEGATIVE_INFINITY
        bucketLo = Double.POSITIVE_INFINITY
        bucketHi = Double.NEGATIVE_INFINITY
        activeCol = -1
    }

    for (i in start until end) {
        val t = band.times[i]
        val v = band.avg[i]
        if (!v.isFinite()) {
            flushBucket()
            if (!lastWasGap) {
                emit(t, Double.NaN, Double.NaN, Double.NaN)
                lastWasGap = true
            }
            continue
        }
        lastWasGap = false
        val col = (((t - from) / span) * columns).toInt().coerceIn(0, columns - 1)
        if (activeCol != -1 && col != activeCol) flushBucket()
        if (firstIdx < 0) {
            activeCol = col
            firstIdx = i
            minIdx = i
            maxIdx = i
            minAvg = v
            maxAvg = v
        } else {
            if (v < minAvg) { minAvg = v; minIdx = i }
            if (v > maxAvg) { maxAvg = v; maxIdx = i }
        }
        lastIdx = i
        if (hasEnv) {
            val lo = band.min!![i].takeIf { it.isFinite() } ?: v
            val hi = band.max!![i].takeIf { it.isFinite() } ?: v
            if (lo < bucketLo) bucketLo = lo
            if (hi > bucketHi) bucketHi = hi
        }
    }
    flushBucket()
    return DecimatedBand(outT, outV, outLo, outHi, count)
}

/**
 * Returns visible time intervals where [band] has explicit `NaN` gaps inside `[from, to]`.
 */
fun findGapSpans(band: MetricBand, from: Double, to: Double): List<GapSpan> {
    if (band.size == 0 || !from.isFinite() || !to.isFinite() || to <= from) return emptyList()
    val start = lowerBound(band.times, from)
    val end = upperBound(band.times, to)
    if (start >= end) return emptyList()

    val spans = ArrayList<GapSpan>()
    var lastGood = Double.NaN
    var gapStart = Double.NaN
    var inGap = false
    for (i in start until end) {
        val t = band.times[i]
        val ok = band.avg[i].isFinite()
        if (!ok) {
            if (!inGap) {
                inGap = true
                gapStart = if (lastGood.isFinite()) lastGood else maxOf(from, t)
            }
        } else {
            if (inGap) {
                if (t > gapStart) spans.add(GapSpan(gapStart, t))
                inGap = false
            }
            lastGood = t
        }
    }
    if (inGap && gapStart.isFinite()) {
        val gapEnd = minOf(to, band.times[end - 1])
        if (gapEnd > gapStart) spans.add(GapSpan(gapStart, gapEnd))
    }
    return spans
}

/** The usual distance of the samples around index [at], or 0 when there is only one. */
internal fun stepAround(times: DoubleArray, at: Int): Double {
    val before = if (at > 0) times[at] - times[at - 1] else Double.POSITIVE_INFINITY
    val after = if (at < times.size - 1) times[at + 1] - times[at] else Double.POSITIVE_INFINITY
    return minOf(before, after).takeIf { it.isFinite() } ?: 0.0
}

/**
 * The value of [band] at [time] as its line shows it: a sample, or a place on the straight line between two samples.
 * NaN inside a gap. Before the first and after the last sample the value holds for one step, because the parts of a stack are
 * not all read in the same second. [next] is the first index at or after [time].
 */
internal fun valueOnLine(band: MetricBand, time: Double, next: Int = lowerBound(band.times, time - 1e-6)): Double {
    val size = band.size
    if (next < size && abs(band.times[next] - time) <= 1e-6) return band.avg[next]
    if (next in 1 until size) {
        val a = band.avg[next - 1]
        val b = band.avg[next]
        val share = (time - band.times[next - 1]) / (band.times[next] - band.times[next - 1])
        return if (a.isFinite() && b.isFinite()) a + (b - a) * share else Double.NaN
    }
    val edge = if (next == 0) 0 else size - 1
    if (size == 0 || abs(time - band.times[edge]) > stepAround(band.times, edge)) return Double.NaN
    return band.avg[edge]
}

/**
 * Stacked cumulative layers on a shared sorted time grid for [bands].
 *
 * At any timestamp where a series is missing (`NaN` or absent), only that series is marked `NaN` in its
 * `[base]/[top]` arrays; other series keep stacking cleanly. [total] holds the sum at each timestamp, or
 * `NaN` when every series is absent.
 */
class StackedLayers(
    val times: DoubleArray,
    val layerBottom: Array<DoubleArray>,
    val layerTop: Array<DoubleArray>,
    val total: DoubleArray,
) {
    val size: Int get() = times.size
    fun totalBand(): MetricBand = MetricBand(times, total)
}

/** Every moment from [from] to [to] at which one of [bands] has a sample, in order. */
private fun mergedMoments(bands: List<MetricBand>, from: Double, to: Double): DoubleArray {
    val cursors = IntArray(bands.size) { lowerBound(bands[it].times, from) }
    val ends = IntArray(bands.size) { upperBound(bands[it].times, to) }
    val merged = DoubleArray(bands.indices.sumOf { ends[it] - cursors[it] })
    var count = 0
    while (true) {
        var nextT = Double.POSITIVE_INFINITY
        for (s in bands.indices) if (cursors[s] < ends[s]) nextT = minOf(nextT, bands[s].times[cursors[s]])
        if (!nextT.isFinite()) break
        if (count == 0 || nextT - merged[count - 1] > 1e-6) merged[count++] = nextT
        for (s in bands.indices) while (cursors[s] < ends[s] && bands[s].times[cursors[s]] <= nextT + 1e-6) cursors[s]++
    }
    return merged.copyOf(count)
}

/** The height of the stack at every moment of the window, nothing left out: what its lowest, average and highest come from. */
internal fun stackedTotal(bands: List<MetricBand>, from: Double, to: Double): MetricBand {
    if (bands.isEmpty() || !from.isFinite() || !to.isFinite() || to <= from) return MetricBand.Empty
    val times = mergedMoments(bands, from, to)
    val scan = IntArray(bands.size)
    return MetricBand(times, DoubleArray(times.size) { at ->
        var sum = Double.NaN
        for (s in bands.indices) {
            val b = bands[s]
            while (scan[s] < b.size && b.times[scan[s]] < times[at] - 1e-6) scan[s]++
            val v = valueOnLine(b, times[at], scan[s])
            if (v.isFinite() && v >= 0.0) sum = if (sum.isNaN()) v else sum + v
        }
        sum
    })
}

/** The first, lowest, highest and last total of each of [columns], and one moment of every gap of the whole stack. */
private fun momentsWorthDrawing(total: MetricBand, from: Double, to: Double, columns: Int): DoubleArray {
    if (columns <= 0 || total.size <= columns * 2) return total.times
    val drawn = decimateBand(total, from, to, columns)
    return drawn.times.copyOf(drawn.size)
}

/** Computes stacked cumulative layers for [bands] inside `[from, to]`, decimated to [columns] when dense. */
fun buildStackedLayers(
    bands: List<MetricBand>,
    from: Double,
    to: Double,
    columns: Int,
): StackedLayers {
    if (bands.isEmpty() || !from.isFinite() || !to.isFinite() || to <= from) {
        return StackedLayers(DoubleArray(0), emptyArray(), emptyArray(), DoubleArray(0))
    }
    val grid = momentsWorthDrawing(stackedTotal(bands, from, to), from, to, columns)
    val gridCount = grid.size
    val bottoms = Array(bands.size) { DoubleArray(gridCount) { Double.NaN } }
    val tops = Array(bands.size) { DoubleArray(gridCount) { Double.NaN } }
    val totals = DoubleArray(gridCount) { Double.NaN }
    val scan = IntArray(bands.size)

    for (g in 0 until gridCount) {
        val t = grid[g]
        var base = 0.0
        var anyPresent = false
        for (s in bands.indices) {
            val b = bands[s]
            var c = scan[s]
            while (c < b.size && b.times[c] < t - 1e-6) c++
            scan[s] = c
            val v = valueOnLine(b, t, c)
            if (v.isFinite() && v >= 0.0) {
                bottoms[s][g] = base
                base += v
                tops[s][g] = base
                anyPresent = true
            }
        }
        if (anyPresent) totals[g] = base
    }
    return StackedLayers(grid, bottoms, tops, totals)
}

/**
 * Returns the sum of [bands] at [targetTime] as the stack shows it, or null when every band is missing at that instant.
 */
fun stackedTotalAt(
    bands: List<MetricBand>,
    targetTime: Double,
): Double? {
    if (bands.isEmpty() || !targetTime.isFinite()) return null
    var sum = 0.0
    var any = false
    for (b in bands) {
        val v = valueOnLine(b, targetTime)
        if (v.isFinite() && v >= 0.0) {
            sum += v
            any = true
        }
    }
    return if (any) sum else null
}
