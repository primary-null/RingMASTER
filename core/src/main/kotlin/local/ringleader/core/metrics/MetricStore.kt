package local.ringleader.core.metrics

/** How long samples stay in memory. */
internal const val METRIC_KEEP_SECONDS = 3 * 3600.0
/**
 * The most samples held at once, over all keys. A sample takes 17 bytes (time, value, source) and a ring keeps at most a
 * quarter more room than it uses. 200 guests with 14 keys at 10 s for 3 hours are 200 x 14 x 1080 = 3.0 million samples:
 * about 51 MB, 64 MB at worst. One guest page read every 2 s adds 5400 samples for each of its keys, about 5 MB for 50 keys.
 */
internal const val METRIC_POINT_LIMIT = 4_000_000
/**
 * The part of it the paired Engines may fill. The fine rows of a node with 120 keys on an open page take 180 a second and a
 * half, so they reach back about two hours; a day of minutes takes 1440 a key, which is enough for about 400 keys. When it is
 * full the Engines' time gets shorter, never Proxmox's.
 */
internal const val ENGINE_FINE_LIMIT = 400_000
internal const val ENGINE_LONG_LIMIT = 600_000
/** An Engine keeps a day. */
internal const val ENGINE_LONG_KEEP = 24 * 3600.0

private const val RING_START = 16
private const val SWEEP_SECONDS = 300.0

/** The samples of one key in time order: a ring that grows by a quarter when it is full. */
internal class MetricRing {
    private var times = DoubleArray(RING_START)
    private var values = DoubleArray(RING_START)
    private var sources = ByteArray(RING_START)
    private var head = 0
    var size = 0
        private set
    /** When something was last added, on this computer's clock. */
    var touched = 0.0

    private fun slot(i: Int): Int { val at = head + i; return if (at >= times.size) at - times.size else at }
    fun time(i: Int) = times[slot(i)]
    fun value(i: Int) = values[slot(i)]
    fun source(i: Int): MetricSource = MetricSource.entries[sources[slot(i)].toInt()]
    val newest get() = if (size == 0) Double.NEGATIVE_INFINITY else time(size - 1)

    /** The first index at or after [time]. */
    fun indexOf(time: Double): Int {
        if (size == 0 || newest < time) return size
        var lo = 0
        var hi = size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (time(mid) < time) lo = mid + 1 else hi = mid }
        return lo
    }

    /** False when a sample of this exact time was replaced. A late sample is put in its place in time. */
    fun put(time: Double, value: Double, source: MetricSource): Boolean {
        val at = indexOf(time)
        val fresh = at == size || time(at) != time
        if (fresh) {
            if (size == times.size) resize(size + size / 4 + RING_START)
            size++
            for (i in size - 1 downTo at + 1) {
                val to = slot(i)
                val from = slot(i - 1)
                times[to] = times[from]; values[to] = values[from]; sources[to] = sources[from]
            }
        }
        val slot = slot(at)
        times[slot] = time; values[slot] = value; sources[slot] = source.ordinal.toByte()
        return fresh
    }

    /** Drops the samples before [time] and says how many they were. */
    fun dropBefore(time: Double): Int {
        val gone = indexOf(time)
        if (gone == 0) return 0
        head = slot(gone)
        size -= gone
        if (times.size > 4 * RING_START && size * 2 < times.size) resize(size + size / 4 + RING_START)
        return gone
    }

    private fun resize(room: Int) {
        val newTimes = DoubleArray(room)
        val newValues = DoubleArray(room)
        val newSources = ByteArray(room)
        for (i in 0 until size) { val s = slot(i); newTimes[i] = times[s]; newValues[i] = values[s]; newSources[i] = sources[s] }
        times = newTimes; values = newValues; sources = newSources; head = 0
    }
}

/**
 * The samples read while the app is open, in memory only. No lock: like the workspace, it is used on the UI dispatcher.
 *
 * A second sample of the same moment replaces the first. A late one is put in its place, unless it is older than what is
 * still kept. Each key keeps [keep] seconds back from its own newest sample, so one node with a wrong clock cannot push out
 * the others. When all keys together pass [limit], the time kept gets shorter for every key alike until they fit.
 */
class MetricStore(
    private val keep: Double = METRIC_KEEP_SECONDS, private val limit: Int = METRIC_POINT_LIMIT, private val clock: () -> Double,
) {
    private val rings = HashMap<MetricKey, MetricRing>()
    private var window = keep
    private var swept = Double.NaN
    /** Samples held now. */
    var held = 0
        private set
    /** Called with every recorded batch, before [record] returns. An archive on disk listens here. */
    var listener: ((List<MetricPoint>) -> Unit)? = null

    fun record(points: List<MetricPoint>, source: MetricSource) {
        if (points.isEmpty()) return
        val now = clock()
        for (point in points) {
            if (!point.time.isFinite() || !point.value.isFinite()) continue
            val ring = rings.getOrPut(point.key) { MetricRing() }
            if (point.time < ring.newest - window) continue
            if (ring.put(point.time, point.value, source)) held++
            ring.touched = now
            // In steps of a minute's worth, so a full ring does not move its start for every sample.
            if (ring.newest - ring.time(0) > window + 60) held -= ring.dropBefore(ring.newest - window)
        }
        if (held > limit) shorten()
        if (swept.isNaN()) swept = now
        if (now - swept >= SWEEP_SECONDS || now < swept) sweep(now)
        listener?.invoke(points)
    }

    private fun shorten() {
        while (held > limit * 0.95 && window > 60) {
            window *= 0.9
            for (ring in rings.values) held -= ring.dropBefore(ring.newest - window)
        }
    }

    /** Forgets keys nothing was added to for as long as samples are kept (a deleted guest), and lets a shortened time recover. */
    private fun sweep(now: Double) {
        swept = now
        rings.values.removeIf { ring -> (now - ring.touched > keep).also { if (it) held -= ring.size } }
        if (window < keep && held < limit / 2) window = minOf(keep, window * 1.2)
    }

    /**
     * The samples of [key] from [from] to [to]. One NaN stands between two samples that are further apart than
     * [METRIC_GAP_STEPS] times the usual step around them. Empty when there are none.
     */
    fun slice(key: MetricKey, from: Double, to: Double): MetricBand {
        val ring = rings[key] ?: return MetricBand.Empty
        val start = ring.indexOf(from)
        var end = ring.indexOf(to)
        if (end < ring.size && ring.time(end) == to) end++
        val count = end - start
        if (count <= 0) return MetricBand.Empty
        val sourceOf = { i: Int -> ring.source(start + i) }
        val times = DoubleArray(count) { ring.time(start + it) }
        val steps = usualSteps(times, count, sourceOf)
        val gap = BooleanArray(steps.size) { times[it + 1] - times[it] > METRIC_GAP_STEPS * steps[it] }
        val length = count + gap.count { it }
        val outTimes = DoubleArray(length)
        val outValues = DoubleArray(length)
        val stretches = StretchBuilder()
        var at = 0
        for (i in 0 until count) {
            outTimes[at] = times[i]; outValues[at++] = ring.value(start + i)
            stretches.add(times[i], paceAt(i, times, count, gap, sourceOf), sourceOf(i))
            if (i < gap.size && gap[i]) { outTimes[at] = (times[i] + times[i + 1]) / 2; outValues[at++] = Double.NaN }
        }
        return MetricBand(outTimes, outValues, stretches = stretches.build())
    }

    /** Every key of [target] that has a sample. */
    fun keys(target: MetricTarget): Set<MetricKey> =
        rings.entries.mapNotNullTo(HashSet()) { (key, ring) -> key.takeIf { it.target == target && ring.size > 0 } }

    fun forget(target: MetricTarget) {
        rings.entries.removeIf { (key, ring) -> (key.target == target).also { if (it) held -= ring.size } }
    }

    fun clear() {
        rings.clear()
        held = 0; window = keep; swept = Double.NaN
    }
}
