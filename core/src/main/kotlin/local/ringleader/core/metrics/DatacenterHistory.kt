package local.ringleader.core.metrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.Overview
import local.ringleader.core.historySeconds

/** How far back a cluster is worth asking to be collected now. Datacenter Manager collects every 10 minutes by itself. */
internal const val DATACENTER_RECENT_SECONDS = 600.0
/** Collecting makes a cluster work, so one is asked at most this often. */
private const val COLLECT_EVERY_SECONDS = 60.0
private const val DATACENTER_READS_AT_ONCE = 3
/** A collection can take five seconds, so one place always stays free for clusters that need none. */
private const val COLLECTIONS_AT_ONCE = 2

/** The cluster [this] belongs to in Datacenter Manager; empty on a direct connection. */
internal val MetricTarget.cluster: String get() = when (this) {
    is MetricTarget.Node -> scope
    is MetricTarget.Guest -> resource.scope
    is MetricTarget.Storage -> scope
    is MetricTarget.Backup -> scope
    is MetricTarget.Inside -> of.cluster
}

/** `day` already has every one-minute value, and unlike `hour` it does not make Datacenter Manager collect. */
internal fun datacenterTimeframe(seconds: Double): String = when (val plain = historyTimeframe(seconds)) {
    "hour" -> "day"
    "year" -> if (seconds > historySeconds("year") + 3600.0) "decade" else "year"
    else -> plain
}

private fun field(name: String): (HistoryPoint) -> Double? = { it.values[name] }

/** What Datacenter Manager's own history has: no pressure, no memory on the host, no ZFS cache. */
internal fun datacenterField(key: MetricKey): ((HistoryPoint) -> Double?)? {
    if (key.instance != null) return null
    val target = key.target
    val common = when (key.metric) {
        Metric.Cpu -> field("cpu")
        Metric.NetIn -> field("netin")
        Metric.NetOut -> field("netout")
        else -> null
    }
    return when (target) {
        is MetricTarget.Storage -> space(key.metric)
        is MetricTarget.Guest -> common ?: when (key.metric) {
            Metric.CpuCores -> cores
            Metric.MemoryUsed -> field("mem")
            Metric.MemoryTotal -> field("maxmem")
            Metric.DiskRead -> field("diskread")
            Metric.DiskWrite -> field("diskwrite")
            Metric.DiskUsed -> if (target.resource.kind == "VM") null else field("disk")
            Metric.DiskTotal -> field("maxdisk")
            else -> null
        }
        is MetricTarget.Node -> common ?: computer(key.metric) ?: if (key.metric == Metric.CpuCores) cores else null
        is MetricTarget.Backup -> when {
            target.store == null -> common ?: computer(key.metric) ?: traffic(key.metric)
            else -> space(key.metric) ?: traffic(key.metric)
        }
        is MetricTarget.Inside -> null
    }
}

private val cores: (HistoryPoint) -> Double? = { row -> row.values["cpu"]?.let { cpu -> row.values["maxcpu"]?.let { cpu * it } } }

private fun space(metric: Metric) = when (metric) {
    Metric.DiskUsed -> field("used")
    Metric.DiskTotal -> field("total")
    else -> null
}

private fun traffic(metric: Metric) = when (metric) {
    Metric.DiskRead -> field("diskread")
    Metric.DiskWrite -> field("diskwrite")
    else -> null
}

private fun computer(metric: Metric) = when (metric) {
    Metric.CpuWait -> field("iowait")
    Metric.Load1 -> field("loadavg")
    Metric.Load5 -> field("loadavg5")
    Metric.Load15 -> field("loadavg15")
    Metric.MemoryUsed -> field("memused")
    Metric.MemoryTotal -> field("memtotal")
    Metric.SwapUsed -> field("swapused")
    Metric.SwapTotal -> field("swaptotal")
    Metric.DiskUsed -> field("rootused")
    Metric.DiskTotal -> field("roottotal")
    else -> null
}

/** What the resource list says about nodes, storage and backup servers now. A cluster that did not answer says nothing. */
internal fun datacenterGauges(overview: Overview, at: Double): List<GaugeReading> = buildList {
    fun gauge(target: MetricTarget, metric: Metric, value: Double?) { if (value != null) add(GaugeReading(MetricKey(target, metric), at, value)) }
    for (remote in overview.remotes) {
        if (remote.stale) continue
        for (node in remote.resources.nodes) {
            if (node.status != "online") continue
            val target = MetricTarget.Node(node.name, remote.scope)
            gauge(target, Metric.Cpu, node.cpu)
            gauge(target, Metric.MemoryUsed, node.memory)
            gauge(target, Metric.MemoryTotal, node.memoryTotal)
        }
        for (storage in remote.resources.storage) {
            if (storage.total == null || instanceName(storage.id) == null) continue
            val target = MetricTarget.Storage(storage.node, storage.id, remote.scope)
            gauge(target, Metric.DiskUsed, storage.used)
            gauge(target, Metric.DiskTotal, storage.total)
        }
        remote.resources.host?.takeIf { it.memoryTotal != null }?.let { host ->
            val target = MetricTarget.Backup(remote.scope)
            gauge(target, Metric.Cpu, host.cpu)
            gauge(target, Metric.MemoryUsed, host.memory)
            gauge(target, Metric.MemoryTotal, host.memoryTotal)
        }
        for (store in remote.resources.stores) {
            if (store.total == null || store.problem != null || instanceName(store.name) == null) continue
            val target = MetricTarget.Backup(remote.scope, store.name)
            gauge(target, Metric.DiskUsed, store.used)
            gauge(target, Metric.DiskTotal, store.total)
        }
    }
}

/**
 * The history Datacenter Manager keeps of every cluster. When the newest minutes are missing, one `hour` read makes it collect
 * that cluster first; everything else is read from what it already has. So a cluster that hangs holds up its own lines for a
 * few seconds and nobody else's. UI dispatcher only.
 */
internal class DatacenterHistory(
    private val read: HistoryRead,
    private val clock: () -> Double,
    /** Why a cluster does not answer Datacenter Manager now, or null when it does. */
    private val silent: (cluster: String) -> String?,
) {
    private class Collected { val busy = Mutex(); var at = Double.NEGATIVE_INFINITY }

    private var clusters = HashMap<String, Collected>()
    private val slots = Semaphore(DATACENTER_READS_AT_ONCE)
    private val collecting = Semaphore(COLLECTIONS_AT_ONCE)
    private val bands = ServerHistoryBands(::named, clock, slots, setOf("hour", "day"))

    /** Says which cluster an error is about: a chart can show several. */
    private suspend fun named(target: MetricTarget, timeframe: String, cf: String): InspectionSection<List<HistoryPoint>> {
        val section = read(target, timeframe, cf)
        return section.error?.let { InspectionSection(error = "${target.cluster}: $it") } ?: section
    }

    /** [recent]: the last minutes are missing. */
    suspend fun history(target: MetricTarget, timeframe: String, recent: Boolean): ServerHistory {
        if (recent && silent(target.cluster) == null && !bands.knows(target, timeframe)) collect(target)
        return bands.history(target, timeframe)
    }

    private suspend fun collect(target: MetricTarget) {
        val cluster = clusters.getOrPut(target.cluster) { Collected() }
        cluster.busy.withLock {
            if (clock() - cluster.at in 0.0..<COLLECT_EVERY_SECONDS) return
            collecting.withPermit {
                slots.withPermit {
                    // Its rows are in the longer answer too. What matters is that the collection has run, or that it was tried.
                    try { read(target, "hour", "AVERAGE") }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { InspectionSection<List<HistoryPoint>>(error = e.message) }
                }
            }
            cluster.at = clock()
        }
    }

    /** A sentence about the clusters among [targets] that do not answer, or null when all do. */
    fun note(targets: Iterable<MetricTarget>): String? {
        val gone = targets.map { it.cluster }.distinct().filter { it.isNotEmpty() }.mapNotNull { name -> silent(name)?.let { name to it } }
        return when (gone.size) {
            0 -> null
            1 -> "${gone[0].first} does not answer, so its newest values are missing. ${gone[0].second}"
            else -> "${gone.joinToString(", ") { it.first }} do not answer, so their newest values are missing."
        }
    }

    fun tidy() = bands.tidy()

    fun clear() { clusters = HashMap(); bands.clear() }
}
