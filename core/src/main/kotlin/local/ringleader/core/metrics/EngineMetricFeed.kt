package local.ringleader.core.metrics

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import local.ringleader.core.guesthelper.EngineMetricsReply
import local.ringleader.core.guesthelper.GUEST_HELPER_OUTDATED
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperLink

internal const val ENGINE_NOTE_GUEST_OFF = "The guest is not running."
internal const val ENGINE_NOTE_NODE_OFF = "The node is not online."
internal const val ENGINE_NOTE_TOKEN = "The Engine did not accept the pairing token. Pair it again."
internal const val ENGINE_NOTE_NO_TOKEN = "The password safe did not give out the pairing token. Unlock it, then open this page again."
internal const val ENGINE_NOTE_CERTIFICATE =
    "The Engine's certificate is not the paired one, so no token was sent. If the Engine was reinstalled, pair it again."
private const val ENGINE_NOTE_UNREADABLE = "The Engine could not be read. Trying again."

/** One row every ten seconds, and the live ones, while someone looks; one a minute for the long lines. */
private const val FINE_STEP = 10
private const val LONG_STEP = 60
private const val FINE_BACK_MS = 30 * 60_000L
private const val LOOKED_AT_PACE_MS = 2_000L
private const val LONG_PACE_MS = 60_000L
/** Between two parts of an answer that was cut, and how many parts one catch-up may have. */
private const val PART_PAUSE_MS = 500L
private const val PARTS_AT_MOST = 64
/** How often the feed looks whether it may read again: the window is hidden, or the guest is off. */
private const val IDLE_MS = 2_000L
private const val OUTDATED_PACE_MS = 10 * 60_000L
/** An answer that made no sense will hardly make sense two seconds later. */
private const val UNREADABLE_PACE_MS = 60_000L
private const val AT_ONCE = 3
/** One of the three is always left for the page that is open. */
private const val BACKGROUND_AT_ONCE = 2
private const val TURN_MS = 250L
private const val FAILURES_BEFORE_NOTE = 3
private const val RECORD_AT_ONCE = 20_000
/** The Engine's clock counts as this computer's while they differ less than this, so a moment never moves by a hair. */
private const val CLOCK_SLACK = 2.0
/** The time of an answer that took longer than this says little about the Engine's clock. */
private const val SLOW_ANSWER = 5.0

/**
 * What the Engines said, apart from the samples of Proxmox: an Engine is a guest's own claim, and one that floods its answers
 * must not push out anyone's but the Engines' own history. [fine] has the ten-second and live rows of the last hours, [long]
 * one row a minute for a day. Both are part of [METRIC_POINT_LIMIT].
 */
internal class EngineMetricStore(clock: () -> Double) {
    val fine = MetricStore(limit = ENGINE_FINE_LIMIT, clock = clock)
    val long = MetricStore(keep = ENGINE_LONG_KEEP, limit = ENGINE_LONG_LIMIT, clock = clock)

    /** The minutes fill what the fine rows leave open, so no moment is drawn twice. */
    fun rows(key: MetricKey, from: Double, to: Double): MetricRows = layer(
        fine.slice(key, from, to).toRows(MetricSource.Engine), long.slice(key, from, to).toRows(MetricSource.Engine),
    ) { rows, i -> rows.time(i)..rows.time(i) }

    fun keys(target: MetricTarget): Set<MetricKey> = fine.keys(target) + long.keys(target)
    fun forget(target: MetricTarget) { fine.forget(target); long.forget(target) }
    fun clear() { fine.clear(); long.clear() }
}

/**
 * Reads the paired Engines of the open session. The one on the target a page shows is read every 2 seconds, every other one
 * once a minute. First each gives its last half hour and then up to a day, one row a minute.
 *
 * At most three requests are under way, one for each Engine. A refused token or a changed certificate ends the reading of that
 * Engine: it is not asked again until it is paired anew. Errors stay here; they never end the Proxmox session.
 *
 * Confined like [MetricEngine]: everything but the request itself and the conversion ([worker]) runs on the UI dispatcher.
 */
internal class EngineMetricFeed(
    private val reads: EngineMetricReads,
    /** What a pairing belongs to in this session, or null when it is another server's. */
    private val targetOf: (GuestHelperLink) -> MetricTarget?,
    /** The inventory lists it as running or online. */
    private val running: (MetricTarget) -> Boolean,
    /** The session is live and its window is seen. */
    private val allowed: () -> Boolean,
    private val clock: () -> Double,
    /** Seconds the times of the other samples are ahead of [clock]: the server's clock, when it differs. */
    private val shift: () -> Double,
    private val worker: CoroutineContext,
    private val recorded: () -> Unit,
) {
    val store = EngineMetricStore { clock() + shift() }
    private val mutable = MutableStateFlow<Map<MetricTarget, EngineMetricState>>(emptyMap())
    val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = mutable.asStateFlow()

    private val readers = HashMap<MetricTarget, Reader>()
    private var watching: Job? = null
    private var looked: MetricTarget? = null
    private val slots = Semaphore(AT_ONCE)
    private val background = Semaphore(BACKGROUND_AT_ONCE)

    /** Follows the pairings within [session] until [stop]. */
    fun start(session: CoroutineScope) {
        if (watching != null) return
        watching = session.launch { reads.changes.collect { follow(session) } }
    }

    fun stop() {
        watching?.cancel(); watching = null
        readers.values.forEach { it.job?.cancel() }
        readers.clear()
        store.clear()
        mutable.value = emptyMap()
    }

    /** The node or guest whose page is open, or null. */
    fun look(target: MetricTarget?) {
        if (target == looked) return
        looked = target
        readers[target]?.wake?.trySend(Unit)
    }

    private fun follow(session: CoroutineScope) {
        val wanted = LinkedHashMap<MetricTarget, GuestHelperLink>()
        for (link in reads.links()) targetOf(link)?.let { wanted[it] = link }
        for (target in readers.keys.toList()) {
            val reader = readers.getValue(target)
            if (wanted[target]?.sameEngine(reader.link) == true) continue
            reader.job?.cancel()
            readers.remove(target)
            store.forget(target.inside())
            mutable.update { it - target }
        }
        for ((target, link) in wanted) {
            val reader = readers.getOrPut(target) {
                mutable.update { it + (target to EngineMetricState(EngineMetricStatus.Waiting, link.version)) }
                Reader(link, target)
            }
            // One that ended is asked again only if the reads allow it: see PairedEngineMetrics.
            if (reader.job?.isActive == true) reader.wake.trySend(Unit) else reader.job = session.launch { reader.run() }
        }
    }

    private fun GuestHelperLink.sameEngine(other: GuestHelperLink) = id == other.id && host == other.host && port == other.port && pin == other.pin
    private fun MetricTarget.inside() = MetricTarget.Inside(this)

    /** One line of questions: the rows after [since] at one step, page by page. */
    private inner class Track(target: MetricTarget, val step: Int, val into: MetricStore) {
        private val conversionOf = { EngineMetricConversion(target, step) }
        var conversion = conversionOf()
        /** Null: not asked yet. */
        var since: Long? = null
        var more = false
        var parts = 0
        var asked = Double.NEGATIVE_INFINITY

        fun restart() { conversion = conversionOf(); since = null; more = false; parts = 0; asked = Double.NEGATIVE_INFINITY }
        /** Milliseconds until it is asked again at a pace of [every]. */
        fun wait(every: Long): Long = if (more || asked.isInfinite()) 0 else (every - ((clock() - asked) * 1000).toLong()).coerceIn(0, every)
    }

    private inner class Reader(val link: GuestHelperLink, val target: MetricTarget) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var job: Job? = null
        private val fine = Track(target, FINE_STEP, store.fine)
        private val long = Track(target, LONG_STEP, store.long)
        private val pace = MetricPace(LOOKED_AT_PACE_MS)
        private var identified = false
        private var answered = false
        private var run: String? = null
        private var last: Track? = null
        /** Seconds from the Engine's clock to the times of the other samples. */
        private var offset = Double.NaN
        private var shifted = 0.0

        private fun lookedAt() = looked == target
        private suspend fun rest(millis: Long) { withTimeoutOrNull(millis) { wake.receive() } }
        private fun say(change: (EngineMetricState) -> EngineMetricState) =
            mutable.update { all -> all[target]?.let { all + (target to change(it)) } ?: all }

        suspend fun run() {
            while (true) {
                if (!allowed()) { rest(IDLE_MS); continue }
                if (!running(target)) {
                    val note = if (target is MetricTarget.Node) ENGINE_NOTE_NODE_OFF else ENGINE_NOTE_GUEST_OFF
                    say { it.copy(status = EngineMetricStatus.Waiting, note = note) }
                    rest(IDLE_MS)
                    continue
                }
                val due = if (identified) untilDue() else 0
                if (due > 0) { rest(due); continue }
                val started = clock()
                val wait = try {
                    turn { if (identified) next(choose()) else identify() }
                    pace.afterSuccess(((clock() - started) * 1000).toLong().coerceAtLeast(0), PART_PAUSE_MS)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed(e) ?: return }
                rest(wait)
            }
        }

        /** The last half hour is read once by itself; after that the ten-second rows are read only while someone looks. */
        private fun fineWait(): Long = if (fine.since == null || fine.more || lookedAt()) fine.wait(LOOKED_AT_PACE_MS) else Long.MAX_VALUE
        private fun untilDue(): Long = minOf(fineWait(), long.wait(LONG_PACE_MS))

        /** Both are due while a day is read on an open page: they take turns. */
        private fun choose(): Track = if (fineWait() > 0 || (last == fine && long.wait(LONG_PACE_MS) == 0L)) long else fine

        /** Waiting for a turn in the background ends at once when this one's page opens. */
        private suspend fun turn(ask: suspend () -> Unit) {
            while (!lookedAt()) {
                if (!background.tryAcquire()) { rest(TURN_MS); continue }
                try { return slots.withPermit { ask() } } finally { background.release() }
            }
            slots.withPermit { ask() }
        }

        private suspend fun identify() {
            if (!allowed()) return
            val asked = clock()
            val who = reads.identify(link)
            tune(who.nowEpochSecond.toDouble(), asked)
            identified = true
            say { it.copy(version = who.version) }
        }

        private suspend fun next(track: Track) {
            // The turn may have come much later.
            if (!allowed()) return
            if (shifted != shift()) {
                // The other samples moved to the server's clock, so these are placed anew.
                store.forget(target.inside())
                offset = Double.NaN.takeIf { offset.isNaN() } ?: (offset + shift() - shifted)
                shifted = shift()
                fine.restart(); long.restart()
            }
            last = track
            val asked = clock()
            track.asked = asked
            val now = ((asked + shift() - offset) * 1000).toLong()
            val since = if (track === long) long.since ?: 0 else maxOf(fine.since ?: 0, now - FINE_BACK_MS, 0)
            val reply = reads.metrics(link, since, track.step)
            tune(reply.now / 1000.0, asked)
            answered = true
            if (run != null && run != reply.run) {
                // Started again, or its clock was set back: rows of the new run may lie before `since`.
                run = reply.run
                fine.restart(); long.restart()
                return
            }
            run = reply.run
            track.parts = if (reply.more) track.parts + 1 else 0
            if (track.parts > PARTS_AT_MOST) {
                track.parts = 0; track.more = false
                throw GuestHelperException(GuestHelperFailure.Malformed, "The Engine's answer has no end.")
            }
            take(track, reply)
            track.since = reply.times.lastOrNull() ?: since
            track.more = reply.more
        }

        private suspend fun take(track: Track, reply: EngineMetricsReply) {
            val from = clock() + shift() - ENGINE_LONG_KEEP
            val place = offset
            val conversion = track.conversion
            val (points, limits) = withContext(worker) {
                conversion.convert(reply) { ms -> ms / 1000.0 + place }.filter { it.time >= from } to engineLimits(reply.series)
            }
            for (at in points.indices step RECORD_AT_ONCE) {
                if (at > 0) yield()
                track.into.record(points.subList(at, minOf(points.size, at + RECORD_AT_ONCE)), MetricSource.Engine)
            }
            say { was ->
                was.copy(
                    status = EngineMetricStatus.Reading, note = null, cores = reply.cores, limits = limits,
                    oldest = reply.oldest?.let { it / 1000.0 + place },
                    newest = reply.times.lastOrNull()?.let { it / 1000.0 + place }?.let { maxOf(it, was.newest ?: it) } ?: was.newest,
                )
            }
            if (points.isNotEmpty()) recorded()
        }

        /** Learns the Engine's clock from an answer that says [theirs]. It stays as it is while it is about right. */
        private fun tune(theirs: Double, asked: Double) {
            val received = clock()
            if (!offset.isNaN() && received - asked > SLOW_ANSWER) return
            val seen = (asked + received) / 2 + shift() - theirs
            if (offset.isNaN()) { offset = if (kotlin.math.abs(seen) > CLOCK_SLACK) seen else 0.0; shifted = shift() }
            else if (kotlin.math.abs(seen - offset) > CLOCK_SLACK) offset = seen
        }

        /** Says what went wrong and how long to wait; null ends the reading of this Engine. */
        private fun failed(e: Exception): Long? {
            fun stop(status: EngineMetricStatus, note: String): Long? { say { it.copy(status = status, note = note) }; return null }
            val failure = (e as? GuestHelperException)?.failure
            val wait = maxOf(pace.afterFailure(), if (lookedAt()) 0 else LONG_PACE_MS)
            return when (failure) {
                GuestHelperFailure.WrongToken, GuestHelperFailure.LockedOut -> stop(EngineMetricStatus.TokenRefused, ENGINE_NOTE_TOKEN)
                GuestHelperFailure.CertificateChanged -> stop(EngineMetricStatus.CertificateChanged, ENGINE_NOTE_CERTIFICATE)
                // Nothing was sent. The safe is asked again only when the person opens a page of this target.
                GuestHelperFailure.NoToken -> { stop(EngineMetricStatus.TokenRefused, ENGINE_NOTE_NO_TOKEN); Long.MAX_VALUE }
                GuestHelperFailure.Outdated -> { stop(EngineMetricStatus.Outdated, GUEST_HELPER_OUTDATED); OUTDATED_PACE_MS }
                GuestHelperFailure.Malformed, GuestHelperFailure.UnknownApi, GuestHelperFailure.TooLarge, GuestHelperFailure.NotAnEngine -> {
                    stop(EngineMetricStatus.Unreachable, e.message ?: ENGINE_NOTE_UNREADABLE)
                    maxOf(wait, UNREADABLE_PACE_MS)
                }
                else -> {
                    if (!answered || pace.failures >= FAILURES_BEFORE_NOTE) {
                        stop(EngineMetricStatus.Unreachable, if (failure == null) ENGINE_NOTE_UNREADABLE else e.message ?: ENGINE_NOTE_UNREADABLE)
                    }
                    wait
                }
            }
        }
    }
}
