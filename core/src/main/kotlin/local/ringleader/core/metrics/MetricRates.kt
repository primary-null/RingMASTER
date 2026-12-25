package local.ringleader.core.metrics

import local.ringleader.core.NET_COUNTER_HOLD_SECONDS

/**
 * Turns raw gauge and counter batches into chartable [MetricPoint]s, remembering the previous sample per series.
 *
 * Counter rates require two samples from the same [CounterReading.life], a non-decreasing count, and an interval of at most
 * 60 seconds, or 5 minutes for the inventory. Out-of-order and duplicate timestamps are ignored for both gauges and counters.
 */
class MetricRates {
    private val counters = HashMap<CounterKey, CounterState>()
    private val lastGaugeTime = HashMap<MetricKey, Double>()
    private val guestCpu = HashMap<MetricTarget.Guest, GuestCpuState>()

    /**
     * Converts [batch] into ready-to-draw points.
     *
     * Set [repeats] to true for the 10-second inventory source, which often returns unchanged counters on faster polls:
     * an unchanged count within [NET_COUNTER_HOLD_SECONDS] (25 s) of the last change is skipped and the older baseline
     * is kept so the next change averages across the real interval. It may be read as rarely as every few minutes, so its two
     * samples may also lie further apart.
     */
    fun convert(batch: MetricBatch, repeats: Boolean = false): List<MetricPoint> {
        val out = ArrayList<MetricPoint>(batch.gauges.size + batch.counters.size)
        val longest = if (repeats) MAX_INVENTORY_INTERVAL_SECONDS else MAX_RATE_INTERVAL_SECONDS

        for (reading in batch.gauges) {
            if (!reading.time.isFinite() || !reading.value.isFinite()) continue
            val key = reading.key
            if (key.target is MetricTarget.Guest && key.metric == Metric.Cpu && key.instance == null) {
                convertGuestCpu(key.target, reading, out)
            } else {
                val previousTime = lastGaugeTime[key]
                if (previousTime != null && reading.time <= previousTime) continue
                lastGaugeTime[key] = reading.time
                out += MetricPoint(key, reading.time, reading.value)
            }
        }

        val latencyBuckets = LinkedHashMap<LatencyBucketKey, LatencyAccumulator>()

        for (reading in batch.counters) {
            if (!reading.time.isFinite() || !reading.count.isFinite() || reading.count < 0.0) continue
            val key = CounterKey(reading.target, reading.counter, reading.instance)
            val previous = counters[key]
            if (previous == null) {
                counters[key] = CounterState(reading.time, reading.count, reading.life, reading.time)
                markLatencyInvalid(reading, latencyBuckets)
                continue
            }
            if (reading.time <= previous.lastSeenTime) continue

            val elapsed = reading.time - previous.time
            val valid = sameCounterLife(previous.life, reading.life) &&
                reading.count >= previous.count &&
                elapsed > 0.0 &&
                elapsed <= longest

            if (!valid) {
                counters[key] = CounterState(reading.time, reading.count, reading.life, reading.time)
                markLatencyInvalid(reading, latencyBuckets)
                continue
            }

            val delta = reading.count - previous.count
            if (repeats && delta == 0.0 && elapsed < NET_COUNTER_HOLD_SECONDS) {
                counters[key] = previous.copy(lastSeenTime = reading.time)
                continue
            }

            counters[key] = CounterState(reading.time, reading.count, reading.life, reading.time)
            val rate = delta / elapsed
            val metric = reading.counter.toRateMetric()
            if (metric != null && rate.isFinite()) {
                out += MetricPoint(MetricKey(reading.target, metric, reading.instance), reading.time, rate)
            }
            recordLatencyDelta(reading, delta, latencyBuckets)
        }

        for ((bucketKey, acc) in latencyBuckets) {
            if (acc.invalid) continue
            if ((acc.readOps != null) != (acc.readNanos != null)) continue
            if ((acc.writeOps != null) != (acc.writeNanos != null)) continue
            val totalOps = (acc.readOps ?: 0.0) + (acc.writeOps ?: 0.0)
            if (totalOps <= 0.0) continue
            val totalNanos = (acc.readNanos ?: 0.0) + (acc.writeNanos ?: 0.0)
            val latencyMs = (totalNanos / totalOps) / NANOS_PER_MILLISECOND
            if (latencyMs.isFinite() && latencyMs >= 0.0) {
                out += MetricPoint(
                    MetricKey(bucketKey.target, Metric.DiskLatency, bucketKey.instance),
                    bucketKey.time,
                    latencyMs,
                )
            }
        }

        return out
    }

    /**
     * Proxmox API workers keep separate previous-CPU caches (`$last_proc_pid_stat`), so a running guest occasionally
     * reports a single exact `0.0` between real readings. Hold back an exact zero after a reading above 0.02 and emit
     * it only when the following sample is also below 0.02.
     */
    private fun convertGuestCpu(target: MetricTarget.Guest, reading: GaugeReading, out: MutableList<MetricPoint>) {
        val state = guestCpu[target]
        val latestTime = state?.pendingZero?.time ?: state?.lastTime
        if (latestTime != null && reading.time <= latestTime) return

        val pending = state?.pendingZero
        if (pending != null) {
            if (reading.value < LONE_ZERO_THRESHOLD) {
                out += MetricPoint(pending.key, pending.time, pending.value)
            }
            out += MetricPoint(reading.key, reading.time, reading.value)
            guestCpu[target] = GuestCpuState(lastTime = reading.time, lastValue = reading.value, pendingZero = null)
        } else if (reading.value == 0.0 && state != null && state.lastValue > LONE_ZERO_THRESHOLD) {
            guestCpu[target] = state.copy(pendingZero = reading)
        } else {
            out += MetricPoint(reading.key, reading.time, reading.value)
            guestCpu[target] = GuestCpuState(lastTime = reading.time, lastValue = reading.value, pendingZero = null)
        }
    }

    private fun markLatencyInvalid(
        reading: CounterReading,
        buckets: MutableMap<LatencyBucketKey, LatencyAccumulator>,
    ) {
        if (!reading.counter.isLatencyCounter()) return
        val key = LatencyBucketKey(reading.target, reading.instance, reading.time)
        buckets.getOrPut(key) { LatencyAccumulator() }.invalid = true
    }

    private fun recordLatencyDelta(
        reading: CounterReading,
        delta: Double,
        buckets: MutableMap<LatencyBucketKey, LatencyAccumulator>,
    ) {
        if (!reading.counter.isLatencyCounter()) return
        val key = LatencyBucketKey(reading.target, reading.instance, reading.time)
        val acc = buckets.getOrPut(key) { LatencyAccumulator() }
        when (reading.counter) {
            MetricCounter.DiskReadOps -> acc.readOps = delta
            MetricCounter.DiskWriteOps -> acc.writeOps = delta
            MetricCounter.DiskReadNanos -> acc.readNanos = delta
            MetricCounter.DiskWriteNanos -> acc.writeNanos = delta
            else -> Unit
        }
    }

    /** Drops remembered state for [targets], e.g. when guests leave the inventory or disconnect. */
    fun forget(targets: Iterable<MetricTarget>) {
        val drop = targets as? Set<MetricTarget> ?: targets.toSet()
        if (drop.isEmpty()) return
        counters.keys.removeAll { it.target in drop }
        lastGaugeTime.keys.removeAll { it.target in drop }
        guestCpu.keys.removeAll { it in drop }
    }

    /** Clears all remembered baselines and pending samples. */
    fun clear() {
        counters.clear()
        lastGaugeTime.clear()
        guestCpu.clear()
    }

    private data class CounterKey(val target: MetricTarget, val counter: MetricCounter, val instance: String?)

    private data class CounterState(
        val time: Double,
        val count: Double,
        val life: Any?,
        val lastSeenTime: Double,
    )

    private data class GuestCpuState(
        val lastTime: Double,
        val lastValue: Double,
        val pendingZero: GaugeReading?,
    )

    private data class LatencyBucketKey(val target: MetricTarget, val instance: String?, val time: Double)

    private class LatencyAccumulator {
        var readOps: Double? = null
        var writeOps: Double? = null
        var readNanos: Double? = null
        var writeNanos: Double? = null
        var invalid: Boolean = false
    }

    private companion object {
        const val MAX_RATE_INTERVAL_SECONDS = 60.0
        const val MAX_INVENTORY_INTERVAL_SECONDS = 300.0
        const val NANOS_PER_MILLISECOND = 1_000_000.0
        const val LONE_ZERO_THRESHOLD = 0.02
    }
}

private fun MetricCounter.toRateMetric(): Metric? = when (this) {
    MetricCounter.NetIn -> Metric.NetIn
    MetricCounter.NetOut -> Metric.NetOut
    MetricCounter.DiskRead -> Metric.DiskRead
    MetricCounter.DiskWrite -> Metric.DiskWrite
    MetricCounter.DiskReadOps -> Metric.DiskReadOps
    MetricCounter.DiskWriteOps -> Metric.DiskWriteOps
    MetricCounter.DiskReadNanos, MetricCounter.DiskWriteNanos -> null
}

private fun MetricCounter.isLatencyCounter(): Boolean = when (this) {
    MetricCounter.DiskReadOps,
    MetricCounter.DiskWriteOps,
    MetricCounter.DiskReadNanos,
    MetricCounter.DiskWriteNanos,
    -> true
    else -> false
}
