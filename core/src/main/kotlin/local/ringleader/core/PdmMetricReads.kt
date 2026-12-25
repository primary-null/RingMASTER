package local.ringleader.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import local.ringleader.core.metrics.MetricBatch
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.parseGuestMetrics
import local.ringleader.core.metrics.parseNodeMetrics

interface PdmReadGateway {
    suspend fun read(connection: Connection): PdmFleetDocument
    /** Reads for charts and the overview, or null when this source has none. A made-up source sends nothing. */
    val metrics: PdmMetricReads? get() = null
}

class LivePdmReadGateway(
    private val client: PdmClient = PdmClient(), override val metrics: PdmMetricReads? = LivePdmMetricReads(),
) : PdmReadGateway {
    override suspend fun read(connection: Connection): PdmFleetDocument {
        requirePdmRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.read(connection) }
    }
}

/** What Datacenter Manager is asked for metrics. Each is one GET; nothing here starts a collection or changes a setting. */
interface PdmMetricReads {
    /** Datacenter Manager's own history, under the names Proxmox VE uses. `hour` makes it collect that cluster first. */
    suspend fun history(connection: Connection, target: MetricTarget, timeframe: String, cf: String): List<HistoryPoint>
    suspend fun guest(connection: Connection, guest: Guest, at: Double): MetricBatch
    suspend fun node(connection: Connection, node: MetricTarget.Node, at: Double): MetricBatch
    suspend fun collection(connection: Connection): List<PdmCollection>
    suspend fun backup(connection: Connection, scope: String): PdmBackupStatus
    suspend fun ceph(connection: Connection): List<PdmCephCluster>
    suspend fun cephSummary(connection: Connection, id: String): PdmCephCluster
}

/** A cluster that hangs holds one of few places, so these reads wait less than others: Datacenter Manager itself waits 5 s. */
private const val PDM_METRIC_TIMEOUT_MS = 10_000

class LivePdmMetricReads(private val client: PdmClient = PdmClient(readTimeoutMs = PDM_METRIC_TIMEOUT_MS)) : PdmMetricReads {
    private suspend fun <T> read(connection: Connection, path: String, parse: (String) -> T): T {
        requirePdmRequest(connection)
        return runInterruptible(Dispatchers.IO) { parse(client.metricRead(connection, path)) }
    }

    override suspend fun history(connection: Connection, target: MetricTarget, timeframe: String, cf: String): List<HistoryPoint> =
        read(connection, pdmHistoryPath(target, timeframe, cf)) { parsePdmHistory(target, it) }

    override suspend fun guest(connection: Connection, guest: Guest, at: Double): MetricBatch {
        require(guest.remote == connection.remoteKey) { "This guest belongs to a different connection." }
        return read(connection, pdmGuestStatusPath(guest)) { parseGuestMetrics(guest, it, at) }
    }

    override suspend fun node(connection: Connection, node: MetricTarget.Node, at: Double): MetricBatch =
        read(connection, pdmNodeStatusPath(node.scope, node.name)) { parseNodeMetrics(node.name, it, at, node.scope) }

    override suspend fun collection(connection: Connection) = read(connection, PDM_COLLECTION_PATH, ::parsePdmCollection)

    override suspend fun backup(connection: Connection, scope: String) =
        read(connection, pdmBackupStatusPath(scope)) { parsePdmBackupStatus(scope, it) }

    override suspend fun ceph(connection: Connection) = read(connection, PDM_CEPH_PATH, ::parsePdmCephClusters)

    override suspend fun cephSummary(connection: Connection, id: String) =
        read(connection, pdmCephSummaryPath(id)) { parsePdmCephSummary(id, it) }
}

/** No answer is near this many rows: a day has 1440, ten years have 570. */
private const val PDM_HISTORY_ROWS = 20_000

private val shared = mapOf("cpu-current" to "cpu", "cpu-max" to "maxcpu", "net-in" to "netin", "net-out" to "netout", "uptime" to "uptime")
private val computer = shared + mapOf(
    "cpu-iowait" to "iowait", "cpu-avg1" to "loadavg", "cpu-avg5" to "loadavg5", "cpu-avg15" to "loadavg15",
    "mem-used" to "memused", "mem-total" to "memtotal", "swap-used" to "swapused", "swap-total" to "swaptotal",
    "disk-used" to "rootused", "disk-total" to "roottotal", "disk-read" to "diskread", "disk-write" to "diskwrite",
)
private val guests = shared + mapOf(
    "mem-used" to "mem", "mem-total" to "maxmem", "disk-used" to "disk", "disk-total" to "maxdisk",
    "disk-read" to "diskread", "disk-write" to "diskwrite",
)
private val stores = mapOf("disk-used" to "used", "disk-total" to "total", "disk-read" to "diskread", "disk-write" to "diskwrite")

/**
 * Datacenter Manager's names on the left, Proxmox VE's on the right, which every chart reads. The left ones are from the
 * Datacenter Manager source; an answer that already uses the right ones is understood too.
 */
internal fun pdmHistoryNames(target: MetricTarget): Map<String, String> = when (target) {
    is MetricTarget.Node -> computer
    is MetricTarget.Guest -> guests
    is MetricTarget.Storage -> stores
    is MetricTarget.Backup -> if (target.store == null) computer else stores
    is MetricTarget.Inside -> emptyMap()
}

/** One history answer: rows with a usable time, rising. A value that is missing or not a number is null, a gap. */
internal fun parsePdmHistory(target: MetricTarget, body: String): List<HistoryPoint> {
    val rows = when (val data = pdmData(body)) {
        null -> return emptyList()
        is JsonArray -> data
        else -> error("Datacenter Manager returned no history.")
    }
    if (rows.size > PDM_HISTORY_ROWS) throw AnswerRefusedException("Datacenter Manager's history answer is too long.")
    val names = pdmHistoryNames(target)
    val known = names.values.toSet()
    return rows.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val time = row.amount("time") ?: return@mapNotNull null
        val values = LinkedHashMap<String, Double?>()
        for ((name, value) in row) {
            val plain = name.replace('_', '-')
            val key = names[plain] ?: plain.takeIf { it in known } ?: continue
            values[key] = values[key] ?: local.ringleader.core.metrics.jsonNonNegative(value)
        }
        HistoryPoint(time, values)
    }.distinctBy { it.time }.sortedBy { it.time }
}
