package local.ringleader.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal class AiParseException : IllegalStateException("The server's answer could not be understood.")

internal class AiIdentityMismatchException : IllegalStateException("The server answered for a different identity.")

internal data class AiRecordedNode(
    val summary: AiNodeSummary,
    val rootUsedBytes: Long?,
    val rootTotalBytes: Long?,
)

internal data class AiResourceSnapshot(
    val nodes: List<AiRecordedNode>,
    val guests: List<AiGuestSummary>,
    val missingRemotes: List<String>,
    val skippedRows: Int = 0,
    /** Datacenter Manager remotes whose whole resource list was read. */
    val listedRemotes: Set<String> = emptySet(),
)

private val nodeOrder = compareBy<AiNodeSummary>({ it.remote.orEmpty() }, { it.name })
private val guestOrder = compareBy<AiGuestSummary>({ it.remote.orEmpty() }, { it.vmid }, { it.kind.apiName })

private val nodeStatusKnownKeys = setOf(
    "cpu",
    "memory",
    "rootfs",
    "uptime",
    "cpuinfo",
    "loadavg",
    "pveversion",
    "current-kernel",
)

internal fun buildAiNodeList(snapshot: AiResourceSnapshot): AiNodeList {
    val sorted = snapshot.nodes.map { it.summary }.sortedWith(nodeOrder)
    val limited = sorted.take(AI_INVENTORY_ROW_LIMIT)
    return AiNodeList(
        nodes = limited,
        omitted = (sorted.size - limited.size).coerceAtLeast(0),
        missingRemotes = snapshot.missingRemotes.sorted().take(AI_INVENTORY_ROW_LIMIT),
    )
}

internal fun buildAiGuestList(snapshot: AiResourceSnapshot, filters: AiGuestFilters): AiGuestList {
    val filtered = snapshot.guests
        .filter { row -> matchesGuestFilters(row, filters) }
        .sortedWith(guestOrder)
    val limited = filtered.take(AI_INVENTORY_ROW_LIMIT)
    return AiGuestList(
        guests = limited,
        omitted = (filtered.size - limited.size).coerceAtLeast(0),
        missingRemotes = snapshot.missingRemotes.sorted().take(AI_INVENTORY_ROW_LIMIT),
    )
}

internal fun matchesGuestFilters(row: AiGuestSummary, filters: AiGuestFilters): Boolean {
    if (filters.node != null && row.node != filters.node) return false
    if (filters.state != null && row.state != filters.state) return false
    if (filters.kind != null && row.kind != filters.kind) return false
    if (filters.name != null) {
        val rowName = row.name ?: return false
        if (!rowName.contains(filters.name, ignoreCase = true)) return false
    }
    return true
}

internal fun parseAiPveResources(body: String, skipMalformed: Boolean = false): AiResourceSnapshot {
    val rows = dataArray(body)
    val nodes = mutableListOf<AiRecordedNode>()
    val guests = mutableListOf<AiGuestSummary>()
    val seenNodes = HashSet<String>()
    val seenGuests = HashSet<Pair<AiGuestKind, Int>>()
    var skipped = 0
    for (element in rows) {
        val row = element as? JsonObject
        if (row == null) {
            if (!skipMalformed) throw AiParseException()
            skipped++
            continue
        }
        when (jsonString(row, "type")) {
            "node" -> {
                val name = jsonString(row, "node")?.let(::aiValidNodeNameOrNull)
                if (name == null || !seenNodes.add(name)) {
                    if (name != null && !skipMalformed) throw AiParseException()
                    skipped++
                    continue
                }
                nodes += AiRecordedNode(
                    summary = AiNodeSummary(
                        name = name,
                        remote = null,
                        online = parseNodeOnline(jsonString(row, "status")),
                        cpuPercent = jsonFraction(row, "cpu")?.let(::cpuUsagePercent),
                        memoryUsedBytes = jsonWhole(row, "mem"),
                        memoryTotalBytes = jsonPositiveWhole(row, "maxmem"),
                        uptimeSeconds = jsonWhole(row, "uptime"),
                    ),
                    rootUsedBytes = jsonWhole(row, "disk"),
                    rootTotalBytes = jsonPositiveWhole(row, "maxdisk"),
                )
            }
            "qemu", "lxc" -> {
                val kind = if (jsonString(row, "type") == "qemu") AiGuestKind.Qemu else AiGuestKind.Lxc
                val vmid = jsonVmid(row, "vmid")
                if (vmid == null || !seenGuests.add(kind to vmid)) {
                    if (vmid != null && !skipMalformed) throw AiParseException()
                    skipped++
                    continue
                }
                guests += AiGuestSummary(
                    vmid = vmid,
                    name = sanitizeAiServerText(jsonString(row, "name"), AI_NAME_MAX_LENGTH),
                    kind = kind,
                    node = jsonString(row, "node")?.let(::aiValidNodeNameOrNull),
                    remote = null,
                    state = parseGuestState(jsonString(row, "status")),
                    template = jsonOptionalFlag(row, "template"),
                    cpuPercent = jsonFraction(row, "cpu")?.let(::cpuUsagePercent),
                    memoryUsedBytes = jsonWhole(row, "mem"),
                    memoryTotalBytes = jsonPositiveWhole(row, "maxmem"),
                )
            }
            null -> skipped++
        }
    }
    return AiResourceSnapshot(nodes, guests, emptyList(), skipped)
}

/** With [skipMalformed], an odd row is counted and left out, and its remote does not count as listed. */
internal fun parseAiPdmResources(body: String, skipMalformed: Boolean = false): AiResourceSnapshot {
    val groups = dataArray(body)
    val nodes = mutableListOf<AiRecordedNode>()
    val guests = mutableListOf<AiGuestSummary>()
    val seenRemotes = HashSet<String>()
    val missingRemotes = LinkedHashSet<String>()
    val listedRemotes = HashSet<String>()
    var skipped = 0
    for (element in groups) {
        val group = element as? JsonObject
        val remote = group?.let { jsonString(it, "remote") }?.let(::aiValidPdmRemoteOrNull)
        if (group == null || remote == null || !seenRemotes.add(remote)) {
            if (!skipMalformed) throw AiParseException()
            skipped++
            remote?.let(listedRemotes::remove)
            continue
        }
        val errorElement = group["error"]
        if (errorElement != null && errorElement !is JsonNull) {
            // Never copy PDM's raw remote error text (it may carry URLs, IPs, or internal messages).
            missingRemotes += remote
            continue
        }
        val resourcesElement = group["resources"]
        if (resourcesElement == null || resourcesElement is JsonNull) continue
        val resources = resourcesElement as? JsonArray
        if (resources == null) {
            missingRemotes += remote
            continue
        }
        val parsed = parsePdmRemoteResources(remote, resources, skipMalformed)
        if (parsed == null) {
            missingRemotes += remote
        } else {
            nodes += parsed.nodes
            guests += parsed.guests
            skipped += parsed.skippedRows
            if (parsed.skippedRows == 0) listedRemotes += remote
        }
    }
    return AiResourceSnapshot(nodes, guests, missingRemotes.toList(), skipped, listedRemotes)
}

internal fun pdmInventoryNodeNames(resources: JsonArray?): List<String> = resources.orEmpty().mapNotNull { item ->
    val row = item as? JsonObject ?: return@mapNotNull null
    if (jsonString(row, "type") == "pve-node") jsonString(row, "node")?.let(::aiValidNodeNameOrNull) else null
}.distinct()

private fun parsePdmRemoteResources(
    remote: String,
    resources: JsonArray,
    skipMalformed: Boolean,
): AiResourceSnapshot? {
    var skipped = 0
    val nodes = mutableListOf<AiRecordedNode>()
    val guests = mutableListOf<AiGuestSummary>()
    val seenNodes = HashSet<String>()
    val seenGuests = HashSet<Pair<AiGuestKind, Int>>()
    for (element in resources) {
        val row = element as? JsonObject
        if (row == null) {
            if (!skipMalformed) return null
            skipped++
            continue
        }
        when (jsonString(row, "type")) {
            "pve-node" -> {
                val name = jsonString(row, "node")?.let(::aiValidNodeNameOrNull)
                if (name == null || !seenNodes.add(name)) {
                    if (name != null && !skipMalformed) throw AiParseException()
                    if (skipMalformed) skipped++
                    continue
                }
                nodes += AiRecordedNode(
                    summary = AiNodeSummary(
                        name = name,
                        remote = remote,
                        online = parseNodeOnline(jsonString(row, "status")),
                        cpuPercent = jsonFraction(row, "cpu")?.let(::cpuUsagePercent),
                        memoryUsedBytes = jsonWhole(row, "mem"),
                        memoryTotalBytes = jsonPositiveWhole(row, "maxmem"),
                        uptimeSeconds = jsonWhole(row, "uptime"),
                    ),
                    // PDM `PveNodeResource` omits root filesystem usage (`disk`/`maxdisk`).
                    rootUsedBytes = null,
                    rootTotalBytes = null,
                )
            }
            "pve-qemu", "pve-lxc" -> {
                val kind = if (jsonString(row, "type") == "pve-qemu") AiGuestKind.Qemu else AiGuestKind.Lxc
                val vmid = jsonVmid(row, "vmid")
                if (vmid == null || !seenGuests.add(kind to vmid)) {
                    if (vmid != null && !skipMalformed) throw AiParseException()
                    if (skipMalformed) skipped++
                    continue
                }
                guests += AiGuestSummary(
                    vmid = vmid,
                    name = sanitizeAiServerText(jsonString(row, "name"), AI_NAME_MAX_LENGTH),
                    kind = kind,
                    node = jsonString(row, "node")?.let(::aiValidNodeNameOrNull),
                    remote = remote,
                    state = parseGuestState(jsonString(row, "status")),
                    template = jsonOptionalFlag(row, "template"),
                    cpuPercent = jsonFraction(row, "cpu")?.let(::cpuUsagePercent),
                    memoryUsedBytes = jsonWhole(row, "mem"),
                    memoryTotalBytes = jsonPositiveWhole(row, "maxmem"),
                )
            }
        }
    }
    return AiResourceSnapshot(nodes, guests, emptyList(), skipped)
}

internal fun recordedNodeDetail(recorded: AiRecordedNode): AiNodeDetail = AiNodeDetail(
    name = recorded.summary.name,
    remote = recorded.summary.remote,
    online = recorded.summary.online,
    cpuPercent = recorded.summary.cpuPercent,
    cpuCores = null,
    cpuThreads = null,
    cpuSockets = null,
    cpuModel = null,
    memoryUsedBytes = recorded.summary.memoryUsedBytes,
    memoryTotalBytes = recorded.summary.memoryTotalBytes,
    rootUsedBytes = recorded.rootUsedBytes,
    rootTotalBytes = recorded.rootTotalBytes,
    uptimeSeconds = recorded.summary.uptimeSeconds,
    loadAverage = null,
    pveVersion = null,
    kernelVersion = null,
)

internal fun parseAiVersionCheck(body: String) {
    dataObject(body)
}

internal fun parseAiNodeStatus(body: String, node: String, remote: String?): AiNodeDetail {
    val data = dataObject(body)
    verifyOptionalIdentityField(data, "node", node)
    if (data.containsKey("remote") && data["remote"] !is JsonNull) {
        if (remote == null || jsonString(data, "remote") != remote) throw AiIdentityMismatchException()
    }
    if (data.keys.none { it in nodeStatusKnownKeys }) throw AiParseException()
    val memory = data["memory"] as? JsonObject
    val rootfs = data["rootfs"] as? JsonObject
    val cpuinfo = data["cpuinfo"] as? JsonObject
    val kernel = data["current-kernel"] as? JsonObject
    return AiNodeDetail(
        name = node,
        remote = remote,
        online = true,
        cpuPercent = jsonFraction(data, "cpu")?.let(::cpuUsagePercent),
        cpuCores = cpuinfo?.let { jsonPositiveInt(it, "cores") },
        cpuThreads = cpuinfo?.let { jsonPositiveInt(it, "cpus") },
        cpuSockets = cpuinfo?.let { jsonPositiveInt(it, "sockets") },
        cpuModel = cpuinfo?.let { sanitizeAiServerText(jsonString(it, "model"), AI_DETAIL_TEXT_MAX_LENGTH) },
        memoryUsedBytes = memory?.let { jsonWhole(it, "used") },
        memoryTotalBytes = memory?.let { jsonPositiveWhole(it, "total") },
        rootUsedBytes = rootfs?.let { jsonWhole(it, "used") },
        rootTotalBytes = rootfs?.let { jsonPositiveWhole(it, "total") },
        uptimeSeconds = jsonWhole(data, "uptime"),
        loadAverage = parseLoadAverage(data["loadavg"]),
        pveVersion = sanitizeAiServerText(jsonString(data, "pveversion"), AI_DETAIL_TEXT_MAX_LENGTH),
        kernelVersion = kernel?.let { sanitizeAiServerText(jsonString(it, "release"), AI_DETAIL_TEXT_MAX_LENGTH) },
    )
}

internal fun parseAiGuestStatus(
    body: String,
    kind: AiGuestKind,
    vmid: Int,
    node: String,
    remote: String?,
    listed: AiGuestSummary,
): AiGuestDetail {
    val data = dataObject(body)
    val reportedVmid = jsonInteger(data, "vmid") ?: throw AiParseException()
    if (reportedVmid != vmid.toLong()) throw AiIdentityMismatchException()
    if (data.containsKey("type") && data["type"] !is JsonNull) {
        val reportedType = jsonString(data, "type") ?: throw AiIdentityMismatchException()
        val expectedTypes = if (kind == AiGuestKind.Qemu) setOf("qemu", "pve-qemu") else setOf("lxc", "pve-lxc")
        if (reportedType !in expectedTypes) throw AiIdentityMismatchException()
    }
    verifyOptionalIdentityField(data, "node", node)
    if (data.containsKey("remote") && data["remote"] !is JsonNull) {
        if (remote == null || jsonString(data, "remote") != remote) throw AiIdentityMismatchException()
    }
    val rawStatus = jsonString(data, "status") ?: throw AiParseException()
    val state = parseGuestState(rawStatus, jsonString(data, "qmpstatus"))
    val ha = data["ha"] as? JsonObject
    val name = if (data.containsKey("name")) {
        sanitizeAiServerText(jsonString(data, "name"), AI_NAME_MAX_LENGTH)
    } else {
        listed.name
    }
    return AiGuestDetail(
        vmid = vmid,
        name = name,
        kind = kind,
        node = node,
        remote = remote,
        state = state,
        template = jsonOptionalFlag(data, "template") ?: listed.template,
        cpus = jsonPositiveExactInt(data, "cpus"),
        cpuPercent = jsonFraction(data, "cpu")?.let(::cpuUsagePercent),
        memoryUsedBytes = jsonWhole(data, "mem"),
        memoryTotalBytes = jsonPositiveWhole(data, "maxmem"),
        // QEMU does not report guest filesystem usage; only LXC reports rootfs disk bytes.
        diskUsedBytes = if (kind == AiGuestKind.Lxc) jsonWhole(data, "disk") else null,
        diskTotalBytes = jsonPositiveWhole(data, "maxdisk"),
        uptimeSeconds = jsonWhole(data, "uptime"),
        networkInBytes = jsonWhole(data, "netin"),
        networkOutBytes = jsonWhole(data, "netout"),
        lock = sanitizeAiServerText(jsonString(data, "lock"), AI_NAME_MAX_LENGTH),
        haState = ha?.let { sanitizeAiServerText(jsonString(it, "state"), AI_NAME_MAX_LENGTH) },
    )
}

private fun verifyOptionalIdentityField(data: JsonObject, key: String, expected: String) {
    if (!data.containsKey(key) || data[key] is JsonNull) return
    if (jsonString(data, key) != expected) throw AiIdentityMismatchException()
}

private fun dataObject(body: String): JsonObject {
    val data = dataElement(body)
    return data as? JsonObject ?: throw AiParseException()
}

private fun dataArray(body: String): JsonArray {
    val data = dataElement(body)
    return data as? JsonArray ?: throw AiParseException()
}

private fun dataElement(body: String): JsonElement {
    val root = try {
        serverJson(body) as? JsonObject
    } catch (error: IllegalArgumentException) {
        throw AiParseException().apply { initCause(error) }
    } catch (error: AnswerRefusedException) {
        throw AiParseException().apply { initCause(error) }
    } ?: throw AiParseException()
    return root["data"] ?: throw AiParseException()
}

private fun parseNodeOnline(status: String?): Boolean? = when (status) {
    "online" -> true
    "offline" -> false
    else -> null
}

private fun parseGuestState(status: String?, qmpStatus: String? = null): AiGuestState = when {
    status == "paused" -> AiGuestState.Paused
    status == "running" && qmpStatus == "paused" -> AiGuestState.Paused
    status == "running" -> AiGuestState.Running
    status == "stopped" -> AiGuestState.Stopped
    else -> AiGuestState.Unknown
}

private fun parseLoadAverage(element: JsonElement?): List<Double>? {
    val array = element as? JsonArray ?: return null
    if (array.size != 3) return null
    val values = ArrayList<Double>(3)
    for (entry in array) {
        val primitive = entry as? JsonPrimitive ?: return null
        if (primitive.content.any { it.isWhitespace() || it.isISOControl() }) return null
        val number = primitive.doubleOrNull ?: return null
        if (!number.isFinite() || number < 0.0) return null
        values += number
    }
    return values
}

internal fun aiJsonString(row: JsonObject, key: String): String? = jsonString(row, key)

private fun jsonString(row: JsonObject, key: String): String? {
    val value = row[key] as? JsonPrimitive ?: return null
    if (!value.isString) return null
    return value.content
}

// Proxmox's Perl API can send a number as a JSON string, so a plain quoted decimal counts as that number.
private val quotedNumber = Regex("[0-9]{1,19}(\\.[0-9]{1,30})?")

private fun jsonNumber(row: JsonObject, key: String): JsonPrimitive? =
    (row[key] as? JsonPrimitive)?.takeIf { !it.isString || quotedNumber.matches(it.content) }

private fun jsonInteger(row: JsonObject, key: String): Long? {
    val value = jsonNumber(row, key) ?: return null
    val content = value.content
    if (content.any { it == '.' || it == 'e' || it == 'E' }) return null
    return value.longOrNull
}

internal fun aiJsonWhole(row: JsonObject, key: String): Long? = jsonWhole(row, key)

private fun jsonWhole(row: JsonObject, key: String): Long? = jsonInteger(row, key)?.takeIf { it >= 0L }

private fun jsonPositiveWhole(row: JsonObject, key: String): Long? = jsonInteger(row, key)?.takeIf { it > 0L }

private fun jsonPositiveInt(row: JsonObject, key: String): Int? =
    jsonInteger(row, key)?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()

private fun jsonPositiveExactInt(row: JsonObject, key: String): Int? {
    jsonPositiveInt(row, key)?.let { return it }
    val number = jsonFraction(row, key) ?: return null
    if (number < 1.0 || number > Int.MAX_VALUE.toDouble() || number % 1.0 != 0.0) return null
    return number.toInt()
}

private fun jsonVmid(row: JsonObject, key: String): Int? =
    jsonInteger(row, key)?.takeIf { it in AI_VMID_MIN.toLong()..AI_VMID_MAX.toLong() }?.toInt()

private fun jsonFraction(row: JsonObject, key: String): Double? {
    val value = jsonNumber(row, key) ?: return null
    val number = value.doubleOrNull ?: return null
    if (!number.isFinite() || number < 0.0) return null
    return number
}

private fun jsonOptionalFlag(row: JsonObject, key: String): Boolean? {
    val value = row[key] as? JsonPrimitive ?: return null
    if (!value.isString) value.booleanOrNull?.let { return it }
    return when (jsonInteger(row, key)) {
        0L -> false
        1L -> true
        else -> null
    }
}
