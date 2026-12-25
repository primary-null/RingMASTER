package local.ringleader.core.metrics

/** Two samples further apart than this many usual steps have a gap between them. */
internal const val METRIC_GAP_STEPS = 2.5
/** How many intervals on each side tell the usual step. */
private const val STEP_NEIGHBOURS = 4
/** Two steps closer than this are one resolution: a sample a second early or late does not start a new stretch. */
private const val STEP_SAME = 1.8

/** The step a source is read at, for the first two samples, which have no neighbours to compare with. */
internal fun nominalStep(source: MetricSource): Double = when (source) {
    MetricSource.Live -> 5.0
    MetricSource.Inventory -> 120.0
    MetricSource.ServerHistory -> 60.0
    MetricSource.Export, MetricSource.Archive, MetricSource.Engine -> 10.0
}

/**
 * The usual step around each interval of [times]: entry i is for the interval between sample i and i + 1, which is left out
 * of its own measure. The median of the intervals before it and the median of those after it are taken, and the larger one
 * counts, so a change of step is not mistaken for a gap at either end.
 *
 * Only intervals of the same [source] are compared: a line that has just gone from 2 s readings back to 10 s ones is not
 * full of gaps. Between two sources the slower one counts. The user can change the pace of the inventory, so there an
 * interval as long as its neighbour is the new pace, not a gap.
 */
internal fun usualSteps(times: DoubleArray, count: Int, source: (Int) -> MetricSource): DoubleArray {
    if (count < 2) return DoubleArray(0)
    val near = DoubleArray(STEP_NEIGHBOURS)
    /** The median of up to [most] intervals that end at sample [i]. NaN when there is none. */
    fun before(i: Int, most: Int = STEP_NEIGHBOURS): Double {
        var n = 0
        while (n < most && i - n > 0 && source(i - n - 1) == source(i)) { near[n] = times[i - n] - times[i - n - 1]; n++ }
        return median(near, n)
    }
    /** The same for the intervals that start at sample [i]. */
    fun after(i: Int, most: Int = STEP_NEIGHBOURS): Double {
        var n = 0
        while (n < most && i + n < count - 1 && source(i + n + 1) == source(i)) { near[n] = times[i + n + 1] - times[i + n]; n++ }
        return median(near, n)
    }
    return DoubleArray(count - 1) { i ->
        val left = before(i)
        val right = after(i + 1)
        val from = source(i)
        val to = source(i + 1)
        when {
            from != to -> maxOf(left.or(nominalStep(from)), right.or(nominalStep(to)))
            left.isNaN() && right.isNaN() -> nominalStep(to)
            to == MetricSource.Inventory -> maxOf(maxOf(left.or(0.0), right.or(0.0)), maxOf(before(i, 1).or(0.0), after(i + 1, 1).or(0.0)))
            else -> maxOf(left.or(0.0), right.or(0.0))
        }
    }
}

private fun Double.or(other: Double) = if (isNaN()) other else this

/** The middle of the first [n] values, the lower one of two. It reorders them. NaN when there are none. */
private fun median(values: DoubleArray, n: Int): Double {
    if (n == 0) return Double.NaN
    values.sort(0, n)
    return values[(n - 1) / 2]
}

/** Collects the resolution of a line while its points are added in time order. */
internal class StretchBuilder {
    private val done = mutableListOf<MetricStretch>()
    private var from = 0.0
    private var to = 0.0
    private var first = 0.0
    private var sum = 0.0
    private var count = 0
    private var source: MetricSource? = null

    fun add(time: Double, step: Double, of: MetricSource) {
        if (source != of || step > first * STEP_SAME || first > step * STEP_SAME) {
            close()
            source = of; from = time; first = step
        }
        to = time; sum += step; count++
    }

    private fun close() {
        source?.let { done += MetricStretch(from, to, sum / count, it) }
        source = null; sum = 0.0; count = 0
    }

    fun build(): List<MetricStretch> { close(); return done.toList() }
}

/**
 * The step to report for sample [i]: the median interval near it among samples of the same source, gaps left out. Unlike
 * [usualSteps] it never mixes two sources, so each stretch names its own resolution.
 */
internal fun paceAt(i: Int, times: DoubleArray, count: Int, gap: BooleanArray, source: (Int) -> MetricSource): Double {
    val near = DoubleArray(2 * STEP_NEIGHBOURS)
    val own = source(i)
    var n = 0
    var k = i
    while (k > 0 && k > i - STEP_NEIGHBOURS && source(k - 1) == own) { k--; if (!gap[k]) near[n++] = times[k + 1] - times[k] }
    k = i
    while (k < count - 1 && k < i + STEP_NEIGHBOURS && source(k + 1) == own) { if (!gap[k]) near[n++] = times[k + 1] - times[k]; k++ }
    return median(near, n).or(nominalStep(own))
}
