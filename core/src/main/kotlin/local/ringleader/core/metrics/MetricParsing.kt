package local.ringleader.core.metrics

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import local.ringleader.core.Guest
import local.ringleader.core.Overview
import local.ringleader.core.pveNodeNameOrNull
import local.ringleader.core.serverJson

/**
 * Identity of one continuous counter run.
 *
 * Two readings belong to the same run only when [node] and [pid] match, [uptime] has not gone down, and their estimated
 * start times (`time - uptime`) agree within [COUNTER_LIFE_JITTER_SECONDS]. Keeping the continuous start estimate and
 * comparing within a tolerance window avoids fixed-bucket boundary flips where 1 s of integer-uptime truncation or
 * receive-clock jitter would otherwise cross a bucket edge and invent a fake restart.
 */
data class CounterLife(
    val node: String? = null,
    val pid: Long? = null,
    val startTime: Double? = null,
    val uptime: Double? = null,
)

internal const val COUNTER_LIFE_JITTER_SECONDS = 3.0

internal fun sameCounterLife(previous: Any?, current: Any?): Boolean {
    if (previous is CounterLife && current is CounterLife) {
        if (previous.node != current.node) return false
        if (previous.pid != current.pid) return false
        val prevUp = previous.uptime
        val currUp = current.uptime
        if (prevUp != null && currUp != null && currUp < prevUp) return false
        val prevStart = previous.startTime
        val currStart = current.startTime
        if (prevStart == null || currStart == null) return prevStart == currStart
        if (!prevStart.isFinite() || !currStart.isFinite()) return false
        return kotlin.math.abs(currStart - prevStart) <= COUNTER_LIFE_JITTER_SECONDS
    }
    return previous == current
}

private val nicDevPattern = Regex("^(?:tap|veth)\\d+i(\\d+)$")
private val plainNicPattern = Regex("^net\\d+$")

/** Names come from the server and are kept in memory and in the archive's dictionary, so an endless one is not taken. */
private const val MAX_INSTANCE_CHARS = 128

internal fun instanceName(name: String): String? = name.takeIf { it.isNotBlank() && it.length <= MAX_INSTANCE_CHARS }

internal fun nicInstance(device: String): String? = instanceName(device)?.let { name ->
    nicDevPattern.matchEntire(name)?.let { "net${it.groupValues[1]}" } ?: name.takeIf(plainNicPattern::matches)
}

internal fun jsonNonNegative(element: JsonElement?): Double? {
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    val number = primitive.doubleOrNull ?: primitive.contentOrNull?.trim()?.toDoubleOrNull() ?: return null
    return number.takeIf { it.isFinite() && it >= 0.0 }
}

private fun JsonObject.nonNeg(key: String): Double? = jsonNonNegative(this[key])

private fun JsonObject.positiveLong(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    val value = primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull() ?: return null
    return value.takeIf { it > 0L }
}

/**
 * Parses `GET /nodes/{node}/qemu|lxc/{vmid}/status/current` into gauges and counters at receive time [at] (epoch seconds).
 *
 * Traffic direction (verified in `qemu-server` `src/PVE/QemuServer.pm` `vmstatus` and `pve-container` `src/PVE/LXC.pm`
 * `vmstatus`): Proxmox maps host tap/veth `transmit` to `netin` and host `receive` to `netout` for both the guest totals
 * and each per-NIC entry under `nics`, so both are already from the guest's view (`in` = into the guest).
 */
fun parseGuestMetrics(guest: Guest, body: String, at: Double): MetricBatch {
    val root = serverJson(body) as? JsonObject ?: error("The server returned no guest status.")
    val row = root["data"] as? JsonObject ?: error("The server returned no guest status.")
    if (!at.isFinite()) return MetricBatch()

    val target = MetricTarget.Guest(guest.resource)
    val running = (row["status"] as? JsonPrimitive)?.contentOrNull == "running"
    val isContainer = guest.kind == "Container"

    val gauges = mutableListOf<GaugeReading>()
    val counters = mutableListOf<CounterReading>()

    fun gauge(metric: Metric, value: Double?) {
        if (value != null) gauges += GaugeReading(MetricKey(target, metric), at, value)
    }

    gauge(Metric.MemoryUsed, row.nonNeg("mem"))
    gauge(Metric.MemoryTotal, row.nonNeg("maxmem")?.takeIf { it > 0.0 })
    gauge(Metric.MemoryHost, row.nonNeg("memhost"))

    if (isContainer) {
        gauge(Metric.SwapUsed, row.nonNeg("swap"))
        gauge(Metric.SwapTotal, row.nonNeg("maxswap"))
        gauge(Metric.DiskUsed, row.nonNeg("disk"))
        gauge(Metric.DiskTotal, row.nonNeg("maxdisk")?.takeIf { it > 0.0 })
    } else {
        // Proxmox sets VM `disk` to 0 when the boot-disk usage is unknown; leave 0 out rather than plotting zero.
        gauge(Metric.DiskUsed, row.nonNeg("disk")?.takeIf { it > 0.0 })
        gauge(Metric.DiskTotal, row.nonNeg("maxdisk")?.takeIf { it > 0.0 })
    }

    if (!running) return MetricBatch(gauges, counters)

    gauge(Metric.Cpu, row.nonNeg("cpu"))
    gauge(Metric.PressureCpuSome, row.nonNeg("pressurecpusome"))
    gauge(Metric.PressureCpuFull, row.nonNeg("pressurecpufull"))
    gauge(Metric.PressureIoSome, row.nonNeg("pressureiosome"))
    gauge(Metric.PressureIoFull, row.nonNeg("pressureiofull"))
    gauge(Metric.PressureMemorySome, row.nonNeg("pressurememorysome"))
    gauge(Metric.PressureMemoryFull, row.nonNeg("pressurememoryfull"))

    val pid = row.positiveLong("pid")
    val uptime = row.nonNeg("uptime")
    val life = CounterLife(node = guest.node, pid = pid, startTime = uptime?.let { at - it }, uptime = uptime)

    fun counter(kind: MetricCounter, value: Double?, instance: String? = null) {
        if (value != null) counters += CounterReading(target, kind, instance, at, value, life)
    }

    counter(MetricCounter.NetIn, row.nonNeg("netin"))
    counter(MetricCounter.NetOut, row.nonNeg("netout"))
    counter(MetricCounter.DiskRead, row.nonNeg("diskread"))
    counter(MetricCounter.DiskWrite, row.nonNeg("diskwrite"))

    (row["blockstat"] as? JsonObject)?.forEach { (disk, element) ->
        val stats = element as? JsonObject ?: return@forEach
        if (instanceName(disk) == null) return@forEach
        counter(MetricCounter.DiskRead, stats.nonNeg("rd_bytes"), disk)
        counter(MetricCounter.DiskWrite, stats.nonNeg("wr_bytes"), disk)
        counter(MetricCounter.DiskReadOps, stats.nonNeg("rd_operations"), disk)
        counter(MetricCounter.DiskWriteOps, stats.nonNeg("wr_operations"), disk)
        counter(MetricCounter.DiskReadNanos, stats.nonNeg("rd_total_time_ns"), disk)
        counter(MetricCounter.DiskWriteNanos, stats.nonNeg("wr_total_time_ns"), disk)
    }

    (row["nics"] as? JsonObject)?.forEach { (device, element) ->
        val nic = element as? JsonObject ?: return@forEach
        val instance = nicInstance(device) ?: return@forEach
        counter(MetricCounter.NetIn, nic.nonNeg("netin"), instance)
        counter(MetricCounter.NetOut, nic.nonNeg("netout"), instance)
    }

    return MetricBatch(gauges, counters)
}

/** Parses `GET /nodes/{node}/status` into node gauges at receive time [at] (epoch seconds). Optional fields are absent when omitted. */
fun parseNodeMetrics(node: String, body: String, at: Double, scope: String = ""): MetricBatch {
    val name = pveNodeNameOrNull(node) ?: error("The node name cannot be requested.")
    val root = serverJson(body) as? JsonObject ?: error("The server returned no node status.")
    val row = root["data"] as? JsonObject ?: error("The server returned no node status.")
    if (!at.isFinite()) return MetricBatch()

    val target = MetricTarget.Node(name, scope)
    val gauges = mutableListOf<GaugeReading>()
    fun gauge(metric: Metric, value: Double?) {
        if (value != null) gauges += GaugeReading(MetricKey(target, metric), at, value)
    }

    gauge(Metric.Cpu, row.nonNeg("cpu"))
    gauge(Metric.CpuWait, row.nonNeg("wait"))

    (row["loadavg"] as? JsonArray)?.let { loads ->
        if (loads.size > 0) gauge(Metric.Load1, jsonNonNegative(loads[0]))
        if (loads.size > 1) gauge(Metric.Load5, jsonNonNegative(loads[1]))
        if (loads.size > 2) gauge(Metric.Load15, jsonNonNegative(loads[2]))
    }

    (row["memory"] as? JsonObject)?.let { mem ->
        gauge(Metric.MemoryUsed, mem.nonNeg("used"))
        gauge(Metric.MemoryTotal, mem.nonNeg("total")?.takeIf { it > 0.0 })
        gauge(Metric.MemoryAvailable, mem.nonNeg("available"))
    }

    (row["swap"] as? JsonObject)?.let { swap ->
        gauge(Metric.SwapUsed, swap.nonNeg("used"))
        gauge(Metric.SwapTotal, swap.nonNeg("total"))
    }

    (row["ksm"] as? JsonObject)?.let { ksm ->
        gauge(Metric.KsmShared, ksm.nonNeg("shared"))
    }

    (row["rootfs"] as? JsonObject)?.let { rootfs ->
        gauge(Metric.DiskUsed, rootfs.nonNeg("used"))
        gauge(Metric.DiskTotal, rootfs.nonNeg("total")?.takeIf { it > 0.0 })
    }

    return MetricBatch(gauges)
}

/**
 * Extracts guest and node metrics from an already-parsed cluster [Overview] at receive time [at] (epoch seconds).
 *
 * Non-running guests and templates are skipped. Disk I/O counters are not in `GuestListMetrics` and are left out.
 */
fun parseInventoryMetrics(overview: Overview, at: Double): MetricBatch {
    if (!at.isFinite()) return MetricBatch()
    val gauges = mutableListOf<GaugeReading>()
    val counters = mutableListOf<CounterReading>()

    // The guests of a cluster that did not answer are the last known ones. Their numbers are old, so they are not recorded again.
    val silent = overview.remotes.filter { it.stale }.mapTo(HashSet()) { it.scope }
    for (guest in overview.guests) {
        if (guest.template || guest.status != "running" || guest.scope in silent) continue
        val metrics = guest.metrics ?: continue
        val target = MetricTarget.Guest(guest.resource)

        val cpu = metrics.cpuFraction?.takeIf { it.isFinite() && it >= 0.0 }
        if (cpu != null) {
            gauges += GaugeReading(MetricKey(target, Metric.Cpu), at, cpu)
            val maxCpu = metrics.maxCpu?.takeIf { it.isFinite() && it > 0.0 }
            if (maxCpu != null) {
                gauges += GaugeReading(MetricKey(target, Metric.CpuCores), at, cpu * maxCpu)
            }
        }
        metrics.memoryBytes?.takeIf { it >= 0L }?.let {
            gauges += GaugeReading(MetricKey(target, Metric.MemoryUsed), at, it.toDouble())
        }
        metrics.memoryLimitBytes?.takeIf { it > 0L }?.let {
            gauges += GaugeReading(MetricKey(target, Metric.MemoryTotal), at, it.toDouble())
        }

        val uptime = metrics.uptimeSeconds?.takeIf { it >= 0L }?.toDouble()
        val life = CounterLife(node = guest.node, pid = null, startTime = uptime?.let { at - it }, uptime = uptime)
        metrics.netIn?.takeIf { it >= 0L }?.let {
            counters += CounterReading(target, MetricCounter.NetIn, null, at, it.toDouble(), life)
        }
        metrics.netOut?.takeIf { it >= 0L }?.let {
            counters += CounterReading(target, MetricCounter.NetOut, null, at, it.toDouble(), life)
        }
    }

    for (member in overview.members) {
        val target = MetricTarget.Node(member.name)
        member.cpuFraction?.takeIf { it.isFinite() && it >= 0.0 }?.let {
            gauges += GaugeReading(MetricKey(target, Metric.Cpu), at, it)
        }
        member.memoryBytes?.takeIf { it >= 0L }?.let {
            gauges += GaugeReading(MetricKey(target, Metric.MemoryUsed), at, it.toDouble())
        }
        member.maxMemoryBytes?.takeIf { it > 0L }?.let {
            gauges += GaugeReading(MetricKey(target, Metric.MemoryTotal), at, it.toDouble())
        }
    }
    gauges += datacenterGauges(overview, at)

    return MetricBatch(gauges, counters)
}
