package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import local.ringleader.core.ResourceId
import local.ringleader.core.pdmScopeOrNull
import local.ringleader.core.profileFile
import local.ringleader.desktop.ConfigSchemas
import local.ringleader.desktop.SaveStatus
import local.ringleader.desktop.metrics.MetricTimePreset

internal const val MAX_SAVED_SETS = 50
internal const val MAX_SET_NAME_LENGTH = 60
private const val SET_STORE_VERSION = 1
private const val TARGET_GUEST = "guest"
private const val TARGET_NODE = "node"
private val validGuestKinds = setOf("VM", "Container")
private val setJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

/** One saved guest or node reference inside a [SavedMetricSet]. Holds no secrets and no server origin. */
data class SavedMetricTarget(
    val type: String,
    val scope: String = "",
    val kind: String = "",
    val vmid: Int = 0,
    val name: String = "",
) {
    fun toFleetTarget(remote: String): FleetTarget? = when (type) {
        TARGET_GUEST -> if (kind in validGuestKinds && vmid > 0 && remote.isNotBlank()) {
            FleetTarget.GuestTarget(ResourceId(remote, scope, kind, vmid))
        } else null
        TARGET_NODE -> if (name.isNotBlank()) FleetTarget.NodeTarget(name, scope) else null
        else -> null
    }

    companion object {
        fun from(target: FleetTarget): SavedMetricTarget = when (target) {
            is FleetTarget.GuestTarget -> SavedMetricTarget(
                type = TARGET_GUEST,
                scope = target.resource.scope,
                kind = target.resource.kind,
                vmid = target.resource.vmid,
            )
            is FleetTarget.NodeTarget -> SavedMetricTarget(
                type = TARGET_NODE,
                scope = target.scope,
                name = target.name,
            )
        }
    }
}

/** One saved Metrics page preset: name, metric, chosen guests/nodes, and time range. */
data class SavedMetricSet(
    val id: String,
    val name: String,
    val metric: FleetMetric,
    val targets: List<SavedMetricTarget>,
    val range: MetricTimePreset?,
    val customFrom: Double? = null,
    val customTo: Double? = null,
)

/** Outcome of saving a set: either the stored [set] or a plain-English [error]. */
data class SaveSetOutcome(
    val set: SavedMetricSet? = null,
    val error: String? = null,
)

/** Null when [name] is valid (1 to 60 printable characters). */
internal fun savedSetNameError(name: String): String? {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return "Enter a name for this set."
    if (trimmed.length > MAX_SET_NAME_LENGTH) return "Use at most $MAX_SET_NAME_LENGTH characters."
    if (trimmed.any { it.isISOControl() || it == '\u007f' }) return "Use printable characters only."
    return null
}

internal fun fleetSetsFile(): Path = profileFile().resolveSibling("metric-sets.json")

/**
 * Saved metric sets stored per server connection in `metric-sets.json` beside `profiles.json`.
 * Cleared automatically by [local.ringleader.desktop.AppData.clearAll].
 *
 * A missing file starts empty. A damaged or newer-schema file is left untouched and saving is blocked.
 */
class FleetSetStore(private val file: Path = fleetSetsFile()) {
    private var blockedMessage: String? = null
    private var slots: LinkedHashMap<String, Bucket> = linkedMapOf()
    private var extras: JsonObject = buildJsonObject { }

    var byConnection by mutableStateOf(load())
        private set

    val blocked: String? get() = blockedMessage

    fun list(connectionKey: String): List<SavedMetricSet> = byConnection[connectionKey].orEmpty()

    fun save(
        connectionKey: String,
        name: String,
        metric: FleetMetric,
        targets: List<FleetTarget>,
        preset: MetricTimePreset?,
        customFrom: Double? = null,
        customTo: Double? = null,
    ): SaveSetOutcome {
        refuse()?.let { return SaveSetOutcome(error = it) }
        if (!connectionKeyOk(connectionKey)) return SaveSetOutcome(error = "Connect to a server before saving a set.")
        savedSetNameError(name)?.let { return SaveSetOutcome(error = it) }
        val cleanName = name.trim()
        val current = list(connectionKey)
        if (current.size >= MAX_SAVED_SETS) {
            return SaveSetOutcome(error = "At most $MAX_SAVED_SETS saved sets per server.")
        }
        if (current.any { it.name.equals(cleanName, ignoreCase = true) }) {
            return SaveSetOutcome(error = "A saved set with that name already exists.")
        }
        val boundedTargets = targets.take(MAX_COMPARISON_TARGETS).map(SavedMetricTarget::from)
        val hasCustom = preset == null && customFrom != null && customTo != null &&
            customFrom.isFinite() && customTo.isFinite() && customTo > customFrom
        val entry = SavedMetricSet(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            metric = metric,
            targets = boundedTargets,
            range = preset ?: if (hasCustom) null else MetricTimePreset.Min30,
            customFrom = if (hasCustom) customFrom else null,
            customTo = if (hasCustom) customTo else null,
        )
        replace(connectionKey, current + entry)
        return SaveSetOutcome(set = entry)
    }

    fun rename(connectionKey: String, id: String, newName: String): String? {
        refuse()?.let { return it }
        if (!connectionKeyOk(connectionKey)) return "This saved set cannot be renamed."
        savedSetNameError(newName)?.let { return it }
        val cleanName = newName.trim()
        val current = list(connectionKey)
        if (current.none { it.id == id }) return "This saved set is no longer there."
        if (current.any { it.id != id && it.name.equals(cleanName, ignoreCase = true) }) {
            return "A saved set with that name already exists."
        }
        replace(connectionKey, current.map { if (it.id == id) it.copy(name = cleanName) else it })
        return null
    }

    fun delete(connectionKey: String, id: String): String? {
        refuse()?.let { return it }
        if (!connectionKeyOk(connectionKey)) return "This saved set cannot be deleted."
        val current = list(connectionKey)
        if (current.none { it.id == id }) return null
        replace(connectionKey, current.filterNot { it.id == id })
        return null
    }

    /** Reloads from disk (for example after Clear all data). */
    fun reload() {
        byConnection = load()
    }

    private fun replace(connectionKey: String, sets: List<SavedMetricSet>) {
        if (refuse() != null) return
        val existing = (slots[connectionKey] as? Bucket.Rows)?.rows.orEmpty()
        val opaque = existing.filterIsInstance<SetRow.Opaque>()
        if (sets.isEmpty() && opaque.isEmpty()) {
            slots.remove(connectionKey)
        } else {
            slots[connectionKey] = Bucket.Rows(sets.map { SetRow.Known(it) } + opaque)
        }
        byConnection = knownMap()
        persist()
    }

    private fun refuse(): String? {
        val message = blockedMessage ?: return null
        SaveStatus.notice(message)
        return message
    }

    private fun persist() {
        if (blockedMessage != null) return
        try {
            val parent = file.parent ?: error("The saved sets file has no folder.")
            Files.createDirectories(parent)
            val temp = Files.createTempFile(parent, "metric-sets-", ".tmp")
            try {
                FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                    ch.write(ByteBuffer.wrap(encodeSets(slots, extras).toByteArray(Charsets.UTF_8)))
                    ch.force(true)
                }
                try {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (unsupported: AtomicMoveNotSupportedException) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (error: IOException) {
            SaveStatus.report("Saved metric sets", error)
        } catch (error: IllegalStateException) {
            SaveStatus.report("Saved metric sets", error)
        }
    }

    private fun load(): Map<String, List<SavedMetricSet>> {
        blockedMessage = null
        slots = linkedMapOf()
        extras = buildJsonObject { }
        if (!Files.isRegularFile(file)) return emptyMap()
        val text = try {
            Files.readString(file)
        } catch (error: IOException) {
            return block(SETS_UNREADABLE)
        }
        val root = try {
            setJson.parseToJsonElement(text) as? JsonObject
        } catch (error: SerializationException) {
            null
        } catch (error: IllegalArgumentException) {
            null
        } ?: return block(SETS_UNREADABLE)
        val version = root["version"]?.jsonPrimitive?.intOrNull
        if (!root.containsKey("version") || version == null || version < 1) return block(SETS_UNSUPPORTED)
        if (ConfigSchemas.newer(file, version, SET_STORE_VERSION)) {
            blockedMessage = SETS_NEWER
            return emptyMap()
        }
        val connections = root["connections"]
        if (connections != null && connections !is JsonObject) return block(SETS_UNREADABLE)
        extras = JsonObject(root.filterKeys { it != "version" && it != "connections" })
        (connections as? JsonObject)?.forEach { (key, value) ->
            val array = value as? JsonArray
            slots[key] = if (!connectionKeyOk(key) || array == null) {
                Bucket.Raw(value)
            } else {
                Bucket.Rows(array.map(::parseSetRow))
            }
        }
        return knownMap()
    }

    private fun block(message: String): Map<String, List<SavedMetricSet>> {
        blockedMessage = message
        slots = linkedMapOf()
        extras = buildJsonObject { }
        SaveStatus.notice(message)
        return emptyMap()
    }

    private fun knownMap(): Map<String, List<SavedMetricSet>> = buildMap {
        slots.forEach { (key, bucket) ->
            val rows = (bucket as? Bucket.Rows)?.rows ?: return@forEach
            val valid = rows.filterIsInstance<SetRow.Known>().map { it.set }.take(MAX_SAVED_SETS)
            if (valid.isNotEmpty()) put(key, valid)
        }
    }
}

private const val SETS_UNREADABLE = "metric-sets.json could not be read. The file was left unchanged."
private const val SETS_UNSUPPORTED = "metric-sets.json uses an unsupported version. The file was left unchanged."
private const val SETS_NEWER = "metric-sets.json was written by a newer RingMASTER and is left untouched."

private fun connectionKeyOk(key: String): Boolean =
    key.length in 1..200 && key.none { it.isISOControl() }

private sealed class SetRow {
    data class Known(val set: SavedMetricSet) : SetRow()
    data class Opaque(val raw: JsonElement) : SetRow()
}

private sealed class Bucket {
    data class Rows(val rows: List<SetRow>) : Bucket()
    data class Raw(val element: JsonElement) : Bucket()
}

private fun encodeSets(slots: Map<String, Bucket>, extras: JsonObject): String {
    val connections = buildJsonObject {
        slots.forEach { (key, bucket) ->
            when (bucket) {
                is Bucket.Raw -> put(key, bucket.element)
                is Bucket.Rows -> put(key, buildJsonArray {
                    bucket.rows.forEach { row ->
                        when (row) {
                            is SetRow.Opaque -> add(row.raw)
                            is SetRow.Known -> add(encodeSet(row.set))
                        }
                    }
                })
            }
        }
    }
    val root = buildJsonObject {
        extras.forEach { (key, value) -> put(key, value) }
        put("version", SET_STORE_VERSION)
        put("connections", connections)
    }
    return setJson.encodeToString(JsonElement.serializer(), root)
}

private fun encodeSet(set: SavedMetricSet): JsonObject = buildJsonObject {
    put("id", set.id)
    put("name", set.name)
    put("metric", set.metric.name)
    set.range?.let { put("range", it.name) }
    if (set.range == null && set.customFrom != null && set.customTo != null) {
        put("customFrom", set.customFrom)
        put("customTo", set.customTo)
    }
    put("targets", buildJsonArray {
        set.targets.forEach { t ->
            add(buildJsonObject {
                put("type", t.type)
                if (t.scope.isNotEmpty()) put("scope", t.scope)
                if (t.type == TARGET_GUEST) {
                    put("kind", t.kind)
                    put("vmid", t.vmid)
                } else {
                    put("name", t.name)
                }
            })
        }
    })
}

private fun parseSetRow(element: JsonElement): SetRow {
    val obj = element as? JsonObject ?: return SetRow.Opaque(element)
    val parsed = parseSet(obj) ?: return SetRow.Opaque(element)
    return SetRow.Known(parsed)
}

private fun parseSet(obj: JsonObject): SavedMetricSet? {
    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
    val validUuid = try { UUID.fromString(id); true } catch (e: IllegalArgumentException) { false }
    if (!validUuid) return null
    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null
    if (savedSetNameError(name) != null) return null
    val metricName = obj["metric"]?.jsonPrimitive?.contentOrNull ?: return null
    val metric = FleetMetric.entries.firstOrNull { it.name == metricName } ?: return null
    val rangeName = obj["range"]?.jsonPrimitive?.contentOrNull
    val range = rangeName?.let { r -> MetricTimePreset.entries.firstOrNull { it.name == r } }
    val customFrom = obj["customFrom"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() }
    val customTo = obj["customTo"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() }
    if (range == null && (customFrom == null || customTo == null || customTo <= customFrom)) return null
    val rawTargets = obj["targets"] as? JsonArray ?: return null
    val targets = rawTargets.mapNotNull(::parseTarget).take(MAX_COMPARISON_TARGETS)
    return SavedMetricSet(
        id = id,
        name = name.trim(),
        metric = metric,
        targets = targets,
        range = range,
        customFrom = if (range == null) customFrom else null,
        customTo = if (range == null) customTo else null,
    )
}

private fun parseTarget(element: JsonElement): SavedMetricTarget? {
    val obj = element as? JsonObject ?: return null
    val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
    val scope = obj["scope"]?.jsonPrimitive?.contentOrNull ?: ""
    if (scope.isNotEmpty() && pdmScopeOrNull(scope) == null) return null
    return when (type) {
        TARGET_GUEST -> {
            val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: return null
            val vmid = obj["vmid"]?.jsonPrimitive?.intOrNull ?: return null
            if (kind !in validGuestKinds || vmid <= 0) return null
            SavedMetricTarget(type = TARGET_GUEST, scope = scope, kind = kind, vmid = vmid)
        }
        TARGET_NODE -> {
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
            if (name.isEmpty() || name.length > 120 || name.any { it.isISOControl() }) return null
            SavedMetricTarget(type = TARGET_NODE, scope = scope, name = name)
        }
        else -> null
    }
}
