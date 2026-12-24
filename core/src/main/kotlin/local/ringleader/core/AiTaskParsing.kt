package local.ringleader.core

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.aiJsonString as jsonString
import local.ringleader.core.aiJsonWhole as jsonWhole

internal data class AiServerTask(
    val upid: String,
    val node: String,
    val remote: String?,
    val type: String,
    val subject: String?,
    val user: String,
    val start: Instant,
    val end: Instant?,
    val outcome: AiTaskOutcome,
    val status: String?,
)

internal data class AiTaskPage(val rows: List<AiServerTask>, val skipped: Int, val omitted: Long, val limited: Boolean)

internal fun aiTaskJson(body: String): JsonObject = try {
    serverJson(body) as? JsonObject ?: throw AiParseException()
} catch (error: IllegalArgumentException) {
    throw AiParseException()
}

internal fun JsonObject.aiRows(): JsonArray = this["data"] as? JsonArray ?: throw AiParseException()

private val warningStatus = Regex("WARNINGS: [0-9]+", RegexOption.IGNORE_CASE)

internal fun aiTaskOutcome(status: String?, ended: Boolean): AiTaskOutcome = when {
    status.equals("running", ignoreCase = true) -> if (ended) AiTaskOutcome.Unknown else AiTaskOutcome.Running
    status == "OK" -> AiTaskOutcome.Succeeded
    status != null && warningStatus.matches(status) -> AiTaskOutcome.Warnings
    status.isNullOrBlank() || status.equals("unknown", ignoreCase = true) -> AiTaskOutcome.Unknown
    status == "unexpected status" -> AiTaskOutcome.Unknown
    else -> AiTaskOutcome.Failed
}

internal fun parseAiTaskPage(body: String, node: String?, pdm: Boolean, visibility: AiVisibility? = null): AiTaskPage {
    val root = aiTaskJson(body)
    val input = root.aiRows()
    val seen = HashSet<Pair<String?, String>>()
    val restricted = visibility?.restricted == true
    val scanned = if (restricted) input.asSequence() else input.asSequence().take(AI_TASK_SCAN_LIMIT)
    val rows = scanned.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val task = parseAiTaskRow(row, node, pdm) ?: return@mapNotNull null
        task.takeIf { visibility?.task(it) != false && seen.add(it.remote to it.upid) }
    }.take(AI_TASK_SCAN_LIMIT).toList()
    val total = jsonWhole(root, "total")?.coerceAtMost(Int.MAX_VALUE.toLong())
    // A server that counts more tasks than it returned has left some out, even below the limit.
    val omitted = maxOf(total ?: 0, input.size.toLong()) - minOf(input.size, AI_TASK_SCAN_LIMIT)
    if (restricted) {
        // Say that something was unreadable or left out, without a count that could describe hidden items.
        val unreadable = input.any { (it as? JsonObject)?.let { row -> parseAiTaskRow(row, node, pdm) } == null }
        return AiTaskPage(rows, if (unreadable) 1 else 0, 0, omitted > 0 || input.size >= AI_TASK_SCAN_LIMIT)
    }
    return AiTaskPage(rows, minOf(input.size, AI_TASK_SCAN_LIMIT) - rows.size, omitted, omitted > 0 ||
        (total == null && input.size >= AI_TASK_SCAN_LIMIT))
}

private val pbsTaskUpid = Regex(
    "UPID:[A-Za-z0-9.-]+:[0-9A-Fa-f]{8,16}:[0-9A-Fa-f]{8,16}:[0-9A-Fa-f]{8,16}:[0-9A-Fa-f]{8,16}:[^:\\s]+:[^:\\s]*:[^:\\s]+:",
)

private fun parseAiTaskRow(row: JsonObject, expectedNode: String?, pdm: Boolean): AiServerTask? {
    val rawUpid = jsonString(row, "upid")?.takeIf { it.length <= 300 } ?: return null
    val upid = if (pdm) rawUpid.substringAfter('!', "") else rawUpid
    val prefix = rawUpid.substringBefore('!')
    val remote = if (pdm) aiValidPdmRemoteOrNull(prefix.substringAfter(':')) ?: return null else null
    val parts = parseAiPveUpid(upid)
    val pbs = pdm && (prefix.startsWith("pbs:") || ':' !in prefix) && pbsTaskUpid.matches(upid)
    if ((!pbs && parts == null) || (pdm && ':' in prefix && !prefix.startsWith("pve:") && !pbs)) return null
    val node = (parts?.node ?: upid.substringAfter(':').substringBefore(':')).let(::aiValidNodeNameOrNull) ?: return null
    if (jsonString(row, "node") != node || (expectedNode != null && node != expectedNode)) return null
    val typeKey = if (pdm) "worker_type" else "type"
    val reportedType = jsonString(row, typeKey)
    val type = parts?.type ?: reportedType ?: return null
    if (row.hasValue(typeKey) && reportedType != type) return null
    val subjectKey = if (pdm) "worker_id" else "id"
    val reportedSubject = row.aiSubject(subjectKey)
    if (reportedSubject == null && row.hasValue(subjectKey)) return null
    val subject = reportedSubject ?: parts?.subjectId
    if (parts != null && (subject ?: "") != parts.subjectId) return null
    val start = row.aiEpoch("starttime") ?: return null
    val end = row.aiEpoch("endtime")
    if (end == null && row.hasValue("endtime") || end != null && end < start) return null
    val status = jsonString(row, "status")?.trim()
    if (status == null && row.hasValue("status")) return null
    val user = parts?.user ?: jsonString(row, "user") ?: return null
    val outcome = if (pdm && end == null && status == null) AiTaskOutcome.Running else aiTaskOutcome(status, end != null)
    return AiServerTask(upid, node, remote, type, subject, user, start, end, outcome, status)
}

internal fun JsonObject.hasValue(key: String): Boolean = this[key]?.let { it != JsonNull } == true

internal fun JsonObject.aiEpoch(key: String): Instant? =
    jsonWhole(this, key)?.takeIf { it <= 253_402_300_799L }?.let(Instant::ofEpochSecond)

private fun JsonObject.aiSubject(key: String): String? = jsonString(this, key) ?: jsonWhole(this, key)?.toString()

internal data class AiLogPage(val lines: List<Pair<Int, String>>, val total: Int, val skipped: Int)

internal fun parseAiLogPage(body: String, start: Int, limit: Int): AiLogPage {
    val root = aiTaskJson(body)
    val total = jsonWhole(root, "total")?.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: throw AiParseException()
    val rows = root.aiRows()
    // Proxmox answers an unreadable or empty log with one line of its own, whatever start was asked for.
    val only = if (total == 1) (rows.singleOrNull() as? JsonObject)?.let { jsonString(it, "t") } else null
    if (only?.startsWith("unable to open file -") == true) throw AiParseException()
    if (only == "no content") return AiLogPage(emptyList(), 0, 0)
    val seen = HashSet<Int>()
    val lines = rows.mapNotNull { value ->
        val row = value as? JsonObject ?: return@mapNotNull null
        val n = jsonWhole(row, "n")?.takeIf { it in (start.toLong() + 1)..minOf(total.toLong(), start.toLong() + limit) }
            ?.toInt() ?: return@mapNotNull null
        val text = jsonString(row, "t") ?: return@mapNotNull null
        if (!seen.add(n)) return@mapNotNull null
        n to text
    }.sortedBy { it.first }
    val skipped = maxOf(rows.size, minOf(limit, (total - start).coerceAtLeast(0))) - lines.size
    return AiLogPage(lines, total, skipped)
}

internal fun parseAiTaskLogStatus(body: String, node: String, upid: String): Pair<AiTaskOutcome, String?> {
    val row = aiTaskJson(body)["data"] as? JsonObject ?: throw AiParseException()
    if (jsonString(row, "node") != node || jsonString(row, "upid") != upid) throw AiIdentityMismatchException()
    return when (jsonString(row, "status")) {
        "running" -> AiTaskOutcome.Running to null
        "stopped" -> jsonString(row, "exitstatus").let { aiTaskOutcome(it, true) to it }
        else -> throw AiParseException()
    }
}

internal fun parseAiUnscheduled(body: String): Pair<Set<Pair<AiGuestKind, Int>>, Int> {
    val rows = aiTaskJson(body).aiRows()
    val unscheduled = rows.mapNotNull { value ->
        val row = value as? JsonObject ?: return@mapNotNull null
        val kind = jsonString(row, "type")?.let(AiGuestKind::fromApiName) ?: return@mapNotNull null
        val vmid = jsonWhole(row, "vmid")?.takeIf { it in AI_VMID_MIN.toLong()..AI_VMID_MAX.toLong() } ?: return@mapNotNull null
        kind to vmid.toInt()
    }.toSet()
    return unscheduled to rows.size - unscheduled.size
}

internal fun parseAiNodeAudit(body: String, node: String): Boolean {
    val paths = aiTaskJson(body)["data"] as? JsonObject ?: throw AiParseException()
    val permissions = paths["/nodes/$node"] as? JsonObject ?: return false
    return (permissions["Sys.Audit"] as? JsonPrimitive)?.content in setOf("0", "1", "true", "false")
}
