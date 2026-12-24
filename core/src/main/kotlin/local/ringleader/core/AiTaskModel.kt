package local.ringleader.core

import java.time.Instant
import java.util.UUID

data class AiTaskFilters(
    val onlyFailed: Boolean = false,
    val node: String? = null,
    val vmid: Int? = null,
    val remote: String? = null,
    val hours: Int = 24,
    val limit: Int = 50,
)

data class AiBackupFilters(val days: Int = 7, val node: String? = null, val onlyProblems: Boolean = false)

enum class AiTaskOutcome { Running, Succeeded, Warnings, Failed, Unknown }

data class AiTaskRow(
    val node: String,
    val remote: String?,
    val type: String?,
    val subjectId: String?,
    val user: String?,
    val start: Instant,
    val end: Instant?,
    val outcome: AiTaskOutcome,
    val status: String?,
    /** Null on Datacenter Manager, where task logs cannot be read. */
    val taskRef: String?,
)

data class AiUnreadNode(val node: String, val reason: String)

data class AiTaskList(
    val tasks: List<AiTaskRow>,
    val omitted: Long,
    val skipped: Int,
    val unreadNodes: List<AiUnreadNode>,
    val unreadNodesOmitted: Int,
    val limited: Boolean,
    val pdm: Boolean,
)

data class AiTaskLog(val outcome: AiTaskOutcome, val status: String?, val lines: List<String>, val omitted: Int, val skipped: Int)

enum class AiBackupState(val label: String) {
    Recent("recent"),
    Old("old"),
    Failed("failed"),
    NoneFound("no successful backup found in the period"),
    Unknown("unknown"),
}

data class AiBackupRow(
    val guest: AiGuestSummary,
    val lastSuccess: Instant?,
    /** The task of the last success finished with warnings. */
    val successWarnings: Boolean,
    val lastFailure: Instant?,
    val failureReason: String?,
    val scheduled: Boolean?,
    val state: AiBackupState,
)

data class AiBackupHealth(
    val guests: List<AiBackupRow>,
    val omitted: Int,
    val days: Int,
    val recentDays: Int,
    val skipped: Int,
    val scheduleIssue: String?,
    val historyIssue: String?,
    val unreadNodes: List<AiUnreadNode>,
    val unreadNodesOmitted: Int,
)

/** References expire when evicted, RingMASTER restarts, or the sharing epoch changes. */
internal class AiTaskReferences {
    private data class Entry(val profile: String, val epoch: Long, val upid: String)

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun issue(profile: String, epoch: Long, upid: String): String {
        val reference = UUID.randomUUID().toString()
        entries[reference] = Entry(profile, epoch, upid)
        if (entries.size > 2_000) entries.remove(entries.keys.first())
        return reference
    }

    @Synchronized
    fun resolve(profile: String, epoch: Long, reference: String): String? =
        entries[reference]?.takeIf { it.profile == profile && it.epoch == epoch }?.upid
}
