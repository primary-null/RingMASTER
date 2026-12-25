package local.ringleader.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.metrics.jsonNonNegative

/** Longer lists than this are cut: no cluster is near it, and the answer comes from another computer. */
private const val PDM_ROWS = 20_000

/** One node of a cluster in Datacenter Manager's resource list. Missing numbers stay null. */
data class PdmNode(
    val name: String, val status: String, val cpu: Double? = null, val cores: Double? = null,
    val memory: Double? = null, val memoryTotal: Double? = null, val uptime: Double? = null,
)

/** One storage on one node. A [shared] one is listed once for every node that has it. */
data class PdmStorage(
    val node: String, val id: String, val status: String, val used: Double? = null, val total: Double? = null, val shared: Boolean = false,
)

/** One store of a backup server. [problem] says why its numbers are missing or old. */
data class PdmStore(val name: String, val used: Double? = null, val total: Double? = null, val maintenance: String? = null, val problem: String? = null)

/** The backup server itself, as the resource list describes it. */
data class PdmBackupHost(val cpu: Double? = null, val cores: Double? = null, val memory: Double? = null, val memoryTotal: Double? = null)

/** What the resource list says about one cluster or backup server besides its guests. */
data class PdmResources(
    val nodes: List<PdmNode> = emptyList(), val storage: List<PdmStorage> = emptyList(),
    val stores: List<PdmStore> = emptyList(), val host: PdmBackupHost? = null,
) {
    companion object { val None = PdmResources() }
}

/** A row that is not readable is left out; the others stand. */
internal fun parsePdmResourceRows(rows: JsonArray?): PdmResources {
    if (rows.isNullOrEmpty()) return PdmResources.None
    val nodes = LinkedHashMap<String, PdmNode>()
    val storage = LinkedHashMap<Pair<String, String>, PdmStorage>()
    val stores = LinkedHashMap<String, PdmStore>()
    var host: PdmBackupHost? = null
    for (element in rows.asSequence().take(PDM_ROWS)) {
        val row = element as? JsonObject ?: continue
        when (row.word("type")) {
            "pve-node" -> {
                val name = row.word("node")?.let(::aiValidNodeNameOrNull) ?: continue
                nodes.putIfAbsent(name, PdmNode(
                    name, row.word("status").orEmpty(), row.amount("cpu"), row.size("maxcpu"),
                    row.amount("mem"), row.size("maxmem"), row.amount("uptime"),
                ))
            }
            "pve-storage" -> {
                val node = row.word("node")?.let(::aiValidNodeNameOrNull) ?: continue
                val id = row.word("storage")?.let(::pveStorageIdOrNull) ?: continue
                val shared = (row["shared"] as? JsonPrimitive)?.content in listOf("true", "1")
                storage.putIfAbsent(node to id, PdmStorage(node, id, row.word("status").orEmpty(), row.amount("disk"), row.size("maxdisk"), shared))
            }
            "pbs-datastore" -> {
                val name = row.word("name") ?: continue
                stores.putIfAbsent(name, PdmStore(name, row.amount("disk"), row.size("maxdisk"), row.word("maintenance"), row.word("error")))
            }
            "pbs-node" -> if (host == null) {
                host = PdmBackupHost(row.amount("cpu"), row.size("maxcpu"), row.amount("mem"), row.size("maxmem"))
            }
        }
    }
    return PdmResources(nodes.values.toList(), storage.values.toList(), stores.values.toList(), host)
}

/** A short text of the server that is safe to show: no line breaks, and nothing that hides or reorders characters. */
internal fun pdmText(value: String, most: Int = 240): String? = buildString {
    for (c in value) {
        if (length >= most) break
        when (Character.getType(c).toByte()) {
            Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR ->
                if (isNotEmpty() && last() != ' ') append(' ')
            Character.FORMAT, Character.PRIVATE_USE, Character.UNASSIGNED -> Unit
            else -> append(c)
        }
    }
}.trim().ifEmpty { null }

internal fun JsonObject.word(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::pdmText)
internal fun JsonObject.amount(key: String): Double? = jsonNonNegative(this[key])
/** A size of nothing means the server does not know it. */
internal fun JsonObject.size(key: String): Double? = amount(key)?.takeIf { it > 0.0 }

/** The `data` of an answer, or a readable error. A `null` there is no data. */
internal fun pdmData(body: String): JsonElement? {
    val root = try { serverJson(body) as? JsonObject } catch (e: IllegalArgumentException) { null }
    if (root == null || "data" !in root) error("Datacenter Manager's answer is not readable.")
    return root["data"].takeIf { it !is JsonNull }
}
