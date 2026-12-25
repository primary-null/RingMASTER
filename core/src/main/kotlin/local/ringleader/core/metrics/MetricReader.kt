package local.ringleader.core.metrics

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Samples kept beyond the app's memory: [local.ringleader.core.metrics.archive.MetricArchives]. */
interface MetricArchive {
    fun append(points: List<MetricPoint>)
    suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand?
    /** Samples appended from now on carry the time of a server whose clock is [seconds] ahead of this computer's. */
    fun serverAhead(seconds: Double) = Unit
}

/** A hole shorter than this is not worth a history read: Proxmox's finest row stands for one minute. */
private const val HOLE_WORTH_READING = 120.0
/** A page asks again with every new sample. What is saved on disk is older than that and is not read again each time. */
private const val ARCHIVE_FRESH_SECONDS = 30.0

/** Local samples stand for a moment, not for a stretch of time. */
private fun moment(rows: MetricRows, i: Int) = rows.time(i)..rows.time(i)

/**
 * Answers one request by laying what is known in layers: samples in memory, then the archive, then Proxmox's own history.
 * A lower layer only fills holes of the one above, so no moment is drawn from two sources and nothing is made up.
 */
internal class MetricReader(
    private val store: MetricStore,
    private val server: ServerHistoryBands,
    /** The saved history of the server this session is on, if any. */
    private val archive: () -> MetricArchive?,
    private val clock: () -> Double,
    /** What the Engine on a target said. Nothing else knows these values, so no other layer is asked for them. */
    private val engine: (MetricKey, Double, Double) -> MetricRows = { _, _, _ -> MetricRows() },
    /** Where the history of a target in Datacenter Manager comes from. */
    private val datacenter: DatacenterHistory? = null,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private var session = 0L

    private class Saved(val from: Double, val to: Double, val at: Double, val rows: MetricRows?)
    /** What the archive said lately, for each key and length of time. */
    private val kept = HashMap<Pair<MetricKey, Long>, Saved>()

    suspend fun read(request: MetricRequest): MetricAnswer {
        val from = request.from
        val to = request.to
        if (!from.isFinite() || !to.isFinite() || to <= from) return MetricAnswer(emptyMap())
        val keys = request.keys.distinct()
        val asked = session
        val archived = HashMap<MetricKey, MetricRows>()
        val saved = archive()
        kept.values.removeIf { clock() - it.at !in 0.0..<ARCHIVE_FRESH_SECONDS }
        if (saved != null) for (key in keys) {
            if (key.target is MetricTarget.Inside) continue
            // A window the memory covers needs no disk.
            if (store.slice(key, from, to).toRows(MetricSource.Export).longestHole(from, minOf(to, clock())) < HOLE_WORTH_READING) continue
            fromArchive(saved, key, from, to)?.let { archived[key] = it }
        }
        if (asked != session) return MetricAnswer(emptyMap())
        fun local(key: MetricKey): MetricRows {
            if (key.target is MetricTarget.Inside) return engine(key, from, to)
            val memory = store.slice(key, from, to).toRows(MetricSource.Export)
            return archived[key]?.let { layer(memory, it, ::moment) } ?: memory
        }
        var known = keys.associateWith(::local)
        val end = minOf(to, clock())
        val wanted = keys.filter { historyField(it) != null && known.getValue(it).longestHole(from, end) >= HOLE_WORTH_READING }
        val recent = maxOf(from, clock() - DATACENTER_RECENT_SECONDS)
        val behind = wanted.filter { it.target.cluster.isNotEmpty() && known.getValue(it).longestHole(recent, end) >= HOLE_WORTH_READING }
        val history = readHistory(wanted.mapTo(LinkedHashSet()) { it.target }, clock() - from, behind.mapTo(HashSet()) { it.target.cluster })
        // The session changed while the server was answering: this is another server's data.
        if (asked != session) return MetricAnswer(emptyMap())
        // Samples may have arrived meanwhile.
        if (history.isNotEmpty()) known = keys.associateWith(::local)
        val bands = LinkedHashMap<MetricKey, MetricBand>()
        for (key in keys) {
            val mine = known.getValue(key)
            val older = if (key in wanted) history[key.target]?.rows(key, from, to, clock()) else null
            (if (older == null) mine else layer(mine, older, ::rrdSpan)).toBand()?.let { bands[key] = it }
        }
        return MetricAnswer(bands, note(keys, known, history.values, from), historyFailed = history.values.any { it.error != null })
    }

    /** The saved rows from [from] to [to]. What came since an answer that is reused is in memory. */
    private suspend fun fromArchive(archive: MetricArchive, key: MetricKey, from: Double, to: Double): MetricRows? {
        val id = key to (to - from).roundToLong()
        val known = kept[id]?.takeIf { clock() - it.at in 0.0..<ARCHIVE_FRESH_SECONDS && from >= it.from && to - it.to < ARCHIVE_FRESH_SECONDS }
        if (known != null) {
            val rows = known.rows ?: return null
            return MetricRows(rows.size).also { out -> for (i in 0 until rows.size) if (rows.time(i) in from..to) out.copy(rows, i) }
        }
        val asked = session
        val rows = archive.read(key, from, to)?.toRows(MetricSource.Archive)
        if (asked == session) kept[id] = Saved(from, to, clock(), rows)
        return rows
    }

    /** [behind]: the clusters whose newest minutes are missing here. */
    private suspend fun readHistory(targets: Set<MetricTarget>, back: Double, behind: Set<String>): Map<MetricTarget, ServerHistory> {
        if (targets.isEmpty()) return emptyMap()
        server.tidy(); datacenter?.tidy()
        return coroutineScope { targets.map { target -> async { target to history(target, back, behind) } }.awaitAll() }.toMap()
    }

    private suspend fun history(target: MetricTarget, back: Double, behind: Set<String>): ServerHistory =
        if (datacenter == null || target.cluster.isEmpty()) server.history(target, historyTimeframe(back))
        else datacenter.history(target, datacenterTimeframe(back), target.cluster in behind)

    private fun note(keys: List<MetricKey>, known: Map<MetricKey, MetricRows>, history: Collection<ServerHistory>, from: Double): String? {
        val failed = history.firstNotNullOfOrNull { it.error }?.let { "Older values are missing. $it" }
        fun first(key: MetricKey): Double? { val rows = known.getValue(key); return (0 until rows.size).firstOrNull(rows::hasValue)?.let(rows::time) }
        val (inside, others) = keys.partition { it.target is MetricTarget.Inside }
        val begins = inside.mapNotNull(::first).minOrNull()
        val engine = when {
            inside.isEmpty() || (begins != null && begins <= from + HOLE_WORTH_READING) -> null
            begins == null -> "The Engine has no readings for this time."
            else -> "The Engine's readings start at ${clockText(begins)}. It keeps them for up to 24 hours, in memory only."
        }
        val short = others.filter { historyField(it) == null }.map(::first).filter { it == null || it > from + HOLE_WORTH_READING }
        val since = short.filterNotNull().minOrNull()
        val keeper = if (short.isNotEmpty() && others.any { it.target.cluster.isNotEmpty() }) "Datacenter Manager" else "Proxmox"
        val local = when {
            short.isEmpty() -> null
            since == null -> "$keeper keeps no history of some of these values, and none have been read yet."
            else -> "$keeper keeps no history of some of these values. They are shown since ${clockText(since)}, when this app first read them."
        }
        return listOfNotNull(datacenter?.note(keys.map { it.target }), failed, local, engine).joinToString(" ").ifEmpty { null }
    }

    private fun clockText(time: Double): String {
        val pattern = if (clock() - time > 20 * 3600) "d MMM HH:mm" else "HH:mm"
        return DateTimeFormatter.ofPattern(pattern).format(Instant.ofEpochMilli((time * 1000).toLong()).atZone(zone()))
    }

    fun clear() { session++; kept.clear(); server.clear(); datacenter?.clear() }
}
