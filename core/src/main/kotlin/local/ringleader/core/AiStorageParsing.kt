package local.ringleader.core

import java.math.BigDecimal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal data class AiRawStorageRow(
    val name: String,
    val node: String,
    val remote: String?,
    val type: String?,
    val shared: Boolean?,
    val status: String?,
    val usedBytes: Long?,
    val totalBytes: Long?,
)

internal data class AiStorageSnapshot(
    val rows: List<AiRawStorageRow>,
    val onlineNodes: Set<Pair<String?, String>>,
    val missingRemotes: List<String>,
    val skippedRows: Int,
)

private data class DistinctStorageEntry(
    val summary: AiStorageSummary,
    val allNodes: Set<String>,
)

private val storageOrder = compareBy<AiStorageSummary>(
    { it.remote.orEmpty() },
    { it.name },
    { it.node.orEmpty() },
)

private val quotedDecimal = Regex("[0-9]{1,19}(\\.[0-9]{1,30})?")
private val pveOtherResourceTypes = setOf("node", "qemu", "lxc", "pool", "sdn")
private val pdmOtherResourceTypes = setOf("pve-node", "pve-qemu", "pve-lxc", "pbs-node", "pbs-datastore", "pve-sdn")

internal fun parseAiPveStorage(body: String): AiStorageSnapshot {
    val elements = storageDataArray(body)
    val rows = mutableListOf<AiRawStorageRow>()
    val indexByKey = HashMap<Triple<String?, String, String>, Int>()
    val onlineNodes = HashSet<Pair<String?, String>>()
    var skipped = 0
    for (element in elements) {
        val row = element as? JsonObject
        if (row == null) {
            skipped++
            continue
        }
        val type = storageString(row, "type")
        if (type == null) {
            skipped++
            continue
        }
        when (type) {
            "node" -> {
                val nodeName = storageString(row, "node")?.let(::aiValidNodeNameOrNull)
                if (nodeName != null && storageString(row, "status") == "online") {
                    onlineNodes += (null to nodeName)
                }
            }
            "storage" -> {
                val parsed = parseStorageRow(row, remote = null)
                if (parsed == null) {
                    skipped++
                } else {
                    skipped += recordStorageRow(rows, indexByKey, parsed)
                }
            }
            in pveOtherResourceTypes -> Unit
            else -> Unit
        }
    }
    return AiStorageSnapshot(rows, onlineNodes, emptyList(), skipped)
}

internal fun parseAiPdmStorage(body: String): AiStorageSnapshot {
    val groups = storageDataArray(body)
    val rows = mutableListOf<AiRawStorageRow>()
    val indexByKey = HashMap<Triple<String?, String, String>, Int>()
    val onlineNodes = HashSet<Pair<String?, String>>()
    val seenRemotes = HashSet<String>()
    val missingRemotes = LinkedHashSet<String>()
    var skipped = 0
    for (element in groups) {
        val group = element as? JsonObject
        if (group == null) {
            skipped++
            continue
        }
        val remote = storageString(group, "remote")?.let(::aiValidPdmRemoteOrNull)
        if (remote == null || !seenRemotes.add(remote)) {
            skipped++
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
        for (item in resources) {
            val row = item as? JsonObject
            if (row == null) {
                skipped++
                continue
            }
            val type = storageString(row, "type")
            if (type == null) {
                skipped++
                continue
            }
            when (type) {
                "pve-node" -> {
                    val nodeName = storageString(row, "node")?.let(::aiValidNodeNameOrNull)
                    if (nodeName != null && storageString(row, "status") == "online") {
                        onlineNodes += (remote to nodeName)
                    }
                }
                "pve-storage" -> {
                    val parsed = parseStorageRow(row, remote = remote)
                    if (parsed == null) {
                        skipped++
                    } else {
                        skipped += recordStorageRow(rows, indexByKey, parsed)
                    }
                }
                in pdmOtherResourceTypes -> Unit
                else -> Unit
            }
        }
    }
    return AiStorageSnapshot(rows, onlineNodes, missingRemotes.toList(), skipped)
}

internal fun buildAiStorageList(
    snapshot: AiStorageSnapshot,
    filters: AiStorageFilters = AiStorageFilters(),
): AiStorageList {
    val distinct = buildDistinctEntries(snapshot)
    val matching = distinct
        .filter { entry -> matchesStorageFilters(entry, filters) }
        .map { it.summary }
        .sortedWith(storageOrder)
    val unknownLeftOut = if (filters.onlyNearlyFull) {
        distinct.count { it.summary.level == null && matchesStorageFilters(it, filters.copy(onlyNearlyFull = false)) }
    } else {
        0
    }
    val limited = matching.take(AI_INVENTORY_ROW_LIMIT)
    val missingRemotes = snapshot.missingRemotes.sorted().take(AI_INVENTORY_ROW_LIMIT)
    val totals = buildTotals(matching, filters, snapshot)
    return AiStorageList(
        storages = limited,
        omitted = (matching.size - limited.size).coerceAtLeast(0),
        skippedRows = snapshot.skippedRows,
        totals = totals,
        missingRemotes = missingRemotes,
        unknownLeftOut = unknownLeftOut,
    )
}

private fun parseStorageRow(row: JsonObject, remote: String?): AiRawStorageRow? {
    val name = sanitizeAiServerText(storageString(row, "storage"), AI_NAME_MAX_LENGTH) ?: return null
    val node = storageString(row, "node")?.let(::aiValidNodeNameOrNull) ?: return null
    val pluginType = sanitizeAiServerText(storageString(row, "plugintype"), AI_STORAGE_FIELD_MAX_LENGTH)
    val status = sanitizeAiServerText(storageString(row, "status"), AI_STORAGE_FIELD_MAX_LENGTH)
    val shared = storageOptionalFlag(row, "shared")
    val (used, total) = parseStorageSpace(row)
    return AiRawStorageRow(
        name = name,
        node = node,
        remote = remote,
        type = pluginType,
        shared = shared,
        status = status,
        usedBytes = used,
        totalBytes = total,
    )
}

private fun parseStorageSpace(row: JsonObject): Pair<Long?, Long?> {
    val rawDisk = storageExactWhole(row, "disk")
    val rawMaxDisk = storageExactWhole(row, "maxdisk")
    // Proxmox reports maxdisk = 0 (often with disk = 0) when a storage is inactive or unmeasured.
    if (rawMaxDisk != null && rawMaxDisk == 0L) return null to null
    // Used larger than total is inconsistent; keep both unknown instead of guessing or clamping.
    if (rawDisk != null && rawMaxDisk != null && rawDisk > rawMaxDisk) return null to null
    return rawDisk to rawMaxDisk
}

private fun recordStorageRow(
    rows: MutableList<AiRawStorageRow>,
    indexByKey: MutableMap<Triple<String?, String, String>, Int>,
    parsed: AiRawStorageRow,
): Int {
    val key = Triple(parsed.remote, parsed.node, parsed.name)
    val existingIndex = indexByKey[key]
    if (existingIndex == null) {
        indexByKey[key] = rows.size
        rows += parsed
        return 0
    }
    val existing = rows[existingIndex]
    val numbersDiffer = existing.usedBytes != parsed.usedBytes || existing.totalBytes != parsed.totalBytes
    val sharedDiffers = existing.shared != parsed.shared
    if (numbersDiffer || sharedDiffers) {
        rows[existingIndex] = existing.copy(
            shared = if (sharedDiffers) null else existing.shared,
            usedBytes = if (numbersDiffer) null else existing.usedBytes,
            totalBytes = if (numbersDiffer) null else existing.totalBytes,
        )
    }
    return 1
}

private fun buildDistinctEntries(snapshot: AiStorageSnapshot): List<DistinctStorageEntry> {
    val entries = mutableListOf<DistinctStorageEntry>()
    val sharedRows = snapshot.rows.filter { it.shared == true }
    val localRows = snapshot.rows.filter { it.shared != true }

    for ((_, group) in sharedRows.groupBy { it.remote to it.name }) {
        val ordered = group.sortedBy { it.node }
        val allNodes = ordered.map { it.node }
        fun isOnline(row: AiRawStorageRow) = (row.remote to row.node) in snapshot.onlineNodes
        val complete = ordered.filter { it.usedBytes != null && it.totalBytes != null }
        val anySample = ordered.filter { it.usedBytes != null || it.totalBytes != null }
        val shown = complete.firstOrNull(::isOnline)
            ?: complete.firstOrNull()
            ?: anySample.firstOrNull(::isOnline)
            ?: anySample.firstOrNull()
            ?: ordered.firstOrNull(::isOnline)
            ?: ordered.first()
        val disagree = anySample.map { it.usedBytes to it.totalBytes }.toSet().size > 1
        val mergedStatus = mergeSharedStatus(ordered)
        val mergedType = shown.type ?: ordered.firstNotNullOfOrNull { it.type }
        val limitedNodes = allNodes.take(AI_STORAGE_NODE_LIMIT)
        val (percent, level) = computeUsage(shown.usedBytes, shown.totalBytes)
        entries += DistinctStorageEntry(
            summary = AiStorageSummary(
                name = shown.name,
                node = if (allNodes.size == 1) allNodes.single() else null,
                nodes = limitedNodes,
                remote = shown.remote,
                type = mergedType,
                shared = true,
                status = mergedStatus,
                usedBytes = shown.usedBytes,
                totalBytes = shown.totalBytes,
                percentUsed = percent,
                level = level,
                nodesDisagree = disagree,
                omittedNodes = (allNodes.size - limitedNodes.size).coerceAtLeast(0),
            ),
            allNodes = allNodes.toSet(),
        )
    }

    for (row in localRows) {
        val (percent, level) = computeUsage(row.usedBytes, row.totalBytes)
        entries += DistinctStorageEntry(
            summary = AiStorageSummary(
                name = row.name,
                node = row.node,
                nodes = listOf(row.node),
                remote = row.remote,
                type = row.type,
                shared = row.shared,
                status = row.status,
                usedBytes = row.usedBytes,
                totalBytes = row.totalBytes,
                percentUsed = percent,
                level = level,
                nodesDisagree = false,
                omittedNodes = 0,
            ),
            allNodes = setOf(row.node),
        )
    }
    return entries
}

private fun mergeSharedStatus(ordered: List<AiRawStorageRow>): String? {
    val distinct = ordered.mapNotNull { it.status }.distinct()
    return when {
        distinct.isEmpty() -> null
        distinct.size == 1 -> distinct.single()
        "available" in distinct -> "partial"
        else -> "mixed"
    }
}

private fun computeUsage(usedBytes: Long?, totalBytes: Long?): Pair<Double?, AiStorageLevel?> {
    if (usedBytes == null || totalBytes == null || usedBytes < 0L || totalBytes <= 0L || usedBytes > totalBytes) {
        return null to null
    }
    val fraction = usedFraction(usedBytes, totalBytes) ?: return null to null
    val level = fillLevel(usedBytes, totalBytes)?.toAiStorageLevel()
    return (fraction * 100.0) to level
}

private fun matchesStorageFilters(entry: DistinctStorageEntry, filters: AiStorageFilters): Boolean {
    if (filters.node != null && filters.node !in entry.allNodes) return false
    if (filters.remote != null && entry.summary.remote != filters.remote) return false
    if (filters.onlyNearlyFull) {
        val level = entry.summary.level ?: return false
        if (level != AiStorageLevel.High && level != AiStorageLevel.Critical) return false
    }
    return true
}

private fun buildTotals(
    matching: List<AiStorageSummary>,
    filters: AiStorageFilters,
    snapshot: AiStorageSnapshot,
): AiStorageTotals {
    val known = matching.filter { it.usedBytes != null && it.totalBytes != null }
    val unknownCount = matching.size - known.size
    val relevantMissingRemote = if (filters.remote == null) {
        snapshot.missingRemotes.isNotEmpty()
    } else {
        filters.remote in snapshot.missingRemotes
    }
    val hasSkipped = snapshot.skippedRows > 0
    var sumUsed = 0L
    var sumTotal = 0L
    var overflow = false
    for (row in known) {
        try {
            sumUsed = Math.addExact(sumUsed, row.usedBytes!!)
            sumTotal = Math.addExact(sumTotal, row.totalBytes!!)
        } catch (error: ArithmeticException) {
            overflow = true
            break
        }
    }
    val partial = unknownCount > 0 || hasSkipped || relevantMissingRemote || overflow
    if (partial) {
        val reasons = buildList {
            if (unknownCount > 0) add("some storages have unknown space")
            if (hasSkipped) add("malformed rows were skipped")
            if (relevantMissingRemote) add("some remotes could not be reached")
            if (overflow) add("byte totals exceeded the supported range")
        }
        return AiStorageTotals(
            distinctStorages = matching.size,
            knownStorages = known.size,
            unknownStorages = unknownCount,
            partial = true,
            usedBytes = null,
            totalBytes = null,
            percentUsed = null,
            level = null,
            note = "Partial: ${reasons.joinToString("; ")}.",
        )
    }
    val (percent, level) = if (sumTotal > 0L) computeUsage(sumUsed, sumTotal) else (null to null)
    return AiStorageTotals(
        distinctStorages = matching.size,
        knownStorages = known.size,
        unknownStorages = 0,
        partial = false,
        usedBytes = sumUsed,
        totalBytes = sumTotal,
        percentUsed = percent,
        level = level,
        note = null,
    )
}

private fun storageDataArray(body: String): JsonArray {
    val root = try {
        serverJson(body) as? JsonObject
    } catch (error: IllegalArgumentException) {
        throw AiParseException().apply { initCause(error) }
    } catch (error: AnswerRefusedException) {
        throw AiParseException().apply { initCause(error) }
    } ?: throw AiParseException()
    val data: JsonElement = root["data"] ?: throw AiParseException()
    return data as? JsonArray ?: throw AiParseException()
}

private fun storageString(row: JsonObject, key: String): String? {
    val value = row[key] as? JsonPrimitive ?: return null
    if (!value.isString) return null
    return value.content
}

private fun storageExactWhole(row: JsonObject, key: String): Long? {
    val primitive = row[key] as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    val content = primitive.content
    if (!quotedDecimal.matches(content)) return null
    if ('.' !in content) return content.toLongOrNull()?.takeIf { it >= 0L }
    return try {
        BigDecimal(content).longValueExact().takeIf { it >= 0L }
    } catch (error: ArithmeticException) {
        null
    } catch (error: NumberFormatException) {
        null
    }
}

private fun storageOptionalFlag(row: JsonObject, key: String): Boolean? {
    val value = row[key] as? JsonPrimitive ?: return null
    if (value is JsonNull) return null
    if (!value.isString) value.booleanOrNull?.let { return it }
    return when (storageExactWhole(row, key)) {
        0L -> false
        1L -> true
        else -> null
    }
}
