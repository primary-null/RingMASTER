package local.ringleader.core.metrics

import kotlin.math.ceil
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.ringleader.core.nextLiveBackoff

/** A read that took a while is followed by three times that long without one, so a slow server works for us a quarter of the time. */
private const val REST_AFTER_READ = 3
private const val LONGEST_REST_MS = 90_000L

/** How long one loop waits between reads: its own pace, longer when the server is slow, and the live loop's steps after errors. */
internal class MetricPace(private val paceMs: Long) {
    private var backoff: Int? = null
    var failures = 0
        private set

    /** The wait after a read that took [tookMs]. From start to start it is at least [pace] and four times the read. */
    fun afterSuccess(tookMs: Long, pace: Long = paceMs): Long {
        backoff = null; failures = 0
        return maxOf(pace - tookMs, minOf(REST_AFTER_READ * tookMs, LONGEST_REST_MS))
    }

    fun afterFailure(): Long {
        failures++
        val next = nextLiveBackoff(backoff)
        backoff = next
        return maxOf(paceMs, next * 1000L)
    }
}

/**
 * Spreads history reads out: [AT_ONCE] may start together, so one opened page fills at once, and then one every
 * [HISTORY_PACE_SECONDS]. A list of two hundred guests is then read over a minute or two instead of all at once. Whoever is
 * cancelled while waiting used nothing up.
 */
internal class HistoryPace(private val clock: () -> Double) {
    private val line = Mutex()
    /** When every read so far would have started at the slow pace. */
    private var due = Double.NEGATIVE_INFINITY

    suspend fun turn() = line.withLock {
        val now = clock()
        // Further ahead than it can be: the clock was set back.
        if (due > now + AT_ONCE * HISTORY_PACE_SECONDS + 1.0) due = now
        val wait = due - (AT_ONCE - 1) * HISTORY_PACE_SECONDS - now
        if (wait > 0) delay(ceil(wait * 1000).toLong())
        due = maxOf(due, clock()) + HISTORY_PACE_SECONDS
    }

    private companion object { const val AT_ONCE = 4 }
}
internal const val HISTORY_PACE_SECONDS = 0.5

/**
 * The server's clock as far as its samples show it. Every node stamps its samples itself, about every 10 seconds and not at
 * the same moment as the others.
 */
internal class ServerClock {
    private class Node(var newest: Double, var heard: Double)

    private val nodes = HashMap<String, Node>()
    private var estimate = Double.NaN
    /** Seconds to add to this computer's clock. Zero unless the two differ clearly, and then steady, so rates stay exact. */
    var offset = 0.0
        private set

    /** Takes note of a batch received at [now] on this computer's clock. */
    fun heard(batch: MetricBatch, now: Double) {
        var moved = false
        for (reading in batch.gauges) {
            val name = (reading.key.target as? MetricTarget.Node)?.name ?: continue
            val node = nodes[name]
            if (node == null) nodes[name] = Node(reading.time, now)
            else if (reading.time > node.newest) { node.newest = reading.time; node.heard = now }
            else continue
            moved = true
        }
        if (!moved) return
        val latest = reference(now) ?: return
        // A sample is up to one round old when it arrives, so the largest difference seen lately is the closest one.
        val seen = latest - now
        estimate = if (estimate.isNaN()) seen else maxOf(seen, estimate - 0.5)
        if (kotlin.math.abs(estimate - offset) > CLOCK_SLACK) offset = if (kotlin.math.abs(estimate) > CLOCK_SLACK) estimate else 0.0
    }

    /** Nodes that delivered something lately. One that is switched off must not hold the others back. */
    private fun active(now: Double) = nodes.values.filter { now - it.heard <= NODE_QUIET }

    /** The newest sample of the node whose clock is closest to ours, so one node with a wrong clock does not lead the rest. */
    private fun reference(now: Double): Double? = active(now).minByOrNull { kotlin.math.abs(it.newest - now) }?.newest

    /**
     * Where the next read starts: the newest sample of the node that is furthest behind, so a sample stamped a little
     * earlier but stored later than another node's is still fetched. A node over a minute behind is not waited for. Null
     * when nothing was read yet.
     */
    fun since(now: Double): Double? {
        val lead = reference(now) ?: nodes.values.maxOfOrNull { it.newest } ?: return null
        return (active(now).ifEmpty { nodes.values }).map { it.newest }.filter { it >= lead - NODE_QUIET }.minOrNull() ?: lead
    }

    /** The newest believable sample time. */
    fun newest(now: Double): Double? {
        val lead = reference(now) ?: return null
        return nodes.values.map { it.newest }.filter { it <= lead + NODE_QUIET }.maxOrNull()
    }

    fun forgetNodes() = nodes.clear()
    fun clear() { nodes.clear(); estimate = Double.NaN; offset = 0.0 }

    private companion object {
        const val NODE_QUIET = 60.0
        const val CLOCK_SLACK = 15.0
    }
}
