package local.ringleader.core

import local.ringleader.core.metrics.MetricTarget

/*
 * The Datacenter Manager paths the metrics read, all GET. They have their own allow-list next to [isAllowedPdmReadPath], so what
 * an AI client may ask for does not grow with them. Checked against the Datacenter Manager source, not a live server.
 */

internal const val PDM_COLLECTION_PATH = "/api2/json/remotes/metric-collection/status"
internal const val PDM_CEPH_PATH = "/api2/json/ceph/clusters"
/** What the transport says for a path the server does not have. */
internal const val PDM_NOT_FOUND = "The PDM read returned HTTP 404."

private const val REMOTE = "[A-Za-z0-9_][A-Za-z0-9._-]{1,31}"
private const val NODE = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
private const val GUEST = "(?:qemu|lxc)/[1-9][0-9]{2,8}"
private const val STORE = "[A-Za-z0-9_][A-Za-z0-9._-]{0,99}"
private const val CEPH = "[A-Za-z0-9_][A-Za-z0-9._-]{7,63}"

/** What Datacenter Manager keeps: 1 minute for a day, 30 minutes for a month, 6 hours for a year, a week for ten years. */
internal val pdmTimeframes = listOf("hour", "day", "week", "month", "year", "decade")

private val metricPaths = listOf(
    "pve/remotes/$REMOTE/nodes/$NODE/rrddata",
    "pve/remotes/$REMOTE/nodes/$NODE/storage/$STORE/rrddata",
    "pve/remotes/$REMOTE/$GUEST/rrddata",
    "pbs/remotes/$REMOTE/rrddata",
    "pbs/remotes/$REMOTE/datastore/$STORE/rrddata",
).map { Regex("/api2/json/$it\\?timeframe=(?:${pdmTimeframes.joinToString("|")})&cf=(?:AVERAGE|MAX)") } + listOf(
    Regex("/api2/json/pbs/remotes/$REMOTE/status"),
    Regex("$PDM_CEPH_PATH/$CEPH/summary"),
)

/** Exactly the paths this file builds. The transport refuses anything else before it opens a connection. */
internal fun isPdmMetricPath(path: String): Boolean =
    path == PDM_COLLECTION_PATH || path == PDM_CEPH_PATH || (".." !in path && metricPaths.any { it.matches(path) })

private fun checked(path: String): String {
    check(isPdmMetricPath(path)) { "This name cannot be requested from Datacenter Manager." }
    return path
}

/** The history of one node, guest, storage or backup server, as Datacenter Manager itself keeps it. */
internal fun pdmHistoryPath(target: MetricTarget, timeframe: String, cf: String): String {
    require(timeframe in pdmTimeframes && cf in historyConsolidations) { "Unknown history range." }
    val place = when (target) {
        is MetricTarget.Node -> "pve/remotes/${target.scope}/nodes/${target.name}"
        is MetricTarget.Storage -> "pve/remotes/${target.scope}/nodes/${target.node}/storage/${target.storage}"
        is MetricTarget.Guest -> "pve/remotes/${target.resource.scope}/${pdmGuestKind(target.resource.kind)}/${target.resource.vmid}"
        is MetricTarget.Backup -> "pbs/remotes/${target.scope}" + target.store?.let { "/datastore/$it" }.orEmpty()
        is MetricTarget.Inside -> throw IllegalArgumentException("Datacenter Manager keeps no history of this.")
    }
    return checked("/api2/json/$place/rrddata?timeframe=$timeframe&cf=$cf")
}

internal fun pdmBackupStatusPath(scope: String): String = checked("/api2/json/pbs/remotes/$scope/status")

internal fun pdmCephSummaryPath(id: String): String = checked("$PDM_CEPH_PATH/$id/summary")

/** The live status of a guest. Naming its node spares Datacenter Manager a search through the cluster. */
internal fun pdmGuestStatusPath(guest: Guest): String {
    val path = "/api2/json/pve/remotes/${guest.scope}/${pdmGuestKind(guest.kind)}/${guest.id}/status?node=${guest.node}"
    check(isAllowedPdmReadPath(path)) { "This guest cannot be requested from Datacenter Manager." }
    return path
}

internal fun pdmNodeStatusPath(scope: String, node: String): String {
    val path = "/api2/json/pve/remotes/$scope/nodes/$node/status"
    check(isAllowedPdmReadPath(path)) { "This node cannot be requested from Datacenter Manager." }
    return path
}

private fun pdmGuestKind(kind: String): String = when (kind) {
    "VM" -> "qemu"
    "Container" -> "lxc"
    else -> throw IllegalArgumentException("Unknown guest type.")
}
