package local.ringleader.core

import java.net.URLDecoder

internal const val AI_PDM_TASKS_PATH = "/api2/json/remotes/tasks/list"
internal const val AI_BACKUP_SCHEDULE_PATH = "/api2/json/cluster/backup-info/not-backed-up"
internal const val AI_TASK_LOG_BYTES = 256 * 1024
internal const val AI_BACKUP_LOG_LINES = 500
internal const val AI_TASK_SCAN_LIMIT = 200

private const val NODE = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
private const val REMOTE = "[A-Za-z0-9_][A-Za-z0-9._-]{1,31}"
private const val VMID = "[1-9][0-9]{2,8}"
private const val LIST_QUERY = "since=[0-9]{1,12}&limit=200"
private val nodeTasksRoute = Regex(
    "/api2/json/nodes/$NODE/tasks\\?$LIST_QUERY&source=all(?:&errors=1)?(?:&vmid=$VMID|&typefilter=vzdump)?",
)
private val nodeAuditRoute = Regex("/api2/json/access/permissions\\?path=%2Fnodes%2F$NODE")
private val taskReadRoute = Regex(
    "/api2/json/nodes/($NODE)/tasks/((?:[A-Za-z0-9._~-]|%[0-9A-F]{2}){1,768})/(status|log\\?start=([0-9]{1,10})&limit=([0-9]{1,4}))",
)
private val pdmTasksRoute = Regex(
    "$AI_PDM_TASKS_PATH\\?$LIST_QUERY(?:&errors=true)?(?:&node=$NODE)?(?:&remote=($REMOTE)(?:&vmid=$VMID)?)?",
)

internal fun aiNodeAuditPath(node: String) = "/api2/json/access/permissions?path=%2Fnodes%2F$node"

internal fun aiPveTasksPath(node: String, since: Long, onlyFailed: Boolean, vmid: Int?, backup: Boolean) =
    "/api2/json/nodes/$node/tasks?since=$since&limit=$AI_TASK_SCAN_LIMIT&source=all" +
        (if (onlyFailed) "&errors=1" else "") + (vmid?.let { "&vmid=$it" } ?: "") + (if (backup) "&typefilter=vzdump" else "")

internal fun aiPdmTasksPath(since: Long, filters: AiTaskFilters): String = buildString {
    append("$AI_PDM_TASKS_PATH?since=$since&limit=$AI_TASK_SCAN_LIMIT")
    if (filters.onlyFailed) append("&errors=true")
    filters.node?.let { append("&node=$it") }
    filters.remote?.let { append("&remote=$it") }
    if (filters.remote != null) filters.vmid?.let { append("&vmid=$it") }
}

internal fun isAiPdmTaskReadPath(path: String): Boolean =
    pdmTasksRoute.matchEntire(path)?.groupValues?.get(1)?.let { ".." !in it } == true

internal fun isAiPveTaskReadPath(path: String): Boolean {
    if (path == AI_BACKUP_SCHEDULE_PATH || nodeTasksRoute.matches(path) || nodeAuditRoute.matches(path)) return true
    val match = taskReadRoute.matchEntire(path) ?: return false
    val (node, segment, operation, start, limit) = match.destructured
    val upid = URLDecoder.decode(segment, Charsets.UTF_8)
    if (parseAiPveUpid(upid)?.node != node || encodePathSegment(upid) != segment) return false
    return operation == "status" ||
        (start.toIntOrNull() != null && limit.toIntOrNull() in 1..AI_BACKUP_LOG_LINES)
}

/** Keep the UPID, which can contain a token name, out of diagnostics as well as replies. */
internal fun aiTaskTracePath(path: String): String? = taskReadRoute.matchEntire(path)?.let {
    "/api2/json/nodes/${it.groupValues[1]}/tasks/<redacted>/${it.groupValues[3].substringBefore('?')}"
}

internal fun parseAiPveUpid(upid: String): ServerUpid? {
    if (upid.length > 256 || upid.any { it !in '!'..'~' || it in "/\\%?#" }) return null
    val parsed = parseServerUpid(upid) ?: return null
    return parsed.takeIf { aiValidNodeNameOrNull(it.node) != null }
}
