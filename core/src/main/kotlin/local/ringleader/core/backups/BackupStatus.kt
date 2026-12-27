package local.ringleader.core.backups

import java.time.Duration
import java.time.Instant
import java.time.ZoneId

enum class BackupState(val label: String) { AtRisk("At risk"), NotCovered("Not covered"), Unknown("Unknown"), Protected("Protected") }

enum class BackupProblem(val text: String) {
    Missing("The server did not provide this information."),
    Refused("Permission was refused."),
    Unsupported("This check is unsupported."),
    Unreadable("The reply could not be read."),
    Unavailable("The server could not be reached or the request failed."),
    Incomplete("Only part of the information could be read."),
    NotChecked("Storage has not been checked."),
    Cancelled("The storage check was cancelled."),
    Stale("This reading is out of date."),
}

data class BackupRead<out T>(val value: T? = null, val problem: BackupProblem? = null)
data class BackupGuestKey(val kind: String, val id: Int)
data class BackupGuest(val key: BackupGuestKey, val name: String, val node: String, val template: Boolean?)

sealed interface BackupSelection {
    data class Guests(val ids: Set<Int>) : BackupSelection
    data class All(val except: Set<Int>) : BackupSelection
    data class Pool(val name: String, val members: BackupRead<Set<BackupGuestKey>>) : BackupSelection
}

data class BackupJob(
    val id: String, val enabled: Boolean, val schedule: String?, val nextRun: Instant?,
    val storage: String?, val retention: String?, val node: String?, val selection: BackupSelection,
) {
    /** Pool inclusion comes from Proxmox so permission-hidden pool names on inventory rows cannot affect coverage. */
    fun covers(guest: BackupGuest): Boolean? {
        if (node != null && guest.node != node) return false
        return when (val filter = selection) {
            is BackupSelection.Guests -> guest.key.id in filter.ids
            is BackupSelection.All -> guest.key.id !in filter.except
            is BackupSelection.Pool -> filter.members.value?.contains(guest.key)
        }
    }
}

data class BackupRun(
    val key: BackupGuestKey, val node: String, val started: Instant, val finished: Instant, val failed: Boolean, val warnings: Boolean = false,
)

data class BackupCopy(
    val key: BackupGuestKey, val node: String, val storage: String, val created: Instant,
    val bytes: Long?, val approximateSize: Boolean = false, val failedVerification: Boolean = false,
)

data class BackupOverview(
    val readAt: Instant,
    val guests: BackupRead<List<BackupGuest>>,
    val jobs: BackupRead<List<BackupJob>>,
    val uncovered: BackupRead<Set<BackupGuestKey>>,
    val history: BackupRead<List<BackupRun>>,
    val historySince: Instant,
    val zones: Map<String, BackupRead<ZoneId>> = emptyMap(),
)

data class BackupCopies(
    val readAt: Instant, val copies: List<BackupCopy>, val problem: BackupProblem? = null,
    val restrictedGuests: Set<BackupGuestKey> = emptySet(), val checkedStores: Set<String>? = null,
)

data class BackupAssessment(
    val guest: BackupGuest, val state: BackupState, val reason: String, val jobs: List<BackupJob>,
    val runs: List<BackupRun>, val copy: BackupCopy?,
)

private val readingLifetime = Duration.ofMinutes(15)
private val unscheduledLifetime = Duration.ofDays(7)

internal fun oldBackupReading(readAt: Instant, now: Instant) = readAt.plus(readingLifetime) < now

/** Assigns each visible guest a state using current coverage, finished runs and copies actually seen on storage. */
fun assessBackups(overview: BackupOverview, storage: BackupCopies?, now: Instant): List<BackupAssessment> {
    val histories = overview.history.value.orEmpty().groupBy { it.key.id }
    val copies = storage?.copies.orEmpty().groupBy { it.key }
    return overview.guests.value.orEmpty().filterNot { it.template == true }.map { guest ->
        val jobs = overview.jobs.value.orEmpty()
        val selected = jobs.filter { it.covers(guest) == true }
        val active = selected.filter { it.enabled }
        val history = histories[guest.key.id].orEmpty().filter { it.key.kind.isEmpty() || it.key.kind == guest.key.kind }
        val runs = history.filter { it.finished <= now }.sortedByDescending { it.finished }
        val listed = copies[guest.key].orEmpty().filter { it.created <= now }
        val found = listed.filterNot { it.failedVerification }
        val copy = found.maxByOrNull { it.created }
        fun result(state: BackupState, reason: String) = BackupAssessment(guest, state, reason, selected, runs, copy)
        fun unknown(area: String, problem: BackupProblem) = result(BackupState.Unknown, "$area. ${problem.text}")
        val coverageProblem = overview.jobs.problem ?: overview.uncovered.problem
        val undecided = jobs.firstOrNull { it.covers(guest) == null }
        val uncovered = overview.uncovered.value
        val newest = runs.firstOrNull()
        val storageProblem = when {
            storage == null -> BackupProblem.NotChecked
            oldBackupReading(storage.readAt, now) -> BackupProblem.Stale
            else -> storage.problem
        }
        when {
            oldBackupReading(overview.readAt, now) -> unknown("Backup overview", BackupProblem.Stale)
            guest.template == null -> unknown("Guest or template status", BackupProblem.Missing)
            overview.guests.problem != null -> unknown("Guest list", overview.guests.problem)
            coverageProblem != null -> unknown("Backup job coverage", coverageProblem)
            overview.jobs.value == null || uncovered == null -> unknown("Backup job coverage", BackupProblem.Missing)
            undecided != null -> unknown("Pool coverage", (undecided.selection as BackupSelection.Pool).members.problem ?: BackupProblem.Missing)
            (guest.key in uncovered) == selected.isNotEmpty() ->
                result(BackupState.Unknown, "The backup job list and coverage report disagree. Refresh to check again.")
            overview.history.problem != null || overview.history.value == null ->
                unknown("Recent backup runs", overview.history.problem ?: BackupProblem.Missing)
            history.any { it.finished > now } -> unknown("Backup run times", BackupProblem.Unreadable)
            newest != null && runs.any { it.failed != newest.failed && it.finished >= newest.started } ->
                result(BackupState.Unknown, "Backup runs with different outcomes overlapped. Their order is unclear.")
            newest?.failed == true -> result(BackupState.AtRisk, "The last recorded backup attempt failed.")
            active.isEmpty() -> when {
                storageProblem != null -> unknown("Backup copies", storageProblem)
                copy == null && storage?.restrictedGuests?.contains(guest.key) == true -> unknown("Backup copies", BackupProblem.Refused)
                copy == null && listed.isNotEmpty() -> result(BackupState.AtRisk, "The copies RingMASTER found failed backup verification.")
                copy == null && newest != null ->
                    result(BackupState.AtRisk, "A backup succeeded, but RingMASTER found no copy and sees no enabled job.")
                copy == null -> result(BackupState.NotCovered, "RingMASTER sees no enabled job or backup copy for this guest.")
                copy.created < now.minus(unscheduledLifetime) ->
                    result(BackupState.AtRisk, "RingMASTER sees no enabled job and the newest copy is over seven days old.")
                else -> result(BackupState.AtRisk, "A recent copy exists, but RingMASTER sees no enabled job to keep it current.")
            }
            else -> {
                val zone = overview.zones[guest.node]
                val dates = zone?.value?.let { tz -> active.map { job -> job to previousBackupSlot(job.schedule, tz, overview.readAt) } }
                when {
                    zone?.value == null -> unknown("Node time zone", zone?.problem ?: BackupProblem.Missing)
                    dates == null || dates.any { it.second == null } ->
                        unknown("One or more job schedules cannot be interpreted", BackupProblem.Unsupported)
                    else -> {
                        // The shortest effective interval is the strictest requirement when jobs overlap.
                        val (job, due) = dates.maxBy { checkNotNull(it.second) }
                        val latestDue = checkNotNull(due)
                        when {
                            newest == null && latestDue < overview.historySince ->
                                unknown("The last scheduled time is older than the task search", BackupProblem.Incomplete)
                            newest == null || newest.started < latestDue ->
                                result(BackupState.AtRisk, "No successful backup started at or after the last scheduled time.")
                            storageProblem != null -> unknown("Backup copies", storageProblem)
                            job.storage != null && storage?.checkedStores?.contains(job.storage) == false ->
                                unknown("The job's backup storage was unavailable to this scan", BackupProblem.Incomplete)
                            found.none { it.storage == job.storage || job.storage == null } &&
                                storage?.restrictedGuests?.contains(guest.key) == true ->
                                unknown("Backup copies", BackupProblem.Refused)
                            listed.any { it.failedVerification && it.created >= latestDue } && found.none { it.created >= latestDue } ->
                                result(BackupState.AtRisk, "The current copies RingMASTER found failed backup verification.")
                            found.none { it.created >= latestDue && (job.storage == null || it.storage == job.storage) } ->
                                result(BackupState.AtRisk, "A recent run succeeded, but RingMASTER found no current copy on its backup storage.")
                            else -> result(BackupState.Protected,
                                "An enabled job covers this guest, the latest run succeeded within schedule, and a current copy was found.")
                        }
                    }
                }
            }
        }
    }.sortedWith(compareBy({ it.state.ordinal }, { it.guest.name.lowercase() }, { it.guest.key.id }))
}
