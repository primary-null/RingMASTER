package local.ringleader.core.metrics

import local.ringleader.core.guesthelper.EngineMetricsReply
import local.ringleader.core.guesthelper.EngineSeries

/** How a wire value becomes a point. All but [Gauge] are counters, and two readings of one make the value. */
private enum class EngineKind {
    Gauge,
    /** Per second. */
    Rate,
    /** Milliseconds of all threads together: a share of all of them. */
    Share,
    /** Milliseconds of one thing: the share of time it was busy. */
    Busy,
    /** Milliseconds something waited: a percentage of the time. */
    Waited,
}

/** [each]: the value belongs to a core, disk, port or sensor, and is named after it. */
private class EngineValue(val metric: Metric, val kind: EngineKind, val each: Boolean = false)

/** The Engine's names (native/ringmaster-engine/src/linux.rs and windows.rs). A name that is not here is ignored. */
private val ENGINE_VALUES: Map<String, EngineValue> = mapOf(
    "cpu.user" to EngineValue(Metric.CpuPrograms, EngineKind.Share),
    "cpu.system" to EngineValue(Metric.CpuKernel, EngineKind.Share),
    "cpu.wait" to EngineValue(Metric.CpuWait, EngineKind.Share),
    "cpu.irq" to EngineValue(Metric.CpuInterrupts, EngineKind.Share),
    "cpu.steal" to EngineValue(Metric.CpuStolen, EngineKind.Share),
    "cpu.guest" to EngineValue(Metric.CpuGuests, EngineKind.Share),
    "core.busy" to EngineValue(Metric.CoreBusy, EngineKind.Busy, each = true),
    "cpu.mhz" to EngineValue(Metric.CpuClock, EngineKind.Gauge),
    "load.1" to EngineValue(Metric.Load1, EngineKind.Gauge),
    "load.5" to EngineValue(Metric.Load5, EngineKind.Gauge),
    "load.15" to EngineValue(Metric.Load15, EngineKind.Gauge),
    "wait.cpu.some" to EngineValue(Metric.PressureCpuSome, EngineKind.Waited),
    "wait.cpu.full" to EngineValue(Metric.PressureCpuFull, EngineKind.Waited),
    "wait.io.some" to EngineValue(Metric.PressureIoSome, EngineKind.Waited),
    "wait.io.full" to EngineValue(Metric.PressureIoFull, EngineKind.Waited),
    "wait.memory.some" to EngineValue(Metric.PressureMemorySome, EngineKind.Waited),
    "wait.memory.full" to EngineValue(Metric.PressureMemoryFull, EngineKind.Waited),
    "mem.total" to EngineValue(Metric.MemoryTotal, EngineKind.Gauge),
    "mem.available" to EngineValue(Metric.MemoryAvailable, EngineKind.Gauge),
    "mem.zfs" to EngineValue(Metric.ZfsCache, EngineKind.Gauge),
    "swap.total" to EngineValue(Metric.SwapTotal, EngineKind.Gauge),
    "swap.used" to EngineValue(Metric.SwapUsed, EngineKind.Gauge),
    "commit.used" to EngineValue(Metric.CommitUsed, EngineKind.Gauge),
    "commit.total" to EngineValue(Metric.CommitTotal, EngineKind.Gauge),
    "disk.reads" to EngineValue(Metric.DiskReadOps, EngineKind.Rate, each = true),
    "disk.writes" to EngineValue(Metric.DiskWriteOps, EngineKind.Rate, each = true),
    "disk.read" to EngineValue(Metric.DiskRead, EngineKind.Rate, each = true),
    "disk.write" to EngineValue(Metric.DiskWrite, EngineKind.Rate, each = true),
    "disk.busy_ms" to EngineValue(Metric.DiskBusy, EngineKind.Busy, each = true),
    "net.in" to EngineValue(Metric.NetIn, EngineKind.Rate, each = true),
    "net.out" to EngineValue(Metric.NetOut, EngineKind.Rate, each = true),
    "net.errors" to EngineValue(Metric.NetErrors, EngineKind.Rate, each = true),
    "net.drops" to EngineValue(Metric.NetDrops, EngineKind.Rate, each = true),
    "net.mbit" to EngineValue(Metric.LinkSpeed, EngineKind.Gauge, each = true),
    "temp" to EngineValue(Metric.Temperature, EngineKind.Gauge, each = true),
    "fan" to EngineValue(Metric.FanSpeed, EngineKind.Gauge, each = true),
)

/** Counted by every Engine. Together with those of [CPU_IF_COUNTED] they are all the time a thread was not idle. */
private val CPU_ALWAYS = listOf("cpu.user", "cpu.system", "cpu.irq")
/** Linux only. Time a guest ran is not inside `cpu.user` (the Engine takes it out), so nothing is counted twice. */
private val CPU_IF_COUNTED = listOf("cpu.steal", "cpu.guest")
private val DISK_TIMES = listOf("disk.reads", "disk.writes", "disk.read_ms", "disk.write_ms")

/** The highest temperature each sensor should reach, where the hardware says so. */
internal fun engineLimits(series: List<EngineSeries>): Map<String, Double> =
    series.filter { it.metric == "temp" && it.instance.isNotEmpty() }
        .mapNotNull { s -> s.limit?.takeIf { it > 0 && it <= 1000 }?.let { s.instance to it } }.toMap()

/**
 * Turns the answers to one line of questions into points. It remembers the counters of the last row, so the first row of the
 * next answer has a rate too. [step] is the seconds asked for: two rows further apart than [METRIC_GAP_STEPS] of them (a guest
 * that was paused, a clock that was set) make no rate. Nor does another `run`, a counter that went down, or one that was
 * missing in the row before.
 */
internal class EngineMetricConversion(target: MetricTarget, step: Int) {
    private val inside = MetricTarget.Inside(target)
    private val longest = (METRIC_GAP_STEPS * step * 1000).toLong()
    private var run: String? = null
    private var lastTime = 0L
    private var lastCounts = HashMap<Pair<String, String>, Double>()

    private class Line(val at: Int, val value: EngineValue, val key: MetricKey)
    private class Disk(val key: MetricKey, val parts: IntArray)

    /** [time] turns the Engine's milliseconds into the seconds the points get. */
    fun convert(reply: EngineMetricsReply, time: (Long) -> Double): List<MetricPoint> {
        val series = reply.series
        val index = HashMap<Pair<String, String>, Int>()
        series.forEachIndexed { i, s -> index.putIfAbsent(s.metric to s.instance, i) }
        fun at(metric: String, instance: String = "") = index[metric to instance] ?: -1
        val lines = series.mapIndexedNotNull { i, s ->
            val value = ENGINE_VALUES[s.metric] ?: return@mapIndexedNotNull null
            if (index[s.metric to s.instance] != i || value.each == s.instance.isEmpty() || s.counter == (value.kind == EngineKind.Gauge)) null
            else Line(i, value, MetricKey(inside, value.metric, s.instance.ifEmpty { null }))
        }
        val disks = series.filter { it.metric == "disk.reads" && it.instance.isNotEmpty() }.map { s ->
            Disk(MetricKey(inside, Metric.DiskLatency, s.instance), IntArray(DISK_TIMES.size) { at(DISK_TIMES[it], s.instance) })
        }
        val cpuParts = (CPU_ALWAYS.map { at(it) } + CPU_IF_COUNTED.map { at(it) }.filter { it >= 0 }).toIntArray()
        val cores = series.indices.filter { series[it].metric == "core.busy" }.toIntArray()
        val total = at("mem.total")
        val available = at("mem.available")

        if (run != reply.run) { run = reply.run; lastTime = 0; lastCounts.clear() }
        val counts = DoubleArray(series.size) { i -> if (series[i].counter) lastCounts[series[i].metric to series[i].instance] ?: Double.NaN else Double.NaN }
        val grown = DoubleArray(series.size) { Double.NaN }
        val out = ArrayList<MetricPoint>(reply.rows.size * lines.size)
        reply.rows.forEachIndexed { r, row ->
            val elapsed = reply.times[r] - lastTime
            val follows = lastTime > 0 && elapsed in 1..longest
            for (i in series.indices) {
                if (!series[i].counter) continue
                val count = row.getOrElse(i) { Double.NaN }.let { if (it >= 0) it else Double.NaN }
                grown[i] = if (follows && count >= counts[i]) count - counts[i] else Double.NaN
                counts[i] = count
            }
            lastTime = reply.times[r]
            val moment = time(lastTime)
            fun put(key: MetricKey, value: Double) { if (value.isFinite()) out += MetricPoint(key, moment, value) }
            // A Windows Engine names the threads of one processor group, but counts those of all.
            val threads = maxOf(reply.cores, cores.count { row.getOrElse(it) { Double.NaN } >= 0 })
            fun share(ms: Double, of: Int) = (ms / elapsed / of).coerceAtMost(1.0)
            for (line in lines) {
                val change = grown[line.at]
                put(line.key, when (line.value.kind) {
                    EngineKind.Gauge -> row.getOrElse(line.at) { Double.NaN }
                        .let { if (it >= 0 || line.value.metric == Metric.Temperature) it else Double.NaN }
                    EngineKind.Rate -> change * 1000 / elapsed
                    EngineKind.Share -> share(change, threads)
                    EngineKind.Busy -> share(change, 1)
                    EngineKind.Waited -> share(change, 1) * 100
                })
            }
            // Waiting for a disk is idle time, as Linux and Proxmox count it.
            if (cpuParts.all { it >= 0 }) put(MetricKey(inside, Metric.Cpu), share(cpuParts.sumOf { grown[it] }, threads))
            for (disk in disks) {
                if (disk.parts.any { it < 0 }) continue
                val operations = grown[disk.parts[0]] + grown[disk.parts[1]]
                if (operations > 0) put(disk.key, (grown[disk.parts[2]] + grown[disk.parts[3]]) / operations)
            }
            if (total >= 0 && available >= 0) {
                val free = row.getOrElse(available) { Double.NaN }
                val used = row.getOrElse(total) { Double.NaN } - free
                if (free >= 0 && used >= 0) put(MetricKey(inside, Metric.MemoryUsed), used)
            }
        }
        lastCounts = HashMap()
        for (i in series.indices) if (series[i].counter && !counts[i].isNaN()) lastCounts[series[i].metric to series[i].instance] = counts[i]
        return out
    }
}
