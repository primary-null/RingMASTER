package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal const val PDM_OVERVIEW_PACE_MS = 30_000L
/** Ceph answers through a cluster member, so it is asked half as often. */
private const val PDM_CEPH_EVERY = 2
private const val PDM_OVERVIEW_AT_ONCE = 3
/** More backup servers or Ceph clusters than this are listed without their live numbers. */
private const val PDM_OVERVIEW_EACH = 32

/**
 * One part of the overview. [note] says why [value] is missing or old. [hidden]: this token may not read it, so the page leaves
 * the part out and shows only the note.
 */
data class PdmPart<out T>(val value: T? = null, val note: String? = null, val readAt: Instant? = null, val hidden: Boolean = false)

data class PdmOverviewState(
    /** By cluster or backup server. */
    val collection: PdmPart<Map<String, PdmCollection>> = PdmPart(),
    val backups: Map<String, PdmPart<PdmBackupStatus>> = emptyMap(),
    /** No value and no note: Datacenter Manager knows no Ceph cluster, or is too old to tell. */
    val ceph: PdmPart<List<PdmCephCluster>> = PdmPart(),
    /** The first round is on its way. */
    val loading: Boolean = false,
)

/**
 * What the "All clusters" page shows besides the inventory and the charts. It reads only while a page is open ([show] until
 * [hide]), the session is live and the window is in view: every 30 seconds, at most three reads at once. A new session starts
 * empty. Confined to [scope]'s dispatcher like the workspace.
 */
class PdmOverviewWatch internal constructor(
    private val scope: CoroutineScope,
    private val session: StateFlow<WorkspaceState>,
    private val connection: () -> Connection?,
    private val inView: () -> Boolean,
    private val reads: PdmMetricReads?,
    private val clock: () -> Instant,
    private val expire: (epoch: Long) -> Unit,
) : AutoCloseable {
    private val mutableState = MutableStateFlow(PdmOverviewState())
    val state: StateFlow<PdmOverviewState> = mutableState.asStateFlow()
    private val owners = LinkedHashSet<Any>()
    private var watcher: Job? = null
    private var rounds: Job? = null
    private var epoch: Long? = null
    private val slots = Semaphore(PDM_OVERVIEW_AT_ONCE)

    fun show(owner: Any) {
        owners += owner
        if (reads == null || watcher != null) return
        watcher = scope.launch {
            session.map { now -> now.connectionEpoch.takeIf { now.connected && now.kind == PDM_KIND } }.distinctUntilChanged().collect { next ->
                // Not waited for: a read that hangs belongs to the old session, and its answer is dropped.
                rounds?.cancel()
                if (next != epoch) { epoch = next; mutableState.value = PdmOverviewState() }
                rounds = if (next == null) null else scope.launch { rounds(next) }
            }
        }
    }

    fun hide(owner: Any) {
        owners -= owner
        if (owners.isEmpty()) stop()
    }

    override fun close() { owners.clear(); stop(); epoch = null; mutableState.value = PdmOverviewState() }

    private fun stop() { watcher?.cancel(); rounds?.cancel(); watcher = null; rounds = null; mutableState.update { it.copy(loading = false) } }

    private fun current(asked: Long) = session.value.let { it.connected && it.connectionEpoch == asked } && epoch == asked

    private suspend fun rounds(asked: Long) {
        var count = 0
        while (true) {
            session.first { it.live && !it.certificateHold && it.overview != null }
            if (!current(asked)) return
            if (inView()) round(asked, count++ % PDM_CEPH_EVERY == 0)
            delay(PDM_OVERVIEW_PACE_MS)
        }
    }

    private suspend fun round(asked: Long, withCeph: Boolean) = coroutineScope {
        mutableState.update { it.copy(loading = it.collection.readAt == null && it.collection.note == null) }
        val servers = session.value.overview?.remotes.orEmpty().filter { it.product == "pbs" }
        mutableState.update { now -> now.copy(backups = now.backups.filterKeys { scope -> servers.any { it.scope == scope } }) }
        launch {
            val answer = part(asked, state.value.collection, "how fresh each cluster is") { open -> collection(open).associateBy { it.scope } }
            change(asked) { it.copy(collection = answer, loading = false) }
        }
        for (server in servers.take(PDM_OVERVIEW_EACH)) launch {
            val before = state.value.backups[server.scope] ?: PdmPart()
            // Datacenter Manager just failed to reach it, so asking again would only hold a place.
            val answer = if (server.stale) before.copy(note = server.error ?: "This backup server does not answer.")
                else part(asked, before, "this backup server") { open -> backup(open, server.scope) }
            change(asked) { it.copy(backups = it.backups + (server.scope to answer)) }
        }
        if (withCeph) launch { ceph(asked) }
    }

    private suspend fun ceph(asked: Long) {
        val before = state.value.ceph
        val list = part(asked, before, "Ceph", absent = true) { open -> ceph(open).takeIf { it.isNotEmpty() } }
        val found = list.value
        if (found == null || list.note != null) return change(asked) { it.copy(ceph = list) }
        // What is known is shown at once; each cluster's own answer replaces its line when it comes.
        val asking = found.take(PDM_OVERVIEW_EACH)
        val known = before.value.orEmpty().associateBy { it.id }
        change(asked) { now -> now.copy(ceph = list.copy(value = found.map { line -> if (line in asking) known[line.id] ?: line else line })) }
        coroutineScope {
            for (line in asking) launch {
                val own = part(asked, PdmPart<PdmCephCluster>(), "this Ceph cluster") { open -> cephSummary(open, line.id) }.value
                val full = own?.copy(name = line.name, scopes = line.scopes, health = own.health ?: line.health) ?: line
                change(asked) { now -> now.copy(ceph = now.ceph.copy(value = now.ceph.value?.map { if (it.id == full.id) full else it })) }
            }
        }
    }

    private fun change(asked: Long, to: (PdmOverviewState) -> PdmOverviewState) { if (current(asked)) mutableState.update(to) }

    /**
     * Reads one part. A refusal hides that part and it is not asked again in this session; a failure keeps the last value with a
     * note. Only a refused sign-in ends the session, as everywhere.
     */
    private suspend fun <T : Any> part(
        asked: Long, before: PdmPart<T>, what: String, absent: Boolean = false, read: suspend PdmMetricReads.(Connection) -> T?,
    ): PdmPart<T> {
        val source = reads ?: return before
        if (before.hidden) return before
        return slots.withPermit {
            val open = connection()
            if (open == null || !current(asked)) return@withPermit before
            try {
                PdmPart(source.read(open), readAt = clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionExpiredException) {
                if (current(asked)) expire(asked)
                before
            } catch (e: GuestPermissionException) {
                PdmPart(note = "This sign-in may not see $what.", hidden = true)
            } catch (e: Exception) {
                if (absent && e.message == PDM_NOT_FOUND) PdmPart(readAt = clock()) else before.copy(note = pdmProblem(e))
            }
        }
    }
}

private val gatewayAnswer = Regex("The server returned HTTP 50[24]\\.")

/** Datacenter Manager answers 502 or 504 when it was the cluster that failed. */
internal fun pdmProblem(error: Exception): String =
    if (error.message.orEmpty().matches(gatewayAnswer)) "Datacenter Manager cannot reach it right now." else readableError(error)
