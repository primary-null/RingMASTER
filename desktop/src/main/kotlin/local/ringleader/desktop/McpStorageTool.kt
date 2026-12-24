package local.ringleader.desktop

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import local.ringleader.core.AiStorageFilters
import local.ringleader.core.AiStorageList
import local.ringleader.core.AiStorageSummary
import local.ringleader.core.AiStorageTotals
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.desktop.McpWire.string

internal const val STORAGE_OMITTED_HINT = "Some storages were omitted. Filter by node, remote, or onlyNearlyFull."
internal const val STORAGE_SKIPPED_NOTE = "Some malformed storage rows from the server were skipped."
internal const val STORAGE_UNKNOWN_NOTE =
    "Some storages were left out because their space is unknown. They may also be nearly full."
internal const val STORAGE_TOTALS_NOTE =
    "Several storages can sit on the same disk or pool, so adding them up can count that space more than once."

internal fun parseStorageToolArgs(sharedKind: String, args: JsonObject): AiStorageFilters? {
    val node = args.string("node")
    val remote = args.string("remote")
    if (sharedKind == DIRECT_PVE_KIND && remote != null) return null
    val onlyNearlyFull = if (args.containsKey("onlyNearlyFull")) {
        (args["onlyNearlyFull"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: return null
    } else {
        false
    }
    return AiStorageFilters(node = node, remote = remote, onlyNearlyFull = onlyNearlyFull)
}

internal fun encodeStorageList(list: AiStorageList, readAt: Instant, isPdm: Boolean, reservedBytes: Int = 0): JsonObject {
    val maxBytes = McpWire.MAX_REPLY - reservedBytes
    val encodedRows = list.storages.map(::encodeStorageSummary)
    val full = buildStoragePayload(list, encodedRows, list.omitted, readAt, isPdm)
    if (wireSize(full) <= maxBytes) return full

    // Enforce the 256 KiB reply cap gracefully if many shared storages carry long node lists.
    var low = 0
    var high = encodedRows.size
    var best = buildStoragePayload(list, emptyList(), list.omitted + encodedRows.size, readAt, isPdm)
    while (low <= high) {
        val mid = (low + high) ushr 1
        val extraOmitted = encodedRows.size - mid
        val candidate = buildStoragePayload(list, encodedRows.take(mid), list.omitted + extraOmitted, readAt, isPdm)
        if (wireSize(candidate) <= maxBytes) {
            best = candidate
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return best
}

private fun wireSize(payload: JsonObject): Int = McpWire.bytes(McpWire.reply(McpReply.Result(payload))).size

private fun buildStoragePayload(
    list: AiStorageList,
    rows: List<JsonObject>,
    omitted: Int,
    readAt: Instant,
    isPdm: Boolean,
): JsonObject = buildJsonObject {
    put("readAt", readAt.toString())
    put("omitted", omitted)
    if (omitted > 0) put("filters", STORAGE_OMITTED_HINT)
    put("skippedRows", list.skippedRows)
    if (list.skippedRows > 0) put("skippedNote", STORAGE_SKIPPED_NOTE)
    if (isPdm) put("missingRemotes", JsonArray(list.missingRemotes.map(::JsonPrimitive)))
    put("serverText", LiveMcpHandler.SERVER_TEXT_NOTICE)
    put("missingValues", LiveMcpHandler.MISSING_VALUES_NOTICE)
    if (list.unknownLeftOut > 0) {
        put("unknownLeftOut", list.unknownLeftOut)
        put("unknownNote", STORAGE_UNKNOWN_NOTE)
    }
    put("totals", encodeStorageTotals(list.totals))
    if (list.totals.distinctStorages > 1) put("totalsNote", STORAGE_TOTALS_NOTE)
    put("storages", JsonArray(rows))
}

private fun encodeStorageSummary(storage: AiStorageSummary): JsonObject = buildJsonObject {
    put("name", storage.name)
    putNullableString("node", storage.node)
    put("nodes", buildJsonArray { storage.nodes.forEach { add(JsonPrimitive(it)) } })
    if (storage.omittedNodes > 0) put("omittedNodes", storage.omittedNodes)
    putNullableString("remote", storage.remote)
    putNullableString("type", storage.type)
    putNullableBoolean("shared", storage.shared)
    putNullableString("status", storage.status)
    putNullableLong("usedBytes", storage.usedBytes)
    putNullableLong("totalBytes", storage.totalBytes)
    putNullableDouble("percentUsed", storage.percentUsed)
    putNullableString("level", storage.level?.apiName)
    if (storage.nodesDisagree) put("nodesDisagree", true)
}

private fun encodeStorageTotals(totals: AiStorageTotals): JsonObject = buildJsonObject {
    put("distinctStorages", totals.distinctStorages)
    put("knownStorages", totals.knownStorages)
    put("unknownStorages", totals.unknownStorages)
    put("partial", totals.partial)
    putNullableLong("usedBytes", totals.usedBytes)
    putNullableLong("totalBytes", totals.totalBytes)
    putNullableDouble("percentUsed", totals.percentUsed)
    putNullableString("level", totals.level?.apiName)
    if (totals.note != null) put("note", totals.note)
}

private fun JsonObjectBuilder.putNullableString(key: String, value: String?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}

private fun JsonObjectBuilder.putNullableBoolean(key: String, value: Boolean?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}

private fun JsonObjectBuilder.putNullableLong(key: String, value: Long?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}

private fun JsonObjectBuilder.putNullableDouble(key: String, value: Double?) {
    if (value == null) put(key, JsonNull) else put(key, value)
}
