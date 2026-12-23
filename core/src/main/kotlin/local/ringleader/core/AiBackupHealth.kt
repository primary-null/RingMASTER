package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val JOB_LOG_LIMIT = 100
private const val JOB_LOG_PAGES = 12
private const val RECENT_DAYS = 7
private const val DAY_SECONDS = 86_400L
private const val UNREAD_NODE_LIMIT = 64
/** Proxmox VE filters tasks by start time, so look further back to catch backups that finished inside the period. */
private const val START_LOOKBACK_SECONDS = 2 * DAY_SECONDS
private const val CLOCK_TOLERANCE_SECONDS = 300L
private val singleGuest = Regex("[1-9][0-9]{2,8}")

/**
 * One backup attempt. [from] and [to] bound when it ended, because only the end of the whole job is known.
 * [kind] is null when the guest failed before the log said whether it is a VM or a container.
 */
private data class BackupEvent(
    val vmid: Int,
    val kind: AiGuestKind?,
    val node: String,
    val from: Instant,
    val to: Instant,
    val failed: Boolean,
    val reason: String? = null,
    val warnings: Boolean = false,
) {
    /** Clocks of two nodes can differ, so events from different nodes need a clear gap. */
    fun surelyAfter(other: BackupEvent): Boolean =
        from > (if (node == other.node) other.to else other.to.plusSeconds(CLOCK_TOLERANCE_SECONDS))
}

private data class JobEvidence(val events: List<BackupEvent>, val skipped: Int, val issue: String?)

internal suspend fun readAiBackupHealth(
    reader: AiTaskReader,
    filters: AiBackupFilters,
    now: Instant,
    logPermits: Semaphore,
): AiBackupHealth {
    val inventory = reader.inventory()
    if (filters.node != null && inventory.nodes.none { it.summary.name == filters.node }) throw AiNotFoundException()
    val schedules = reader.part { parseAiUnscheduled(reader.get(AI_BACKUP_SCHEDULE_PATH)) }
    val scheduleRows = (schedules as? AiInventoryResult.Ok)?.value?.let { (rows, skipped) ->
        if (reader.visibility.restricted) rows.filterTo(HashSet()) { reader.visibility.guestNumber(null, it.second) } to skipped.coerceAtMost(1)
        else rows to skipped
    }
    val scheduleIssue = when {
        schedules is AiInventoryResult.Failed -> "Backup schedule coverage could not be read. " + schedules.partReason()
        scheduleRows != null && scheduleRows.second > 0 -> "Some backup schedule coverage rows were skipped."
        else -> null
    }
    val since = now.minusSeconds(filters.days * DAY_SECONDS)
    // A guest might have moved since a backup ran, so read every node even when filtering the current node.
    val reads = reader.nodeTasks(
        inventory, AiTaskFilters(), (since.epochSecond - START_LOOKBACK_SECONDS).coerceAtLeast(0), backup = true,
    )
    val finished = reads.pages.flatMap { it.rows }.filter { it.type == "vzdump" && it.end != null && it.end >= since }
    val missingEnd = reads.pages.any { page ->
        page.rows.any { it.type == "vzdump" && it.end == null && it.outcome != AiTaskOutcome.Running }
    }
    // Times from a node whose clock is ahead prove nothing about order or age.
    val clockAhead = finished.filter { it.end!! > now.plusSeconds(CLOCK_TOLERANCE_SECONDS) }.map { it.node }.toSet()
    val jobs = finished.filter { it.node !in clockAhead }
    // The log is read for single guests too: a task can end well without having backed up anything.
    val jobLogs = coroutineScope {
        jobs.sortedByDescending { it.end }.take(JOB_LOG_LIMIT).map { task ->
            async { logPermits.withPermit { readBackupJob(reader, task) } }
        }.awaitAll()
    }
    val logsSkipped = jobLogs.sumOf { it.skipped }.let { if (reader.visibility.restricted) it.coerceAtMost(1) else it }
    val skipped = reads.skipped + logsSkipped + (scheduleRows?.second ?: 0)
    val issues = buildList {
        // Hidden guests are simply left out. A hidden node can also hold history of guests that are still visible.
        if (reader.visibility.hidesNodes) add("Backup history is incomplete on this connection.")
        if (inventory.nodes.isEmpty()) add("No nodes were available to read backup history.")
        if (reads.unread.isNotEmpty()) add("Backup task history could not be read on some nodes.")
        if (reads.skipped > 0) add("Some inventory or task rows were skipped.")
        if (reads.pages.any { it.limited }) add("Some node task lists reached the read limit.")
        if (jobs.size > JOB_LOG_LIMIT) add("The backup job log read limit was reached.")
        if (clockAhead.isNotEmpty()) add("A server clock is ahead of this computer, so its backup times were not used.")
        if (finished.any { it.outcome == AiTaskOutcome.Unknown }) add("Some finished tasks had an unknown outcome.")
        if (missingEnd) add("Some backup tasks did not report a finish time.")
        val jobIssues = jobLogs.mapNotNull { it.issue }.distinct()
        if (!reader.visibility.restricted) addAll(jobIssues) else if (jobIssues.isNotEmpty()) add("Some backup job logs could not be used.")
    }
    val events = jobLogs.flatMap { it.events }.groupBy { it.vmid }
    val recentDays = minOf(RECENT_DAYS, filters.days)
    val recentSince = now.minusSeconds(recentDays * DAY_SECONDS)
    val guests = inventory.guests.filter { filters.node == null || filters.node == it.node }.sortedBy { it.vmid }
    val rows = guests.map { guest ->
        val history = events[guest.vmid].orEmpty().filter { it.kind == null || it.kind == guest.kind }
        val (failures, successes) = history.partition { it.failed }
        val success = successes.maxByOrNull { it.to }
        val failure = failures.maxByOrNull { it.to }
        // Times can overlap, so the newest event must be clearly newer than every event of the other kind.
        val lastSuccesses = successes.filter { event -> failures.all(event::surelyAfter) }
        val recent = lastSuccesses.any { it.to >= recentSince }
        val covered = when {
            scheduleRows == null -> null
            (guest.kind to guest.vmid) in scheduleRows.first -> false
            scheduleIssue != null -> null
            else -> true
        }
        val state = when {
            recent -> AiBackupState.Recent
            // A found recent success stays true when other history is missing. Every other conclusion needs the full history.
            issues.isNotEmpty() -> AiBackupState.Unknown
            failures.any { event -> event.kind != null && successes.all(event::surelyAfter) } -> AiBackupState.Failed
            history.isEmpty() -> AiBackupState.NoneFound
            lastSuccesses.isEmpty() -> AiBackupState.Unknown
            else -> AiBackupState.Old
        }
        AiBackupRow(
            guest, success?.to, success?.warnings == true,
            failure?.to, failure?.reason, covered, state,
        )
    }.filter { !filters.onlyProblems || it.state != AiBackupState.Recent || it.scheduled != true || it.successWarnings }
    return AiBackupHealth(
        rows.take(AI_INVENTORY_ROW_LIMIT), (rows.size - AI_INVENTORY_ROW_LIMIT).coerceAtLeast(0),
        filters.days, recentDays, skipped, scheduleIssue, issues.joinToString(" ").ifEmpty { null },
        reads.unread.take(UNREAD_NODE_LIMIT), (reads.unread.size - UNREAD_NODE_LIMIT).coerceAtLeast(0),
    )
}

private suspend fun readBackupJob(reader: AiTaskReader, task: AiServerTask): JobEvidence {
    // The list already says that some outcomes are unknown. Such a task proves nothing, whatever its log says.
    if (task.outcome == AiTaskOutcome.Unknown) return JobEvidence(emptyList(), 0, null)
    val lines = mutableListOf<String>()
    var total = 0
    for (index in 0 until JOB_LOG_PAGES) {
        val start = index * AI_BACKUP_LOG_LINES
        if (index > 0 && total <= start) break
        val result = reader.part { reader.log(task.node, task.upid, start, AI_BACKUP_LOG_LINES) }
        if (result is AiInventoryResult.Failed) {
            return JobEvidence(emptyList(), 0, "Some backup job logs could not be read. " + result.partReason())
        }
        val page = (result as AiInventoryResult.Ok).value
        if (index > 0 && page.total != total) return JobEvidence(emptyList(), 0, "Some backup job logs changed while they were read.")
        if (page.skipped > 0) return JobEvidence(emptyList(), page.skipped, "Some backup job log lines were skipped.")
        total = page.total
        if (total > AI_BACKUP_LOG_LINES * JOB_LOG_PAGES) return JobEvidence(emptyList(), 0, "Some backup job logs were too long to read.")
        page.lines.mapNotNullTo(lines) { (_, raw) -> sanitizeAiServerText(raw, Int.MAX_VALUE) }
    }
    val log = parseAiBackupJobLog(lines)
    val only = task.subject?.takeIf(singleGuest::matches)?.toInt()
    val failed = task.outcome == AiTaskOutcome.Failed
    if (!log.ordered && !(lines.none { "Backup of VM" in it } && failed) ||
        only != null && log.guests.any { it.vmid != only } || log.end == AiBackupJobEnd.Errors && !failed ||
        log.end == AiBackupJobEnd.Success && failed
    ) return JobEvidence(emptyList(), 0, "Some backup job logs had unexpected lines and were not used.")
    val end = checkNotNull(task.end)
    val events = log.guests.map { guest ->
        BackupEvent(
            guest.vmid, guest.kind, task.node, if (only != null) end else task.start, end, guest.failed,
            reader.clean(guest.reason, 96), warnings = !guest.failed && task.outcome == AiTaskOutcome.Warnings,
        )
    }
    if (only != null && failed && events.none { it.failed }) {
        // A job for one guest stopped without an outcome. The failure is real, but it does not prove the guest's kind.
        val early = BackupEvent(only, null, task.node, end, end, true, reader.clean(task.status, 96))
        return JobEvidence(events + early, 0, null)
    }
    val shown = events.filter { reader.visibility.guestNumber(null, it.vmid) }
    val issue = when {
        events.isEmpty() && !log.unfinished && failed -> "A backup job failed before it reached any guest."
        log.unfinished || log.end == AiBackupJobEnd.Missing -> "Some backup jobs stopped before they finished."
        failed && events.none { it.failed } -> "A backup job failed without naming a guest."
        else -> null
    }
    return JobEvidence(shown, 0, issue)
}
