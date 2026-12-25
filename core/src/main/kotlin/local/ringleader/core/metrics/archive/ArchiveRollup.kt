package local.ringleader.core.metrics.archive

import java.util.TreeMap

private const val MAX_ACTIVE_SLOTS = 6

/**
 * In-memory 10-second thinning slot.
 * Keeps zero extra allocations for the common single-sample case; when focused pages deliver 2 s samples into the same
 * 10 s slot, averages distinct timestamps while replacing exact duplicate timestamps.
 */
internal class Slot10s(val slot: Long, private var t0: Long, private var v0: Double) {
    private var extras: LinkedHashMap<Long, Double>? = null
    var dirty: Boolean = true
    /** One bit for each resolution (by ordinal) whose rollup had counted this slot before it was read again. */
    var settled: Int = 0

    val sampleCount: Int get() = extras?.size ?: 1

    fun avg(): Double {
        val m = extras ?: return v0
        var sum = 0.0
        for (v in m.values) sum += v
        return sum / m.size
    }

    fun timeMs(): Long {
        val m = extras ?: return t0
        var deltaSum = 0L
        for (t in m.keys) deltaSum += (t - t0)
        return t0 + deltaSum / m.size
    }

    /** Inserts or replaces [timeMs] with [value], returning the previous slot average. */
    fun put(timeMs: Long, value: Double): Double {
        dirty = true
        val m = extras
        if (m == null) {
            if (timeMs == t0) {
                val old = v0
                v0 = value
                return old
            }
            val map = LinkedHashMap<Long, Double>(6)
            map[t0] = v0
            map[timeMs] = value
            extras = map
            return v0
        }
        val old = avg()
        m[timeMs] = value
        return old
    }
}

/**
 * In-memory rollup slot for 1 min and 15 min resolutions, starting at [startMs].
 * Averages the contributing 10 s slot means (so 2 s focus bursts do not overweight one part of a minute) while tracking
 * true min and max across every contributing sample.
 *
 * It remembers which 10 s slots it counted. The same time is often read twice (the last half hour again after the last five
 * minutes, or after a restart), and a slot that was already counted must not count again. The marks are saved with the row, so
 * two rows of one slot written by different sessions can be put together when they are read.
 */
internal class SlotRollup(val slot: Long, private val startMs: Long) {
    private var sum: Double = 0.0
    private var count: Int = 0
    private var minVal: Double = Double.POSITIVE_INFINITY
    private var maxVal: Double = Double.NEGATIVE_INFINITY
    private var timeOffsetSum: Long = 0L
    var low: Long = 0L
        private set
    var high: Int = 0
        private set
    var dirty: Boolean = false

    fun avg(): Double = sum / count
    fun min(): Double = minVal
    fun max(): Double = maxVal
    fun timeMs(): Long = startMs + timeOffsetSum / count

    /**
     * Applies an update from a 10 s slot: [old10] is NaN when that 10 s slot is new, otherwise its previous average;
     * [new10] is the updated 10 s slot average; [rawValue] is the latest incoming sample for min/max tracking.
     *
     * Returns true when the 10 s slot was already counted in full by an earlier read. The caller then passes that back as
     * [settled] for the rest of the slot's samples, because its average here is not the one in [sum].
     */
    fun update(timeMs: Long, rawValue: Double, old10: Double, new10: Double, singleSampleIn10s: Boolean, settled: Boolean): Boolean {
        val bit = ((timeMs - startMs) / ArchiveResolution.Fine10s.stepMs).toInt()
        val counted = if (bit < Long.SIZE_BITS) (low ushr bit) and 1L != 0L else (high ushr (bit - Long.SIZE_BITS)) and 1 != 0
        if (counted && (settled || old10.isNaN())) {
            if (rawValue < minVal || rawValue > maxVal) widen(rawValue)
            return true
        }
        dirty = true
        if (!counted) {
            if (bit < Long.SIZE_BITS) low = low or (1L shl bit) else high = high or (1 shl (bit - Long.SIZE_BITS))
            sum += new10
            count++
            timeOffsetSum += timeMs - startMs
            widen(new10)
        } else if (count == 1 && singleSampleIn10s) {
            // Exact duplicate timestamp replaced the sole sample in this rollup slot.
            timeOffsetSum = timeMs - startMs
            sum = new10
            minVal = rawValue
            maxVal = rawValue
        } else {
            sum += new10 - old10
        }
        widen(rawValue)
        return false
    }

    private fun widen(value: Double) {
        dirty = true
        if (value < minVal) minVal = value
        if (value > maxVal) maxVal = value
    }

    /** Copies this slot into [out], unless a value does not fit. */
    inline fun give(out: (timeMs: Long, avg: Float, min: Float, max: Float, low: Long, high: Int) -> Unit) {
        val avg = avg().toFloat()
        val min = min().toFloat()
        val max = max().toFloat()
        if (avg.isFinite() && min.isFinite() && max.isFinite()) out(timeMs(), avg, min, max, low, high)
    }
}

/** Pending samples waiting to be written to one segment file (`resolution`, `segKey`) for one key. */
internal class PendingKeyBuffer(val resolution: ArchiveResolution) {
    val bySegment = TreeMap<Long, SampleList>()
    var totalSamples: Int = 0
        private set

    fun add(timeMs: Long, avg: Float, min: Float = Float.NaN, max: Float = Float.NaN, low: Long = 0L, high: Int = 0) {
        val segKey = resolution.segmentKey(timeMs)
        val list = bySegment.getOrPut(segKey) { SampleList(resolution.hasMinMax, 32) }
        list.add(timeMs, avg, min, max, low, high)
        totalSamples++
    }

    fun clear() {
        bySegment.clear()
        totalSamples = 0
    }
}

/**
 * Per-key in-memory write state: active thinning/rollup slots plus finalized samples queued for segment flush.
 * All operations run on the archive's single background thread.
 */
internal class KeyWriteState {
    private val active10s = TreeMap<Long, Slot10s>()
    private val active1m = TreeMap<Long, SlotRollup>()
    private val active15m = TreeMap<Long, SlotRollup>()

    val pending10s = PendingKeyBuffer(ArchiveResolution.Fine10s)
    val pending1m = PendingKeyBuffer(ArchiveResolution.Medium1m)
    val pending15m = PendingKeyBuffer(ArchiveResolution.Coarse15m)

    fun pendingFor(resolution: ArchiveResolution): PendingKeyBuffer = when (resolution) {
        ArchiveResolution.Fine10s -> pending10s
        ArchiveResolution.Medium1m -> pending1m
        ArchiveResolution.Coarse15m -> pending15m
    }

    /**
     * Ingests one validated sample ([timeMs] >= 0, [value] finite and fits in float32) into the resolutions
     * whose retention covers it. Returns true if any pending buffer reached its flush chunk threshold.
     */
    fun ingest(timeMs: Long, value: Double, nowSec: Double): Boolean {
        val timeSec = timeMs / 1000.0
        val keep10s = timeSec >= nowSec - ArchiveResolution.Fine10s.retentionSeconds
        val keep1m = timeSec >= nowSec - ArchiveResolution.Medium1m.retentionSeconds
        val keep15m = timeSec >= nowSec - ArchiveResolution.Coarse15m.retentionSeconds
        if (!keep10s && !keep1m && !keep15m) return false

        val s10Key = Math.floorDiv(timeMs, ArchiveResolution.Fine10s.stepMs)
        val existing10 = active10s[s10Key]
        val old10 = existing10?.put(timeMs, value) ?: Double.NaN
        val slot10 = existing10 ?: Slot10s(s10Key, timeMs, value).also { if (keep10s) active10s[s10Key] = it }
        evictOld10s(keepKey = s10Key)

        if (keep1m) updateRollup(active1m, pending1m, timeMs, value, old10, slot10)
        if (keep15m) updateRollup(active15m, pending15m, timeMs, value, old10, slot10)

        return pending10s.totalSamples >= WRITE_CHUNK_SAMPLES ||
            pending1m.totalSamples >= WRITE_CHUNK_SAMPLES ||
            pending15m.totalSamples >= WRITE_CHUNK_SAMPLES
    }

    /**
     * Copies changed slots that ended by [nowMs] into the pending buffers so they are flushed to disk. A slot still under way
     * waits: written now, it would be written again on every flush. With [closing] the unfinished ones go too and all are dropped.
     */
    fun stageDirtyActive(nowMs: Long, closing: Boolean) {
        for (slot in active10s.values) {
            if (!slot.dirty || !(closing || ended(slot.slot, ArchiveResolution.Fine10s, nowMs))) continue
            val avg = slot.avg().toFloat()
            if (avg.isFinite()) pending10s.add(slot.timeMs(), avg)
            slot.dirty = false
        }
        stageRollups(active1m, pending1m, nowMs, closing)
        stageRollups(active15m, pending15m, nowMs, closing)
        if (closing) {
            active10s.clear()
            active1m.clear()
            active15m.clear()
        }
    }

    private fun ended(slot: Long, resolution: ArchiveResolution, nowMs: Long): Boolean = (slot + 1) * resolution.stepMs <= nowMs

    private fun stageRollups(active: TreeMap<Long, SlotRollup>, pending: PendingKeyBuffer, nowMs: Long, closing: Boolean) {
        for (slot in active.values) {
            if (!slot.dirty || !(closing || ended(slot.slot, pending.resolution, nowMs))) continue
            slot.give(pending::add)
            slot.dirty = false
        }
    }

    /** Copies all buffered (pending + active) samples for [resolution] in `[fromMs, toMs]` into [out]. */
    fun collectBuffered(resolution: ArchiveResolution, fromMs: Long, toMs: Long, out: SampleList) {
        val pending = pendingFor(resolution)
        for (list in pending.bySegment.values) {
            for (i in 0 until list.size) {
                val t = list.timeMs(i)
                if (t in fromMs..toMs) out.add(t, list.avg(i), list.min(i), list.max(i), list.low(i), list.high(i))
            }
        }
        when (resolution) {
            ArchiveResolution.Fine10s -> {
                for (slot in active10s.values) {
                    val t = slot.timeMs()
                    val avg = slot.avg().toFloat()
                    if (t in fromMs..toMs && avg.isFinite()) out.add(t, avg)
                }
            }
            ArchiveResolution.Medium1m -> collectRollupSlots(active1m, fromMs, toMs, out)
            ArchiveResolution.Coarse15m -> collectRollupSlots(active15m, fromMs, toMs, out)
        }
    }

    fun clearAll() {
        active10s.clear()
        active1m.clear()
        active15m.clear()
        pending10s.clear()
        pending1m.clear()
        pending15m.clear()
    }

    private fun evictOld10s(keepKey: Long) {
        while (active10s.size > MAX_ACTIVE_SLOTS) {
            val first = active10s.firstEntry()
            val keyToDrop = if (first.key == keepKey) active10s.higherKey(first.key) ?: break else first.key
            val dropped = active10s.remove(keyToDrop) ?: break
            if (dropped.dirty) {
                val avg = dropped.avg().toFloat()
                if (avg.isFinite()) pending10s.add(dropped.timeMs(), avg)
            }
        }
    }

    private fun updateRollup(
        active: TreeMap<Long, SlotRollup>,
        pending: PendingKeyBuffer,
        timeMs: Long,
        rawValue: Double,
        old10: Double,
        slot10: Slot10s,
    ) {
        val stepMs = pending.resolution.stepMs
        val slotKey = Math.floorDiv(timeMs, stepMs)
        val mark = 1 shl pending.resolution.ordinal
        val rollup = active.getOrPut(slotKey) { SlotRollup(slotKey, slotKey * stepMs) }
        val settled = rollup.update(timeMs, rawValue, old10, slot10.avg(), slot10.sampleCount == 1, slot10.settled and mark != 0)
        slot10.settled = if (settled) slot10.settled or mark else slot10.settled and mark.inv()
        while (active.size > MAX_ACTIVE_SLOTS) {
            val first = active.firstEntry()
            val keyToDrop = if (first.key == slotKey) active.higherKey(first.key) ?: break else first.key
            val dropped = active.remove(keyToDrop) ?: break
            if (dropped.dirty) dropped.give(pending::add)
        }
    }

    private fun collectRollupSlots(active: TreeMap<Long, SlotRollup>, fromMs: Long, toMs: Long, out: SampleList) {
        for (slot in active.values) if (slot.timeMs() in fromMs..toMs) slot.give(out::add)
    }
}
