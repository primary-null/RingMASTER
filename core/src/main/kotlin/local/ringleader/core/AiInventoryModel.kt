package local.ringleader.core

import java.time.Instant

const val AI_INVENTORY_ROW_LIMIT: Int = 200
const val AI_NAME_MAX_LENGTH: Int = 80
const val AI_DETAIL_TEXT_MAX_LENGTH: Int = 120
const val AI_VMID_MIN: Int = 100
const val AI_VMID_MAX: Int = 999_999_999

internal const val AI_PVE_RESOURCES_PATH = "/api2/json/cluster/resources"
internal const val AI_PDM_RESOURCES_PATH = "/api2/json/resources/list?max-age=0"

/** Guest kind exposed to AI tools, matching the Proxmox API segment names. */
enum class AiGuestKind(val apiName: String) {
    Qemu("qemu"),
    Lxc("lxc");

    companion object {
        fun fromApiName(value: String): AiGuestKind? = entries.firstOrNull { it.apiName == value }
    }
}

/** Normalized guest run state exposed to AI tools. Unrecognized or missing server values map to [Unknown]. */
enum class AiGuestState(val apiName: String) {
    Running("running"),
    Stopped("stopped"),
    Paused("paused"),
    Unknown("unknown");

    companion object {
        fun fromApiName(value: String): AiGuestState? = entries.firstOrNull { it.apiName == value }
    }
}

/** Optional filters applied in memory before the 200-row limit. Name matching is case-insensitive substring. */
data class AiGuestFilters(
    val node: String? = null,
    val state: AiGuestState? = null,
    val kind: AiGuestKind? = null,
    val name: String? = null,
)

/** Fixed failure set for AI inventory reads. Never carries exception text, URLs, secrets, or token IDs. */
enum class AiInventoryFailure(val summary: String) {
    SERVER_UNREACHABLE("The server could not be reached."),
    REFUSED("The server refused this request."),
    NOT_FOUND("The requested resource was not found."),
    ANSWER_NOT_UNDERSTOOD("The server's answer could not be understood."),
}

/** Result of one AI inventory read, always stamped with [readAt]. */
sealed interface AiInventoryResult<out T> {
    val readAt: Instant

    data class Ok<T>(
        val value: T,
        override val readAt: Instant,
    ) : AiInventoryResult<T>

    data class Failed(
        val failure: AiInventoryFailure,
        override val readAt: Instant,
        val certificateProblem: Boolean = false,
    ) : AiInventoryResult<Nothing>
}

/** One node row from `nodes(connection)`. Missing or unreadable metrics stay null. */
data class AiNodeSummary(
    val name: String,
    val remote: String?,
    val online: Boolean?,
    val cpuPercent: Double?,
    val memoryUsedBytes: Long?,
    val memoryTotalBytes: Long?,
    val uptimeSeconds: Long?,
)

/** Bounded, stably ordered node list. [missingRemotes] names unreachable PDM remotes without raw error text. */
data class AiNodeList(
    val nodes: List<AiNodeSummary>,
    val omitted: Int,
    val missingRemotes: List<String> = emptyList(),
)

/** One guest row from `guests(connection, filters)`. Missing or unreadable values stay null. */
data class AiGuestSummary(
    val vmid: Int,
    val name: String?,
    val kind: AiGuestKind,
    val node: String?,
    val remote: String?,
    val state: AiGuestState,
    val template: Boolean?,
    val cpuPercent: Double?,
    val memoryUsedBytes: Long?,
    val memoryTotalBytes: Long?,
)

/** Bounded, stably ordered guest list after filters. [missingRemotes] names unreachable PDM remotes. */
data class AiGuestList(
    val guests: List<AiGuestSummary>,
    val omitted: Int,
    val missingRemotes: List<String> = emptyList(),
)

/** One node's detailed status, limited to safe non-secret status fields. Missing values stay null. */
data class AiNodeDetail(
    val name: String,
    val remote: String?,
    val online: Boolean?,
    val cpuPercent: Double?,
    val cpuCores: Int?,
    val cpuThreads: Int?,
    val cpuSockets: Int?,
    val cpuModel: String?,
    val memoryUsedBytes: Long?,
    val memoryTotalBytes: Long?,
    val rootUsedBytes: Long?,
    val rootTotalBytes: Long?,
    val uptimeSeconds: Long?,
    val loadAverage: List<Double>?,
    val pveVersion: String?,
    val kernelVersion: String?,
)

/** One guest's detailed status, limited to safe non-secret status fields. Missing values stay null. */
data class AiGuestDetail(
    val vmid: Int,
    val name: String?,
    val kind: AiGuestKind,
    val node: String,
    val remote: String?,
    val state: AiGuestState,
    val template: Boolean?,
    val cpus: Int?,
    val cpuPercent: Double?,
    val memoryUsedBytes: Long?,
    val memoryTotalBytes: Long?,
    val diskUsedBytes: Long?,
    val diskTotalBytes: Long?,
    val uptimeSeconds: Long?,
    val networkInBytes: Long?,
    val networkOutBytes: Long?,
    val lock: String?,
    val haState: String?,
)

/**
 * Cancellable read-only inventory service for MCP tools, operating on an already authorised [Connection].
 * Implementations must only issue GET requests for the paths needed and must never swallow cancellation.
 */
interface AiInventoryService {
    suspend fun nodes(connection: Connection): AiInventoryResult<AiNodeList>

    suspend fun guests(
        connection: Connection,
        filters: AiGuestFilters = AiGuestFilters(),
    ): AiInventoryResult<AiGuestList>

    suspend fun nodeStatus(
        connection: Connection,
        node: String,
        remote: String? = null,
    ): AiInventoryResult<AiNodeDetail>

    suspend fun guestStatus(
        connection: Connection,
        kind: AiGuestKind,
        vmid: Int,
        node: String,
        remote: String? = null,
    ): AiInventoryResult<AiGuestDetail>

    suspend fun storage(
        connection: Connection,
        filters: AiStorageFilters = AiStorageFilters(),
    ): AiInventoryResult<AiStorageList> = AiInventoryResult.Failed(AiInventoryFailure.REFUSED, Instant.now())

    /** Cheap single allowed GET (`GET /api2/json/version`) to test whether [connection] answers. */
    suspend fun checkReachability(connection: Connection): AiInventoryResult<Unit> = when (val result = nodes(connection)) {
        is AiInventoryResult.Ok -> AiInventoryResult.Ok(Unit, result.readAt)
        is AiInventoryResult.Failed -> result
    }
}

// Matches Proxmox `REMOTE_ID_SCHEMA` (`SAFE_ID_REGEX`, length 2..32) and also rejects any `..` run.
private val pdmRemoteIdPattern = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{1,31}\\z")

private val pdmNodeStatusPathPattern = Regex(
    "^/api2/json/pve/remotes/([A-Za-z0-9_][A-Za-z0-9._-]{1,31})/nodes/" +
        "([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)/status\\z",
)

private val pdmGuestStatusPathPattern = Regex(
    "^/api2/json/pve/remotes/([A-Za-z0-9_][A-Za-z0-9._-]{1,31})/(qemu|lxc)/([1-9][0-9]{2,8})/status" +
        "(?:\\?node=([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?))?\\z",
)

/** Strict `pve-node` validator bounded to DNS label length (1..63). Refuses traversal, slashes, and encoding. */
fun aiValidNodeNameOrNull(value: String): String? =
    pveNodeNameOrNull(value)?.takeIf { it.length in 1..63 }

/** Strict PDM remote ID validator (`REMOTE_ID_SCHEMA`, 2..32 chars, no `..`, no slash or percent). */
fun aiValidPdmRemoteOrNull(value: String): String? =
    value.takeIf { it.matches(pdmRemoteIdPattern) && ".." !in it }

/**
 * Exact PDM GET path allow-list: the four fixed paths in [PDM_READ_PATHS] plus the two strictly validated
 * PVE-remote status endpoints. Never allows a general prefix, extra query params, or unvalidated segments.
 */
internal fun isAllowedPdmReadPath(path: String): Boolean {
    if (path in PDM_READ_PATHS) return true
    pdmNodeStatusPathPattern.matchEntire(path)?.let { match ->
        return ".." !in match.groupValues[1]
    }
    pdmGuestStatusPathPattern.matchEntire(path)?.let { match ->
        return ".." !in match.groupValues[1]
    }
    return false
}

internal fun aiPveNodeStatusPath(node: String): String? {
    val validNode = aiValidNodeNameOrNull(node) ?: return null
    return "/api2/json/nodes/${encodePathSegment(validNode)}/status"
}

internal fun aiPveGuestStatusPath(kind: AiGuestKind, vmid: Int, node: String): String? {
    if (vmid !in AI_VMID_MIN..AI_VMID_MAX) return null
    val validNode = aiValidNodeNameOrNull(node) ?: return null
    return "/api2/json/nodes/${encodePathSegment(validNode)}/${kind.apiName}/$vmid/status/current"
}

internal fun aiPdmNodeStatusPath(remote: String, node: String): String? {
    val validRemote = aiValidPdmRemoteOrNull(remote) ?: return null
    val validNode = aiValidNodeNameOrNull(node) ?: return null
    val path = "/api2/json/pve/remotes/${encodePathSegment(validRemote)}/nodes/${encodePathSegment(validNode)}/status"
    return path.takeIf(::isAllowedPdmReadPath)
}

internal fun aiPdmGuestStatusPath(remote: String, kind: AiGuestKind, vmid: Int, node: String): String? {
    if (vmid !in AI_VMID_MIN..AI_VMID_MAX) return null
    val validRemote = aiValidPdmRemoteOrNull(remote) ?: return null
    val validNode = aiValidNodeNameOrNull(node) ?: return null
    val path = "/api2/json/pve/remotes/${encodePathSegment(validRemote)}/${kind.apiName}/$vmid/status" +
        "?node=${encodePathSegment(validNode)}"
    return path.takeIf(::isAllowedPdmReadPath)
}

private val invisibleCharTypes = setOf(
    Character.CONTROL.toInt(),
    Character.FORMAT.toInt(),
    Character.SURROGATE.toInt(),
    Character.PRIVATE_USE.toInt(),
    Character.UNASSIGNED.toInt(),
    Character.LINE_SEPARATOR.toInt(),
    Character.PARAGRAPH_SEPARATOR.toInt(),
)

private fun isHiddenCodePoint(cp: Int): Boolean {
    if (Character.isISOControl(cp)) return true
    val type = Character.getType(cp)
    if (type in invisibleCharTypes) return true
    if (type == Character.SPACE_SEPARATOR.toInt() && cp != ' '.code) return true
    return cp in 0xFE00..0xFE0F ||
        cp in 0xE0100..0xE01EF ||
        cp in 0x180B..0x180F ||
        cp == 0x034F ||
        cp == 0x115F ||
        cp == 0x1160 ||
        cp == 0x2800 ||
        cp == 0x3164 ||
        cp == 0xFFA0
}

/** Strips control, format, and invisible characters, trims, and bounds to [maxLength] code points. Blank becomes null. */
fun sanitizeAiServerText(value: String?, maxLength: Int = AI_NAME_MAX_LENGTH): String? {
    if (value.isNullOrEmpty() || maxLength <= 0) return null
    val out = StringBuilder(minOf(value.length, maxLength))
    var kept = 0
    var i = 0
    while (i < value.length && kept < maxLength) {
        val cp = value.codePointAt(i)
        i += Character.charCount(cp)
        if (isHiddenCodePoint(cp)) continue
        if (cp == ' '.code && out.isEmpty()) continue
        out.appendCodePoint(cp)
        kept++
    }
    while (out.isNotEmpty() && out[out.length - 1] == ' ') {
        out.setLength(out.length - 1)
    }
    return out.takeIf { it.isNotEmpty() }?.toString()
}
