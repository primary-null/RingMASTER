package local.ringleader.core.metrics.archive

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.TreeMap
import kotlin.math.ceil
import kotlin.math.floor
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch

private const val SPAN_FINE_MAX_SECONDS: Double = 6.0 * 3600.0
private const val SPAN_MEDIUM_MAX_SECONDS: Double = 4.0 * 86_400.0

/** Merged point from one archive resolution, in seconds, before gap insertion and optional downsampling. */
private class MergedSamples(initialCapacity: Int = 64) {
    var times = DoubleArray(initialCapacity)
    var avgs = DoubleArray(initialCapacity)
    var mins = DoubleArray(initialCapacity)
    var maxs = DoubleArray(initialCapacity)
    var steps = DoubleArray(initialCapacity)
    var size: Int = 0

    fun add(time: Double, avg: Double, min: Double, max: Double, step: Double) {
        if (size == times.size) {
            val next = size * 2 + 32
            times = times.copyOf(next)
            avgs = avgs.copyOf(next)
            mins = mins.copyOf(next)
            maxs = maxs.copyOf(next)
            steps = steps.copyOf(next)
        }
        times[size] = time
        avgs[size] = avg
        mins[size] = min
        maxs[size] = max
        steps[size] = step
        size++
    }
}

/**
 * Reads archived samples for one key across `[from, to]`, picking the resolution for the requested span and
 * filling holes (where the finer resolution is no longer or not yet kept) from the next coarser resolution
 * without ever combining two resolutions for one moment.
 */
internal fun readArchivedBand(
    serverDir: Path,
    keyId: Int,
    from: Double,
    to: Double,
    now: Double,
    writeState: KeyWriteState?,
    indexCache: SegmentIndexCache,
): MetricBand? {
    if (!from.isFinite() || !to.isFinite() || to <= from) return null
    val fromMs = maxOf(0L, floor(from * 1000.0).toLong())
    val toMs = ceil(to * 1000.0).toLong()
    if (toMs < fromMs) return null

    val span = to - from
    val chain = when {
        span <= SPAN_FINE_MAX_SECONDS -> listOf(ArchiveResolution.Fine10s, ArchiveResolution.Medium1m, ArchiveResolution.Coarse15m)
        span <= SPAN_MEDIUM_MAX_SECONDS -> listOf(ArchiveResolution.Medium1m, ArchiveResolution.Coarse15m)
        else -> listOf(ArchiveResolution.Coarse15m)
    }

    val segments = listServerSegments(serverDir)
    var current = readSingleResolution(segments, chain[0], keyId, fromMs, toMs, from, to, now, writeState, indexCache)

    for (c in 1 until chain.size) {
        val coarser = chain[c]
        val holes = findHoles(current, from, to, coarser.stepSeconds.toDouble())
        if (holes.isEmpty()) break
        val extra = readSingleResolution(segments, coarser, keyId, fromMs, toMs, from, to, now, writeState, indexCache)
        if (extra.size > 0) {
            current = mergeNoOverlap(current, extra, coarser.stepSeconds.toDouble())
        }
    }

    if (current.size == 0) return null
    return buildMetricBand(current)
}

/** Lists existing valid segment files directly inside [serverDir] (no symlinks, no recursion). */
internal fun listServerSegments(serverDir: Path): List<SegmentFileInfo> {
    if (Files.isSymbolicLink(serverDir) || !Files.isDirectory(serverDir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    val out = ArrayList<SegmentFileInfo>()
    try {
        listFolder(serverDir).let { stream ->
            for (path in stream) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
                val info = parseSegmentFile(path) ?: continue
                out.add(info)
            }
        }
    } catch (_: IOException) {
        return emptyList()
    }
    out.sortBy { it.startSec }
    return out
}

private fun readSingleResolution(
    segments: List<SegmentFileInfo>,
    resolution: ArchiveResolution,
    keyId: Int,
    fromMs: Long,
    toMs: Long,
    fromSec: Double,
    toSec: Double,
    now: Double,
    writeState: KeyWriteState?,
    indexCache: SegmentIndexCache,
): MergedSamples {
    val raw = SampleList(resolution.hasMinMax, 128)
    // Whole slots, so the parts of the first and the last one are put together before anything is cut off.
    val firstMs = Math.floorDiv(fromMs, resolution.stepMs) * resolution.stepMs
    val lastMs = (Math.floorDiv(toMs, resolution.stepMs) + 1) * resolution.stepMs - 1
    val fromFloorSec = floor(fromSec).toLong()
    val toCeilSec = ceil(toSec).toLong()

    for (seg in segments) {
        if (seg.resolution != resolution) continue
        // Only open segment files whose UTC day/month overlaps [from, to].
        if (seg.endSec <= fromFloorSec || seg.startSec > toCeilSec) continue
        val index = indexCache.getOrLoad(seg.path, resolution, now)
        readIndexedKeySamples(seg.path, resolution, index, keyId, firstMs, lastMs, raw)
    }

    writeState?.collectBuffered(resolution, firstMs, lastMs, raw)
    if (raw.size == 0) return MergedSamples(0)

    return sortAndDeduplicate(raw, resolution, fromSec, toSec)
}

/**
 * The rows of a rollup, one for each slot, in time order.
 *
 * A slot has several rows when two sessions each saw a part of it, or when one read the time of another again. The row that
 * counted the most 10 s slots is the base, and every further row adds only the ones that are still missing. That is exact when
 * two rows share none or all of them, and close when they share some.
 */
private fun joinSlots(raw: SampleList, resolution: ArchiveResolution, fromSec: Double, toSec: Double): MergedSamples {
    val bySlot = TreeMap<Long, MutableList<Int>>()
    for (i in 0 until raw.size) bySlot.getOrPut(Math.floorDiv(raw.timeMs(i), resolution.stepMs)) { ArrayList(1) }.add(i)
    val out = MergedSamples(bySlot.size)
    for (rows in bySlot.values) {
        if (rows.size > 1) rows.sortWith(compareByDescending<Int> { raw.low(it).countOneBits() + raw.high(it).countOneBits() }.thenByDescending { it })
        var low = raw.low(rows[0])
        var high = raw.high(rows[0])
        var weight = low.countOneBits() + high.countOneBits()
        var time = raw.timeMs(rows[0]) / 1000.0
        var avg = raw.avg(rows[0]).toDouble()
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        for (i in rows) {
            val more = (raw.low(i) and low.inv()).countOneBits() + (raw.high(i) and high.inv()).countOneBits()
            if (more > 0) {
                time = (time * weight + raw.timeMs(i) / 1000.0 * more) / (weight + more)
                avg = (avg * weight + raw.avg(i).toDouble() * more) / (weight + more)
                weight += more
                low = low or raw.low(i)
                high = high or raw.high(i)
            }
            min = minOf(min, raw.min(i).toDouble())
            max = maxOf(max, raw.max(i).toDouble())
        }
        if (time in fromSec..toSec) out.add(time, avg, min, max, resolution.stepSeconds.toDouble())
    }
    return out
}

/**
 * Sorts samples by time and deduplicates by resolution slot (keeping the latest-written sample for each 10 s slot and joining
 * the rows of longer ones), handling out-of-order late samples and crash-recovery duplicates cleanly.
 */
private fun sortAndDeduplicate(raw: SampleList, resolution: ArchiveResolution, fromSec: Double, toSec: Double): MergedSamples {
    val stepMs = resolution.stepMs
    val stepSec = resolution.stepSeconds.toDouble()
    val n = raw.size
    // Check fast path: already strictly increasing slots and within [fromSec, toSec].
    var ordered = true
    var prevSlot = Long.MIN_VALUE
    for (i in 0 until n) {
        val tMs = raw.timeMs(i)
        val tSec = tMs / 1000.0
        val slot = Math.floorDiv(tMs, stepMs)
        if (slot <= prevSlot || tSec < fromSec || tSec > toSec) {
            ordered = false
            break
        }
        prevSlot = slot
    }
    if (ordered) {
        val out = MergedSamples(n)
        for (i in 0 until n) {
            out.add(
                raw.timeMs(i) / 1000.0,
                raw.avg(i).toDouble(),
                if (resolution.hasMinMax) raw.min(i).toDouble() else Double.NaN,
                if (resolution.hasMinMax) raw.max(i).toDouble() else Double.NaN,
                stepSec,
            )
        }
        return out
    }

    if (resolution.hasMinMax) return joinSlots(raw, resolution, fromSec, toSec)

    // General path: keep the last-seen entry for each slot (later block / in-memory buffer wins), then sort by time.
    val latestBySlot = HashMap<Long, Int>(n)
    for (i in 0 until n) {
        val tSec = raw.timeMs(i) / 1000.0
        if (tSec < fromSec || tSec > toSec) continue
        val slot = Math.floorDiv(raw.timeMs(i), stepMs)
        latestBySlot[slot] = i
    }
    if (latestBySlot.isEmpty()) return MergedSamples(0)
    val kept = IntArray(latestBySlot.size)
    var k = 0
    for (idx in latestBySlot.values) kept[k++] = idx
    // Sort indices by sample timeMs ascending.
    val boxed = kept.sortedBy { raw.timeMs(it) }
    val out = MergedSamples(boxed.size)
    for (idx in boxed) {
        out.add(
            raw.timeMs(idx) / 1000.0,
            raw.avg(idx).toDouble(),
            Double.NaN,
            Double.NaN,
            stepSec,
        )
    }
    return out
}

/** Finds uncovered intervals in `[from, to]` that are wide enough to hold at least one coarser sample. */
private fun findHoles(base: MergedSamples, from: Double, to: Double, coarserStep: Double): List<Pair<Double, Double>> {
    if (base.size == 0) return listOf(from to to)
    val holes = ArrayList<Pair<Double, Double>>(4)
    val edgeThreshold = coarserStep
    if (base.times[0] - from >= edgeThreshold) holes.add(from to base.times[0])
    for (i in 0 until base.size - 1) {
        val apart = base.times[i + 1] - base.times[i]
        val step = maxOf(base.steps[i], base.steps[i + 1])
        if (apart > ARCHIVE_GAP_STEPS * step && apart >= coarserStep) {
            holes.add(base.times[i] to base.times[i + 1])
        }
    }
    if (to - base.times[base.size - 1] >= edgeThreshold) holes.add(base.times[base.size - 1] to to)
    return holes
}

/**
 * Fills holes of [base] using [extra] without ever using two resolutions for the same moment.
 * A coarser sample at `t` (slot `[sStart, sEnd)`) is kept only when its entire slot lies inside a hole of [base].
 */
private fun mergeNoOverlap(base: MergedSamples, extra: MergedSamples, coarserStep: Double): MergedSamples {
    if (base.size == 0) return extra
    if (extra.size == 0) return base
    val out = MergedSamples(base.size + extra.size)
    var next = 0

    fun fill(leftBound: Double, rightBound: Double) {
        while (next < extra.size && extra.times[next] < rightBound) {
            val t = extra.times[next]
            val slotStart = floor(t / coarserStep) * coarserStep
            val slotEnd = slotStart + coarserStep
            // A bucket covers the half-open interval [slotStart, slotEnd); exclude it if it contains leftBound or rightBound.
            val afterLeft = leftBound == Double.NEGATIVE_INFINITY || slotStart > leftBound
            val beforeRight = rightBound == Double.POSITIVE_INFINITY || slotEnd <= rightBound
            if (afterLeft && beforeRight) {
                out.add(t, extra.avgs[next], extra.mins[next], extra.maxs[next], extra.steps[next])
            }
            next++
        }
    }

    // Leading hole before base's first point.
    fill(Double.NEGATIVE_INFINITY, base.times[0])
    for (i in 0 until base.size) {
        if (i > 0) {
            val apart = base.times[i] - base.times[i - 1]
            val step = maxOf(base.steps[i - 1], base.steps[i])
            if (apart > ARCHIVE_GAP_STEPS * step) {
                fill(base.times[i - 1], base.times[i])
            }
        }
        out.add(base.times[i], base.avgs[i], base.mins[i], base.maxs[i], base.steps[i])
    }
    // Trailing hole after base's last point.
    fill(base.times[base.size - 1], Double.POSITIVE_INFINITY)
    return out
}

/** Converts merged samples into a [MetricBand], capping total length at [MAX_READ_POINTS], adding NaN gaps and stretches. */
private fun buildMetricBand(samples: MergedSamples): MetricBand {
    val prepared = if (samples.size > MAX_READ_POINTS - 500) downsample(samples) else samples
    // Count gaps to insert (> 2.5 * max(leftStep, rightStep)).
    val gapAfter = BooleanArray(maxOf(0, prepared.size - 1))
    var gapCount = 0
    for (i in 0 until gapAfter.size) {
        val apart = prepared.times[i + 1] - prepared.times[i]
        val step = maxOf(prepared.steps[i], prepared.steps[i + 1])
        if (apart > ARCHIVE_GAP_STEPS * step) {
            gapAfter[i] = true
            gapCount++
        }
    }

    val finalSamples = if (prepared.size + gapCount > MAX_READ_POINTS) downsample(samples) else prepared
    val finalGaps = BooleanArray(maxOf(0, finalSamples.size - 1))
    var finalGapCount = 0
    for (i in 0 until finalGaps.size) {
        val apart = finalSamples.times[i + 1] - finalSamples.times[i]
        val step = maxOf(finalSamples.steps[i], finalSamples.steps[i + 1])
        if (apart > ARCHIVE_GAP_STEPS * step) {
            finalGaps[i] = true
            finalGapCount++
        }
    }

    val total = finalSamples.size + finalGapCount
    val times = DoubleArray(total)
    val avgs = DoubleArray(total)
    var hasMinMax = false
    for (i in 0 until finalSamples.size) {
        if (!finalSamples.mins[i].isNaN() || !finalSamples.maxs[i].isNaN()) {
            hasMinMax = true
            break
        }
    }
    val mins = if (hasMinMax) DoubleArray(total) { Double.NaN } else null
    val maxs = if (hasMinMax) DoubleArray(total) { Double.NaN } else null

    val stretches = ArrayList<MetricStretch>()
    var stretchFrom = Double.NaN
    var stretchTo = Double.NaN
    var stretchStep = Double.NaN

    fun closeStretch() {
        if (!stretchFrom.isNaN()) {
            stretches.add(MetricStretch(stretchFrom, stretchTo, stretchStep, MetricSource.Archive))
            stretchFrom = Double.NaN
        }
    }

    var outIdx = 0
    for (i in 0 until finalSamples.size) {
        val t = finalSamples.times[i]
        val step = finalSamples.steps[i]
        times[outIdx] = t
        avgs[outIdx] = finalSamples.avgs[i]
        mins?.set(outIdx, finalSamples.mins[i])
        maxs?.set(outIdx, finalSamples.maxs[i])
        outIdx++

        if (stretchFrom.isNaN()) {
            stretchFrom = t
            stretchTo = t
            stretchStep = step
        } else if (step == stretchStep) {
            stretchTo = t
        } else {
            closeStretch()
            stretchFrom = t
            stretchTo = t
            stretchStep = step
        }

        if (i < finalGaps.size && finalGaps[i]) {
            times[outIdx] = (t + finalSamples.times[i + 1]) / 2.0
            avgs[outIdx] = Double.NaN
            outIdx++
        }
    }
    closeStretch()
    return MetricBand(times, avgs, mins, maxs, stretches)
}

/** Downsamples into at most [DOWNSAMPLE_BUCKETS] equal-width time buckets so points + gaps stay <= [MAX_READ_POINTS]. */
private fun downsample(samples: MergedSamples): MergedSamples {
    val first = samples.times[0]
    val last = samples.times[samples.size - 1]
    val span = last - first
    if (span <= 0.0) return samples
    val width = span / DOWNSAMPLE_BUCKETS
    val out = MergedSamples(DOWNSAMPLE_BUCKETS + 2)
    var i = 0
    while (i < samples.size) {
        val bucket = floor((samples.times[i] - first) / width).toLong()
        var wSum = 0.0
        var vSum = 0.0
        var tSum = 0.0
        var count = 0
        var low = Double.POSITIVE_INFINITY
        var high = Double.NEGATIVE_INFINITY
        var baseStep = samples.steps[i]
        var only = i
        while (i < samples.size && floor((samples.times[i] - first) / width).toLong() == bucket) {
            val w = samples.steps[i]
            vSum += samples.avgs[i] * w
            wSum += w
            tSum += samples.times[i]
            val lo = if (samples.mins[i].isNaN()) samples.avgs[i] else samples.mins[i]
            val hi = if (samples.maxs[i].isNaN()) samples.avgs[i] else samples.maxs[i]
            if (lo < low) low = lo
            if (hi > high) high = hi
            if (w > baseStep) baseStep = w
            only = i
            count++
            i++
        }
        val step = maxOf(baseStep, width)
        if (count == 1) {
            out.add(samples.times[only], samples.avgs[only], samples.mins[only], samples.maxs[only], step)
        } else {
            out.add(tSum / count, vSum / wSum, low, high, step)
        }
    }
    return out
}
