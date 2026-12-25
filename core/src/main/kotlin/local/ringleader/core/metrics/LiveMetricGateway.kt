package local.ringleader.core.metrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.NODE_STATUS_NOT_FOUND
import local.ringleader.core.ProxmoxTransport
import local.ringleader.core.boundGuestPath
import local.ringleader.core.directNodeStatusPath
import local.ringleader.core.encodePathSegment
import local.ringleader.core.pveNodeNameOrNull
import local.ringleader.core.requireDirectRequest

internal const val METRICS_EXPORT_PATH = "/api2/json/cluster/metrics/export"
internal const val METRICS_EXPORT_NOT_FOUND = "The server returned HTTP 404."

/** Builds the direct `/cluster/metrics/export` path with integer parameters and an optional single-node filter. */
internal fun metricsExportPath(since: Double?, history: Boolean, node: String? = null): String {
    val params = ArrayList<String>(3)
    params += "history=${if (history) 1 else 0}"
    if (since != null) {
        require(since.isFinite() && since >= 0.0) { "Invalid metrics start time." }
        params += "start-time=${since.toLong()}"
    }
    if (node != null) {
        val validNode = pveNodeNameOrNull(node) ?: throw IllegalArgumentException("The node name cannot be requested.")
        params += "node-list=${encodePathSegment(validNode)}"
    }
    return "$METRICS_EXPORT_PATH?${params.joinToString("&")}"
}

/**
 * Direct-PVE read-only metric gateway backed by [ProxmoxTransport].
 *
 * Errors (403, 404, 501, 400, timeouts, oversize replies) are never swallowed here: the metric engine inspects them to
 * decide between export fallback, permission reporting, and backoff.
 */
class LiveMetricGateway internal constructor(
    private val transport: ProxmoxTransport,
    private val guests: (Connection) -> List<Guest>,
) : MetricGateway {
    constructor(guests: (Connection) -> List<Guest>) : this(ProxmoxTransport(), guests)

    override suspend fun export(
        connection: Connection,
        since: Double?,
        history: Boolean,
        node: String?,
    ): MetricBatch {
        requireDirectRequest(connection)
        val path = metricsExportPath(since, history, node)
        val body = runInterruptible(Dispatchers.IO) {
            transport.direct(connection, path, missing = METRICS_EXPORT_NOT_FOUND)
        }
        return parseMetricsExport(body, connection.remoteKey, guests(connection))
    }

    override suspend fun guest(connection: Connection, guest: Guest, at: Double): MetricBatch {
        val path = boundGuestPath(connection, guest)
        val body = runInterruptible(Dispatchers.IO) { transport.direct(connection, path) }
        return parseGuestMetrics(guest, body, at)
    }

    override suspend fun node(connection: Connection, node: String, at: Double): MetricBatch {
        val path = directNodeStatusPath(connection, connection.remoteKey, node, "")
        val body = runInterruptible(Dispatchers.IO) {
            transport.direct(connection, path, missing = NODE_STATUS_NOT_FOUND)
        }
        return parseNodeMetrics(node, body, at)
    }
}
