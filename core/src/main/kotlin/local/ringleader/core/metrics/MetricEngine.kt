package local.ringleader.core.metrics

import java.time.Duration
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import local.ringleader.core.AnswerRefusedException
import local.ringleader.core.Connection
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.Guest
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.LoginRefusedException
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PdmMetricReads
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.TwoFactorRequiredException
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.archive.OpenArchive

internal const val METRIC_NOTE_EXPORT = "10-second history needs Proxmox VE 8.2.5 and audit rights on the whole cluster."
internal const val METRIC_NOTE_PDM = 
    "Datacenter Manager keeps one reading a minute. Connect directly to a cluster for 10-second and per-disk detail."
internal const val METRIC_NOTE_WAITING = "The 10-second readings stopped arriving. Trying again."

private const val EXPORT_PACE_MS = 10_000L
private const val GUEST_PACE_MS = 2_000L
private const val NODE_PACE_MS = 5_000L
/** Between the two parts of the first history read, and between nodes that are read one by one. */
private const val PART_PAUSE_MS = 1_000L
private const val NODE_PAUSE_MS = 500L
private const val RECENT_SECONDS = 300.0
/** About as far back as Proxmox keeps its 10-second samples. */
private const val OLDER_SECONDS = 1_800.0
/** Proxmox refreshes its numbers every 10 seconds, so the inventory is recorded at most that often however fast it is read. */
private const val INVENTORY_SPACING = 9.0
private const val FAILURES_BEFORE_NOTE = 3
/** Points recorded without letting the interface draw in between. */
private const val RECORD_AT_ONCE = 20_000

/** Turns one source's readings into points. It remembers the reading before, so every source has its own. */
internal fun interface MetricConversion { fun convert(batch: MetricBatch, repeats: Boolean): List<MetricPoint> }

/** True for the answers of a server that has no metrics export (Proxmox VE before 8.2.5): HTTP 400, 404 and 501. */
internal fun exportMissing(error: Exception): Boolean = error is IllegalStateException && error.message.orEmpty().matches(missingAnswer)
private val missingAnswer = Regex("The server returned HTTP (400|404|501)\\.")

/**
 * Collects samples while the app is open and answers [read] from them and from Proxmox's own history.
 *
 * It follows the workspace's state from [watch] until the session ends. It reads only while the session is live, its
 * certificate is accepted and the first inventory has arrived. A new session starts empty. Every read is a GET.
 *
 * Confined like the workspace: every function and coroutine here runs on [scope]'s dispatcher, so nothing has a lock. Only
 * reading and converting a reply happens on [worker].
 *
 * While a target is in [focus] it is read directly, more often than the export. Both sources then know the same values at
 * slightly different moments, and a line that switched between them would zigzag. So for each key the direct readings win
 * from the first of an unbroken run until a moment after its last one, and other points in that time are not recorded. When the
 * direct readings stop, the export's are used again.
 */
class MetricEngine internal constructor(
    private val scope: CoroutineScope,
    private val state: StateFlow<WorkspaceState>,
    private val connection: () -> Connection?,
    private val inView: () -> Boolean,
    /** Null reads nothing from the server: samples then come from the inventory alone. */
    private val gateway: MetricGateway?,
    private val expire: (epoch: Long, message: String?) -> Unit,
    private val conversion: () -> MetricConversion,
    private val inventory: (Overview, Double) -> MetricBatch,
    history: HistoryRead,
    private val clock: () -> Instant = { Instant.now() },
    private val worker: CoroutineContext = Dispatchers.Default,
    /** Opens the saved history of a server, or null to keep samples in memory only. */
    private val openArchive: MetricArchiveOpener? = null,
    /** The paired Engines, or null when this session has none to ask. */
    engineReads: EngineMetricReads? = null,
    /** Live reads through Datacenter Manager, or null when this session has none. */
    private val datacenter: PdmMetricReads? = null,
) : MetricData, AutoCloseable {
    /** Recent: the last five minutes. Clock: the newest samples only, which show the server's time. Older: half an hour. */
    private enum class Backfill { Recent, Clock, Older, Done }
    private class LiveRun(val from: Double, var to: Double, var hold: Double)

    private val mutableFeed = MutableStateFlow(MetricFeedState())
    override val feed: StateFlow<MetricFeedState> = mutableFeed.asStateFlow()

    private val engineFeed = engineReads?.let { reads ->
        EngineMetricFeed(
            reads, targetOf = { engineTarget(it.place, connection()?.remoteKey) }, running = ::isRunning, allowed = { ready && inView() },
            clock = ::now, shift = { serverClock.offset }, worker = worker, recorded = { published(null) },
        )
    }
    private val store = MetricStore(limit = METRIC_POINT_LIMIT - if (engineFeed == null) 0 else ENGINE_FINE_LIMIT + ENGINE_LONG_LIMIT, clock = ::now)
        .apply { if (openArchive != null) listener = { archive?.append(it) } }
    private val reader = MetricReader(
        store, ServerHistoryBands(history, clock = ::now), { archive }, ::now,
        engine = { key, from, to -> engineFeed?.store?.rows(key, from, to) ?: MetricRows() },
        datacenter = DatacenterHistory(history, ::now, ::silence),
    )

    private var archive: OpenArchive? = null
    private var watcher: Job? = null
    /** The watcher's own scope while it runs: the loops are its children and end with it. */
    private var session: CoroutineScope? = null
    private var epoch: Long? = null
    private var ready = false

    private var exportJob: Job? = null
    private var exportConversion = conversion()
    private var backfill = Backfill.Recent
    private var clockRead = false
    private var lastExport = Double.NaN
    /** Why the export is not asked again in this session, or null while it may be. */
    private var refused: String? = null
    /** The shortest span in seconds the server's whole answer was too large for. Longer ones are read node by node at once. */
    private var tooWide = Double.POSITIVE_INFINITY
    /** An export was asked for and its points are not all recorded. */
    private var unfinished = false
    private val serverClock = ServerClock()

    private var inventoryConversion = conversion()
    private var inventorySeen: Instant? = null
    private var inventoryAt = Double.NEGATIVE_INFINITY

    private val owners = LinkedHashMap<Any, MetricTarget>()
    private var focused: MetricTarget? = null
    private var focusJob: Job? = null
    private val denied = HashSet<MetricTarget>()
    private val liveRuns = HashMap<MetricKey, LiveRun>()

    private fun now(): Double = clock().toEpochMilli() / 1000.0
    private fun serverNow(): Double = now() + serverClock.offset

    /** Follows the session that was just opened. It ends by itself when the session does. */
    fun watch() {
        watcher?.cancel()
        reset()
        watcher = scope.launch {
            session = this
            state.takeWhile { it.connected }.collect { follow(it) }
            session = null
            reset()
        }
    }

    override fun close() {
        watcher?.cancel()
        watcher = null; session = null
        reset()
    }

    override suspend fun read(request: MetricRequest): MetricAnswer = reader.read(request)

    override fun keys(target: MetricTarget): Set<MetricKey> =
        if (target is MetricTarget.Inside) engineFeed?.store?.keys(target).orEmpty() else store.keys(target)

    override val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = engineFeed?.engines ?: MutableStateFlow(emptyMap())

    override fun focus(owner: Any, target: MetricTarget) {
        owners.remove(owner)
        owners[owner] = target
        followFocus()
    }

    override fun release(owner: Any) {
        owners.remove(owner)
        followFocus()
    }

    private fun follow(now: WorkspaceState) {
        if (now.connectionEpoch != epoch) {
            if (epoch != null) reset()
            epoch = now.connectionEpoch
            archive = connection()?.let { openArchive?.invoke(it.remoteKey) }
        }
        ready = now.live && !now.certificateHold && now.overview != null
        if (!ready) {
            exportJob?.cancel(); exportJob = null
            followFocus()
            mutableFeed.update { it.copy(mode = MetricFeedMode.Idle, note = null) }
            return
        }
        val exporting = direct(now) && refused == null
        if (exporting && exportJob == null) exportJob = session?.launch { exportLoop(now.connectionEpoch) }
        if (!exporting) recordInventory(now)
        session?.let { engineFeed?.start(it) }
        followFocus()
    }

    private fun direct(now: WorkspaceState) = gateway != null && now.kind == DIRECT_PVE_KIND
    private fun readsLive(now: WorkspaceState) = direct(now) || (datacenter != null && now.kind == PDM_KIND)

    private fun remote(scope: String) = state.value.overview?.remotes?.singleOrNull { it.scope == scope }
    private fun silence(scope: String): String? = remote(scope)?.takeIf { it.stale }?.let { it.error ?: "No reason was given." }

    /** The session an answer was asked for is still open and wanted. */
    private fun current(asked: Long): Boolean = state.value.let {
        epoch == asked && it.connectionEpoch == asked && it.connected && it.live && !it.certificateHold
    }

    private fun reset() {
        exportJob?.cancel(); exportJob = null
        focusJob?.cancel(); focusJob = null
        engineFeed?.stop()
        focused = null; ready = false; epoch = null
        exportConversion = conversion(); inventoryConversion = conversion()
        backfill = Backfill.Recent; clockRead = false; lastExport = Double.NaN; refused = null; tooWide = Double.POSITIVE_INFINITY; unfinished = false
        serverClock.clear()
        inventorySeen = null; inventoryAt = Double.NEGATIVE_INFINITY
        denied.clear(); liveRuns.clear()
        store.clear(); reader.clear()
        archive?.close(); archive = null
        // The number still rises, so a view that remembers it reads again and finds nothing.
        mutableFeed.update { MetricFeedState(version = it.version + 1) }
    }

    // ---- The export, every 10 seconds for the whole cluster ----

    private suspend fun exportLoop(asked: Long) {
        val pace = MetricPace(EXPORT_PACE_MS)
        // The loop before was stopped in the middle of a read. Its conversion may already have used samples that were never
        // recorded, and may still be at work, so the last minutes are read again with a new one.
        if (unfinished) { unfinished = false; backfill = Backfill.Recent }
        while (current(asked)) {
            val started = clock()
            val wait = try {
                readExport(asked)
                if (!current(asked)) return
                mutableFeed.update { it.copy(mode = MetricFeedMode.Export, note = null) }
                pace.afterSuccess(since(started), if (backfill == Backfill.Done) EXPORT_PACE_MS else PART_PAUSE_MS)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!current(asked) || endedSession(e, asked)) return
                if (e is GuestPermissionException || (lastExport.isNaN() && exportMissing(e))) return refuseExport()
                pace.afterFailure().also {
                    if (pace.failures >= FAILURES_BEFORE_NOTE) mutableFeed.update { feed -> feed.copy(note = METRIC_NOTE_WAITING) }
                }
            }
            delay(wait)
        }
    }

    private fun since(started: Instant): Long = Duration.between(started, clock()).toMillis().coerceAtLeast(0)

    /** Ends the session for the errors the live loop ends it for. */
    private fun endedSession(error: Exception, asked: Long): Boolean {
        if (error !is SessionExpiredException && error !is TwoFactorRequiredException && error !is LoginRefusedException) return false
        expire(asked, error.message)
        return true
    }

    private fun refuseExport() {
        refused = METRIC_NOTE_EXPORT
        exportJob = null
        recordInventory(state.value)
    }

    /**
     * One step of the export: the last five minutes, then about half an hour, then only what is new. The second step
     * includes the first again, because rates need the counters in order; its points replace the same ones.
     */
    private suspend fun readExport(asked: Long) {
        if (!lastExport.isNaN() && now() - lastExport > OLDER_SECONDS) { backfill = Backfill.Recent; serverClock.forgetNodes() }
        val step = backfill
        val from = when (step) {
            Backfill.Recent -> serverNow() - RECENT_SECONDS
            Backfill.Clock -> null
            Backfill.Older -> serverNow() - OLDER_SECONDS
            Backfill.Done -> serverClock.since(now())
        }
        if (from == null || step != Backfill.Done) exportConversion = conversion()
        var some = false
        try {
            fetch(asked, from) { batch, points ->
                some = some || batch.gauges.isNotEmpty()
                serverClock.heard(batch, now())
                // The archive judges a sample's age by the server's clock, as its times are the server's.
                archive?.serverAhead(serverClock.offset)
                mutableFeed.update { it.copy(serverAhead = serverClock.offset) }
                record(points, MetricSource.Export, asked)
            }
        } catch (e: AnswerRefusedException) {
            // Too large even for one node. Go on without this part of the past; the next read asks for less.
            if (step == Backfill.Done) serverClock.forgetNodes()
            backfill = Backfill.Done
            if (from == null) throw e
            return
        } catch (e: Exception) {
            // The five minutes are asked for until they arrive; the longer part only once.
            if (step == Backfill.Older) backfill = Backfill.Done
            throw e
        }
        lastExport = now()
        backfill = when (step) {
            // Nothing in the last five minutes: the two clocks may differ.
            Backfill.Recent -> if (some) Backfill.Older else if (clockRead) Backfill.Done else Backfill.Clock
            Backfill.Clock -> { clockRead = true; if (!some) Backfill.Done else if (serverClock.offset != 0.0) Backfill.Recent else Backfill.Older }
            Backfill.Older, Backfill.Done -> Backfill.Done
        }
    }

    /** One read, or one after another for each node when the whole answer is too large. Never two at once. */
    private suspend fun fetch(asked: Long, from: Double?, take: suspend (MetricBatch, List<MetricPoint>) -> Unit) {
        val span = if (from == null) 0.0 else serverNow() - from
        if (span < tooWide) {
            try { return fetchOne(asked, from, null, take) }
            catch (e: AnswerRefusedException) { tooWide = span }
        }
        val nodes = state.value.overview?.members.orEmpty().filter { it.status == "online" }.map { it.name }
        var answered = false
        var failure: Exception? = null
        for ((i, node) in nodes.withIndex()) {
            if (i > 0) delay(NODE_PAUSE_MS)
            if (!current(asked)) return
            try { fetchOne(asked, from, node, take); answered = true }
            catch (e: CancellationException) { throw e }
            catch (e: SessionExpiredException) { throw e }
            catch (e: TwoFactorRequiredException) { throw e }
            catch (e: LoginRefusedException) { throw e }
            catch (e: GuestPermissionException) { throw e }
            catch (e: Exception) { failure = e }
        }
        if (!answered) throw failure ?: AnswerRefusedException("The server's answer was too large.")
    }

    private suspend fun fetchOne(asked: Long, from: Double?, node: String?, take: suspend (MetricBatch, List<MetricPoint>) -> Unit) {
        val open = connection() ?: return
        val source = gateway ?: return
        val convert = exportConversion
        unfinished = true
        val (batch, points) = try {
            withContext(worker) { source.export(open, from, from != null, node).let { it to convert.convert(it, false) } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { unfinished = false; throw e }
        if (!current(asked)) return
        take(batch, points)
        if (current(asked)) unfinished = false
    }

    // ---- The inventory, when there is no export ----

    private fun recordInventory(now: WorkspaceState) {
        val note = refused ?: METRIC_NOTE_PDM.takeIf { now.kind == PDM_KIND }
        mutableFeed.update { it.copy(mode = if (now.kind == PDM_KIND) MetricFeedMode.Datacenter else MetricFeedMode.Inventory, note = note) }
        val overview = now.overview ?: return
        val readAt = now.updatedAt ?: return
        if (readAt == inventorySeen) return
        inventorySeen = readAt
        val at = readAt.toEpochMilli() / 1000.0 + serverClock.offset
        if (at - inventoryAt in 0.0..<INVENTORY_SPACING) return
        inventoryAt = at
        recordNow(inventoryConversion.convert(inventory(overview, at), true), MetricSource.Inventory)
        published(at)
    }

    // ---- The target of the page that is open ----

    private fun followFocus() {
        // What runs inside a target is on the same page as the target itself.
        val shown = owners.values.lastOrNull()?.let { if (it is MetricTarget.Inside) it.of else it }
        engineFeed?.look(shown)
        val target = shown
            ?.takeIf { ready && readsLive(state.value) && (it is MetricTarget.Guest || it is MetricTarget.Node) && it !in denied }
        if (target == focused) return
        focusJob?.cancel()
        focused = target
        val asked = epoch
        focusJob = if (target == null || asked == null) null else session?.launch { focusLoop(target, asked) }
    }

    private suspend fun focusLoop(target: MetricTarget, asked: Long) {
        val paceMs = if (target is MetricTarget.Guest) GUEST_PACE_MS else NODE_PACE_MS
        val pace = MetricPace(paceMs)
        var convert = conversion()
        var skipped = false
        while (current(asked)) {
            val open = connection()
            if (open == null || !inView() || !readable(target)) {
                // Nothing is known about this time: the next reading must not make a rate with the one before it.
                if (!skipped) { convert = conversion(); skipped = true }
                delay(paceMs)
                continue
            }
            skipped = false
            val started = clock()
            val wait = try {
                val at = serverNow()
                val points = withContext(worker) { convert.convert(readTarget(open, target, at), false) }
                if (!current(asked)) return
                followLive(points, paceMs / 1000.0 * METRIC_GAP_STEPS)
                record(points, MetricSource.Live, asked)
                published(at)
                pace.afterSuccess(since(started))
            } catch (e: CancellationException) { throw e }
            catch (e: GuestPermissionException) {
                // The session goes on, and this target is left to the other sources.
                if (!current(asked)) return
                denied += target
                return
            } catch (e: Exception) {
                if (!current(asked) || endedSession(e, asked)) return
                pace.afterFailure()
            }
            delay(wait)
        }
    }

    private fun guest(target: MetricTarget.Guest): Guest? = state.value.overview?.guests?.singleOrNull { it.resource == target.resource }

    /** Only what the inventory lists as running or online is asked, and only of the kind of server that has it. */
    private fun readable(target: MetricTarget): Boolean = isRunning(target) && target.cluster.isNotEmpty() == (state.value.kind == PDM_KIND)

    private fun isRunning(target: MetricTarget): Boolean = when (target) {
        // A cluster that does not answer Datacenter Manager would only keep every read waiting.
        is MetricTarget.Guest -> guest(target)?.let { it.status == "running" && !it.template && silence(it.scope) == null } == true
        is MetricTarget.Node -> if (target.scope.isEmpty()) state.value.overview?.members?.any { it.name == target.name && it.status == "online" } == true
            else remote(target.scope)?.let { r -> !r.stale && r.resources.nodes.any { it.name == target.name && it.status == "online" } } == true
        else -> false
    }

    private suspend fun readTarget(open: Connection, target: MetricTarget, at: Double): MetricBatch {
        if (target.cluster.isNotEmpty()) return readDatacenter(open, target, at)
        val source = gateway ?: return MetricBatch()
        return when (target) {
            is MetricTarget.Guest -> guest(target)?.let { source.guest(open, it, at) } ?: MetricBatch()
            is MetricTarget.Node -> source.node(open, target.name, at)
            else -> MetricBatch()
        }
    }

    private suspend fun readDatacenter(open: Connection, target: MetricTarget, at: Double): MetricBatch = when (target) {
        is MetricTarget.Guest -> guest(target)?.let { datacenter?.guest(open, it, at) }
        is MetricTarget.Node -> datacenter?.node(open, target, at)
        else -> null
    } ?: MetricBatch()

    private fun followLive(points: List<MetricPoint>, hold: Double) {
        for (point in points) {
            val run = liveRuns[point.key]
            if (run == null || point.time > run.to + run.hold || point.time < run.from) liveRuns[point.key] = LiveRun(point.time, point.time, hold)
            else { run.to = maxOf(run.to, point.time); run.hold = hold }
        }
    }

    private fun knownLive(point: MetricPoint): Boolean = liveRuns[point.key]?.let { point.time >= it.from && point.time <= it.to + it.hold } == true

    // ---- Recording ----

    /** A half hour of a large cluster is hundreds of thousands of points, so the interface gets a turn in between. */
    private suspend fun record(points: List<MetricPoint>, source: MetricSource, asked: Long) {
        for (from in points.indices step RECORD_AT_ONCE) {
            if (from > 0) { yield(); currentCoroutineContext().ensureActive() }
            if (!current(asked)) return
            recordNow(points.subList(from, minOf(points.size, from + RECORD_AT_ONCE)), source)
        }
        if (source == MetricSource.Export && points.isNotEmpty()) published(serverClock.newest(now()))
    }

    private fun recordNow(points: List<MetricPoint>, source: MetricSource) =
        store.record(if (source == MetricSource.Live || liveRuns.isEmpty()) points else points.filterNot(::knownLive), source)

    private fun published(newest: Double?) = mutableFeed.update {
        it.copy(version = it.version + 1, newest = if (newest == null) it.newest else maxOf(newest, it.newest ?: newest))
    }
}
