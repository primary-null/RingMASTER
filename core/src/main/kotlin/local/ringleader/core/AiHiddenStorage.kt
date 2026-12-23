package local.ringleader.core

import java.io.IOException

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal fun decodeAiHiddenItems(raw: JsonElement?): Set<AiHiddenItem>? {
    if (raw == null) return emptySet()
    val rows = raw as? JsonArray ?: return null
    if (rows.size > AI_HIDDEN_LIMIT) return null
    val hidden = linkedSetOf<AiHiddenItem>()
    for (entry in rows) {
        val row = entry as? JsonObject ?: return null
        fun string(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val remote = if ("remote" in row) string("remote") ?: return null else null
        val item = try {
            when (row.keys - "remote") {
                setOf("node") -> AiHiddenItem.Node(remote, string("node") ?: return null)
                setOf("kind", "vmid") -> AiHiddenItem.Guest(
                    remote,
                    string("kind")?.let(AiGuestKind::fromApiName) ?: return null,
                    (row["vmid"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null,
                )
                else -> return null
            }
        } catch (failure: IllegalArgumentException) {
            return null
        }
        if (!hidden.add(item)) return null
    }
    return hidden
}

internal fun encodeAiHiddenItems(items: Set<AiHiddenItem>): JsonArray = buildJsonArray {
    for (item in items) add(buildJsonObject {
        item.remote?.let { put("remote", it) }
        when (item) {
            is AiHiddenItem.Node -> put("node", item.name)
            is AiHiddenItem.Guest -> {
                put("kind", item.kind.apiName)
                put("vmid", item.vmid)
            }
        }
    })
}

internal fun AiSharingDocument.changeHiddenItems(profileId: String, items: Set<AiHiddenItem>): AiSharingDocument {
    val entry = connections.singleOrNull { it.profileId == profileId && !it.needsApproval }
        ?: error("This connection is no longer shared.")
    require(validAiHiddenItems(items, entry.kind)) { "Choose up to $AI_HIDDEN_LIMIT valid items." }
    return copy(connections = connections.map { if (it == entry) it.copy(hidden = items) else it })
}

internal fun AiSharingStore.saveHiddenItems(
    profileId: String, items: Set<AiHiddenItem>, stillShared: () -> Boolean,
): Result<AiSharingDocument> = try {
    Result.success(update {
        check(stillShared()) { "This connection is no longer shared." }
        it.changeHiddenItems(profileId, items)
    })
} catch (failure: IOException) {
    Result.failure(IllegalStateException("The hidden items could not be saved."))
} catch (failure: IllegalStateException) {
    Result.failure(IllegalStateException("The hidden items could not be saved."))
} catch (failure: IllegalArgumentException) {
    Result.failure(IllegalArgumentException("Choose up to $AI_HIDDEN_LIMIT valid items."))
}
