package local.ringleader.core.metrics

/** About how many points one line gets. More than a chart has pixels for. */
internal const val METRIC_BAND_POINTS = 1500

/** Points of one line in time order, each with its own step and source. A NaN in [avg] is a known gap. */
internal class MetricRows(room: Int = 64) {
    var size = 0
        private set
    private var times = DoubleArray(room)
    private var avgs = DoubleArray(room)
    private var mins = DoubleArray(room)
    private var maxs = DoubleArray(room)
    private var steps = DoubleArray(room)
    private var sources = ByteArray(room)

    fun time(i: Int) = times[i]
    fun avg(i: Int) = avgs[i]
    fun min(i: Int) = mins[i]
    fun max(i: Int) = maxs[i]
    fun step(i: Int) = steps[i]
    fun source(i: Int): MetricSource = MetricSource.entries[sources[i].toInt()]
    fun hasValue(i: Int) = !avgs[i].isNaN()
    fun hasValues() = (0 until size).any(::hasValue)

    fun add(time: Double, avg: Double, step: Double, source: MetricSource, min: Double = Double.NaN, max: Double = Double.NaN) {
        if (size == times.size) {
            val room = size * 2 + 16
            times = times.copyOf(room); avgs = avgs.copyOf(room); mins = mins.copyOf(room); maxs = maxs.copyOf(room)
            steps = steps.copyOf(room); sources = sources.copyOf(room)
        }
        times[size] = time; avgs[size] = avg; mins[size] = min; maxs[size] = max; steps[size] = step
        sources[size++] = source.ordinal.toByte()
    }

    fun gap(time: Double, step: Double, source: MetricSource) = add(time, Double.NaN, step, source)
    fun copy(from: MetricRows, i: Int) = add(from.time(i), from.avg(i), from.step(i), from.source(i), from.min(i), from.max(i))
    fun cutTo(length: Int) { size = length }

    /** The longest time between [from] and [to] without a value. */
    fun longestHole(from: Double, to: Double): Double {
        var longest = 0.0
        var last = from
        var broken = true
        for (i in 0 until size) {
            if (!hasValue(i)) { broken = true; continue }
            if (broken) longest = maxOf(longest, times[i] - last)
            last = times[i]; broken = false
        }
        return maxOf(longest, to - last)
    }
}

internal fun MetricBand.toRows(source: MetricSource): MetricRows {
    val rows = MetricRows(size)
    var s = 0
    for (i in 0 until size) {
        while (s < stretches.size - 1 && times[i] > stretches[s].to) s++
        val stretch = stretches.getOrNull(s)
        rows.add(times[i], avg[i], stretch?.step ?: nominalStep(source), stretch?.source ?: source, min?.get(i) ?: Double.NaN, max?.get(i) ?: Double.NaN)
    }
    return rows
}

/**
 * [base] with its holes filled from [extra]: the time before its first value, after its last one, and where it has a gap.
 * A row of [extra] is used only when the whole time it stands for ([span]) lies inside the hole, so where both know something
 * [base] wins. Where [extra] has nothing either, the gap stays. Two rows from different sides get a gap between them when
 * they are too far apart for either's step.
 */
internal fun layer(base: MetricRows, extra: MetricRows, span: (MetricRows, Int) -> ClosedFloatingPointRange<Double>): MetricRows {
    if (extra.size == 0) return base
    if (!base.hasValues()) return extra
    val out = MetricRows(base.size + extra.size)
    var next = 0
    var last = -1
    fun joined(i: Int, rows: MetricRows) {
        val before = out.size - 1
        if (before >= 0 && out.hasValue(before) && rows.hasValue(i)) {
            val apart = rows.time(i) - out.time(before)
            val step = maxOf(rows.step(i), out.step(before))
            if (apart > METRIC_GAP_STEPS * step) out.gap(out.time(before) + apart / 2, step, rows.source(i))
        }
        out.copy(rows, i)
    }
    /** Adds what [extra] knows between two times, and says whether any of it was a value. */
    fun fill(from: Double, to: Double): Boolean {
        val start = out.size
        var found = false
        while (next < extra.size && extra.time(next) < to) {
            val covers = span(extra, next)
            if (extra.time(next) > from && covers.start >= from && covers.endInclusive <= to) { joined(next, extra); found = found || extra.hasValue(next) }
            next++
        }
        if (!found) out.cutTo(start)
        return found
    }
    for (i in 0 until base.size) {
        if (!base.hasValue(i)) continue
        val broken = last < 0 || last != i - 1
        if (broken) {
            val filled = fill(if (last < 0) Double.NEGATIVE_INFINITY else base.time(last), base.time(i))
            if (filled) joined(i, base) else { if (last >= 0) out.copy(base, last + 1); out.copy(base, i) }
        } else out.copy(base, i)
        last = i
    }
    fill(base.time(last), Double.POSITIVE_INFINITY)
    return out
}

/**
 * The line to draw, with at most about [limit] points. Longer lines are cut into equal lengths of time; each gets the mean of
 * its values, weighted by the time each stands for, and the lowest and highest of them. A gap shorter than one such length
 * cannot be drawn and is left out; every longer one stays. Null when there is no value.
 */
internal fun MetricRows.toBand(limit: Int = METRIC_BAND_POINTS): MetricBand? {
    val start = (0 until size).firstOrNull(::hasValue) ?: return null
    val end = (size - 1 downTo start).first(::hasValue)
    val width = if (end - start + 1 > limit) (time(end) - time(start)) / limit else 0.0
    val out = MetricRows(minOf(end - start + 1, 2 * limit + 1))
    val stretches = StretchBuilder()
    var i = start
    var lastValue = Double.NaN
    while (i <= end) {
        if (!hasValue(i)) {
            var after = i
            while (!hasValue(after)) after++
            if (time(after) - lastValue > width) out.gap(time(i), step(i), source(i))
            i = after
            continue
        }
        val bucket = if (width > 0) ((time(i) - time(start)) / width).toLong() else 0L
        val of = source(i)
        val pace = maxOf(step(i), width)
        var weight = 0.0
        var sum = 0.0
        var moment = 0.0
        var low = Double.NaN
        var high = Double.NaN
        var count = 0
        var only = i
        while (i <= end && (count == 0 || (width > 0 && ((time(i) - time(start)) / width).toLong() == bucket))) {
            if (!hasValue(i)) {
                var after = i
                while (!hasValue(after)) after++
                if (time(after) - lastValue > width) break
                i = after
                continue
            }
            val w = step(i)
            sum += avg(i) * w; weight += w; moment += time(i)
            low = lower(low, if (min(i).isNaN()) avg(i) else min(i)); high = higher(high, if (max(i).isNaN()) avg(i) else max(i))
            lastValue = time(i); only = i; count++; i++
        }
        if (count == 1) { low = min(only); high = max(only) }
        val at = if (count == 1) lastValue else moment / count
        out.add(at, if (count == 1) avg(only) else sum / weight, pace, of, low, high)
        stretches.add(at, pace, of)
    }
    return MetricBand(
        DoubleArray(out.size, out::time), DoubleArray(out.size, out::avg), out.column(out::min), out.column(out::max), stretches.build(),
    )
}

/** Null when no point has a value in this column. */
private fun MetricRows.column(of: (Int) -> Double): DoubleArray? = DoubleArray(size, of).takeIf { all -> all.any { !it.isNaN() } }
private fun lower(a: Double, b: Double) = if (a.isNaN()) b else minOf(a, b)
private fun higher(a: Double, b: Double) = if (a.isNaN()) b else maxOf(a, b)
