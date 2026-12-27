package local.ringleader.core.backups

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.aiValidNodeNameOrNull
import local.ringleader.core.serverJson

private val namePattern = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")
private val jobPattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
private val guestNumber = Regex("[1-9][0-9]{2,8}")
private val splitList = Regex("[,;\\s]+")
private val fileBackup = Regex("""backup/vzdump-(qemu|lxc)-([1-9][0-9]{2,8})-[^/]+\.(?:tgz|(?:tar|vma)(?:\.(?:gz|zst|lzo))?)""")
private val pbsBackup = Regex("""backup/(vm|ct)/([1-9][0-9]{2,8})/[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z""")

internal class MissingBackupData : IllegalStateException()
internal class InvalidBackupData : IllegalStateException()

internal fun backupData(body: String): JsonObject {
    val root = serverJson(body) as? JsonObject ?: throw InvalidBackupData()
    return root["data"] as? JsonObject ?: throw InvalidBackupData()
}

internal fun backupRows(body: String): JsonArray {
    val root = serverJson(body) as? JsonObject ?: throw InvalidBackupData()
    return when (val rows = root["data"]) {
        null, JsonNull -> throw MissingBackupData()
        else -> rows as? JsonArray ?: throw InvalidBackupData()
    }
}

internal fun <T> parseBackupRows(values: JsonArray, parse: (JsonObject) -> T?): BackupRead<List<T>> {
    val rows = values.mapNotNull { (it as? JsonObject)?.let(parse) }
    return BackupRead(rows, BackupProblem.Unreadable.takeIf { rows.size != values.size })
}

internal fun JsonObject.plain(key: String, limit: Int = 128): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.length <= limit && it.none { c -> c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() } }

internal fun JsonObject.value(key: String) = this[key]?.takeUnless { it == JsonNull }

private fun JsonObject.whole(key: String): Long? =
    (this[key] as? JsonPrimitive)?.content?.takeIf { it.length <= 19 && it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
        ?.toLongOrNull()

internal fun JsonObject.epoch(key: String): Instant? =
    whole(key)?.takeIf { it in 1L..253_402_300_799L }?.let(Instant::ofEpochSecond)

internal fun JsonObject.flag(key: String, default: Boolean): Boolean? = when ((value(key) as? JsonPrimitive)?.content) {
    "1", "true" -> true
    "0", "false" -> false
    null -> default.takeIf { key !in this }
    else -> null
}

private fun JsonObject.guestId(key: String): Int? = whole(key)?.takeIf { it in 100..999_999_999 }?.toInt()

internal fun JsonObject.guestKey(id: String = "vmid"): BackupGuestKey? {
    val kind = plain("type")?.takeIf { it in setOf("qemu", "lxc") } ?: return null
    return BackupGuestKey(kind, guestId(id) ?: return null)
}

internal fun parseBackupGuest(row: JsonObject): BackupGuest? {
    val key = row.guestKey() ?: return null
    val node = row.plain("node")?.let(::aiValidNodeNameOrNull) ?: return null
    val template = row.flag("template", false)?.takeIf { row.value("template") != null }
    return BackupGuest(key, row.plain("name")?.ifBlank { null } ?: key.id.toString(), node, template)
}

private fun ids(value: String): Set<Int>? {
    val items = value.trim().split(splitList)
    if (items.any { !guestNumber.matches(it) }) return null
    return items.mapTo(mutableSetOf(), String::toInt)
}

internal fun parseBackupJob(row: JsonObject): BackupJob? {
    val id = row.plain("id")?.takeIf(jobPattern::matches) ?: return null
    val enabled = row.flag("enabled", true) ?: return null // The endpoint's documented default.
    val all = row.flag("all", false) ?: return null
    val vm = row.plain("vmid", 16_384)
    val pool = row.plain("pool", 256)
    val exclude = row.plain("exclude", 16_384)
    if (row.value("vmid") != null && vm == null || row.value("pool") != null && pool.isNullOrBlank() ||
        row.value("exclude") != null && exclude == null
    ) return null
    // Current PVE normalizes "exclude" jobs to all=1. Older/external configurations can omit it.
    val selection = when {
        pool != null -> BackupSelection.Pool(pool, BackupRead())
        !vm.isNullOrBlank() -> BackupSelection.Guests(ids(vm) ?: return null)
        all || !exclude.isNullOrBlank() -> BackupSelection.All(if (exclude.isNullOrBlank()) emptySet() else ids(exclude) ?: return null)
        else -> BackupSelection.Guests(emptySet())
    }
    val node = row.plain("node")?.let(::aiValidNodeNameOrNull)
    val storage = row.plain("storage")?.takeIf(namePattern::matches)
    if (row.value("node") != null && node == null || row.value("storage") != null && storage == null) return null
    val next = row.epoch("next-run")
    val retention = when (val raw = row.value("prune-backups")) {
        is JsonObject -> raw.entries.sortedBy { it.key }.mapNotNull { (key, _) ->
            if (key == "keep-all") {
                when (raw.flag(key, false)) { true -> "Keep all"; false -> null; null -> return null }
            } else if (key in setOf("keep-last", "keep-hourly", "keep-daily", "keep-weekly", "keep-monthly", "keep-yearly")) {
                val count = raw.whole(key) ?: return null
                "$count ${key.removePrefix("keep-")}"
            } else null
        }.joinToString(", ").ifBlank { null }
        is JsonPrimitive -> row.plain("prune-backups")
        else -> null
    }
    return BackupJob(id, enabled, row.plain("schedule"), next, storage, retention, node, selection)
}

internal data class BackupNode(val name: String, val online: Boolean)
internal data class BackupStore(val name: String, val shared: Boolean, val disabled: Boolean, val nodes: Set<String>?)
data class BackupScanProgress(val checked: Int, val total: Int, val storage: String, val node: String)

internal fun parseBackupStore(row: JsonObject): BackupStore? {
    val name = row.plain("storage")?.takeIf(namePattern::matches) ?: return null
    val content = row.plain("content") ?: return null
    val nodes = row.plain("nodes", 16_384)?.split(splitList)?.toSet()
    if (row.value("nodes") != null && (nodes == null || nodes.any { aiValidNodeNameOrNull(it) == null })) return null
    val shared = row.flag("shared", false) ?: return null
    val disabled = row.flag("disable", false) ?: return null
    return BackupStore(name, shared, disabled || "backup" !in content.split(splitList), nodes)
}

internal data class BackupTarget(val storage: String, val node: String)

internal fun backupTargets(stores: List<BackupStore>, nodes: List<BackupNode>): BackupRead<List<BackupTarget>> {
    var incomplete = false
    val targets = stores.filterNot { it.disabled }.sortedBy { it.name }.flatMap { store ->
        val eligible = nodes.filter { store.nodes == null || it.name in store.nodes }.sortedBy { it.name }
        val online = eligible.filter { it.online }
        if (online.isEmpty() || !store.shared && online.size != eligible.size ||
            store.nodes != null && !nodes.map { it.name }.containsAll(store.nodes)
        ) incomplete = true
        (if (store.shared) online.take(1) else online).map { BackupTarget(store.name, it.name) }
    }
    return BackupRead(targets, BackupProblem.Incomplete.takeIf { incomplete })
}

internal fun parseBackupCopy(row: JsonObject, target: BackupTarget, now: Instant): BackupCopy? {
    val vol = row.plain("volid", 1024)?.takeIf { it.substringBefore(':') == target.storage }?.substringAfter(':') ?: return null
    val match = fileBackup.matchEntire(vol) ?: pbsBackup.matchEntire(vol) ?: return null
    val kind = if (match.groupValues[1] in setOf("qemu", "vm")) "qemu" else "lxc"
    val id = match.groupValues[2].toInt()
    if (row.value("vmid") != null && row.guestId("vmid") != id) return null
    if (row.value("subtype") != null && row.plain("subtype") != kind) return null
    val created = row.epoch("ctime")?.takeIf { it <= now } ?: return null
    val exact = row.whole("size")
    val approximate = row.whole("approximate-size")
    val verification = (row["verification"] as? JsonObject)?.plain("state")
    return BackupCopy(BackupGuestKey(kind, id), target.node, target.storage, created, exact ?: approximate,
        exact == null && approximate != null, verification == "failed")
}
