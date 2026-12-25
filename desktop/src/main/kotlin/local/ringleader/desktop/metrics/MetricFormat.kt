package local.ringleader.desktop.metrics

import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.AxisKind
import local.ringleader.desktop.AxisScale
import local.ringleader.desktop.axisScale
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Summary values of one series across the visible window. */
data class BandStats(
    val latest: Double?,
    val min: Double?,
    val avg: Double?,
    val max: Double?,
)

/**
 * Formats one metric value for readouts, tooltips and stats tables.
 *
 * Mirrored series values are always written as positive. Non-finite or null values format as an em dash.
 */
fun formatMetric(value: Double?, unit: MetricUnit): String {
    if (value == null || !value.isFinite()) return "—"
    val v = abs(value)
    return when (unit) {
        MetricUnit.Fraction -> formatPercent(v * 100.0)
        MetricUnit.Percent -> formatPercent(v)
        MetricUnit.Bytes -> formatIec(v, rate = false)
        MetricUnit.BytesPerSecond -> formatIec(v, rate = true)
        MetricUnit.OpsPerSecond -> formatOps(v)
        MetricUnit.Milliseconds -> formatMillis(v)
        MetricUnit.Load -> formatLoad(v)
        MetricUnit.Cores -> formatCores(v)
        MetricUnit.Celsius -> String.format(Locale.ROOT, if (v < 9.95) "%.1f °C" else "%.0f °C", value)
        MetricUnit.Megahertz -> String.format(Locale.ROOT, "%.2f GHz", v / 1000.0)
        MetricUnit.TurnsPerMinute -> String.format(Locale.ROOT, "%.0f rpm", v)
        MetricUnit.MegabitsPerSecond -> formatLink(v)
    }
}

/** Link speeds as they are sold: 100 Mbit/s, 2.5 Gbit/s. */
private fun formatLink(megabits: Double): String =
    if (megabits < 1000.0) String.format(Locale.ROOT, "%.0f Mbit/s", megabits)
    else String.format(Locale.ROOT, "%.1f Gbit/s", megabits / 1000.0).replace(".0 ", " ")

private fun formatPercent(percent: Double): String = when {
    percent == 0.0 -> "0%"
    percent < 9.95 -> String.format(Locale.ROOT, "%.1f%%", percent)
    else -> String.format(Locale.ROOT, "%.0f%%", percent)
}

private val iecSuffixes = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")

private fun formatIec(value: Double, rate: Boolean): String {
    var n = value
    var idx = 0
    while (n >= 1024.0 && idx < iecSuffixes.lastIndex) {
        n /= 1024.0
        idx++
    }
    val num = when {
        idx == 0 -> String.format(Locale.ROOT, "%.0f", n)
        !rate && n < 99.95 -> String.format(Locale.ROOT, "%.1f", n)
        n < 9.95 -> String.format(Locale.ROOT, "%.1f", n)
        else -> String.format(Locale.ROOT, "%.0f", n)
    }
    return if (rate) "$num ${iecSuffixes[idx]}/s" else "$num ${iecSuffixes[idx]}"
}

private fun formatOps(ops: Double): String = when {
    ops == 0.0 -> "0/s"
    ops < 9.95 -> String.format(Locale.ROOT, "%.1f/s", ops)
    ops < 1000.0 -> String.format(Locale.ROOT, "%.0f/s", ops)
    ops < 99_950.0 -> String.format(Locale.ROOT, "%.1fk/s", ops / 1000.0)
    ops < 1_000_000.0 -> String.format(Locale.ROOT, "%.0fk/s", ops / 1000.0)
    else -> String.format(Locale.ROOT, "%.1fM/s", ops / 1_000_000.0)
}

private fun formatMillis(ms: Double): String = when {
    ms < 9.95 -> String.format(Locale.ROOT, "%.1f ms", ms)
    else -> String.format(Locale.ROOT, "%.0f ms", ms)
}

private fun formatLoad(load: Double): String = when {
    load < 9.995 -> String.format(Locale.ROOT, "%.2f", load)
    load < 99.95 -> String.format(Locale.ROOT, "%.1f", load)
    else -> String.format(Locale.ROOT, "%.0f", load)
}

private fun formatCores(cores: Double): String = when {
    cores == 0.0 -> "0"
    cores < 99.95 -> String.format(Locale.ROOT, "%.1f", cores)
    else -> String.format(Locale.ROOT, "%.0f", cores)
}

/** Resolved Y axis for a [MetricUnit], guaranteed to use one unit across every tick. */
internal data class MetricAxis(
    val unit: MetricUnit,
    val base: AxisScale,
    val mirrored: Boolean,
    val ticks: List<Double>,
    val suffix: String,
    val divisor: Double,
    val decimals: Int,
) {
    val top: Double get() = base.top
    val bottom: Double get() = if (mirrored) -base.top else 0.0

    /** Formats a tick on this axis; mirrored negative ticks are always shown as positive. */
    fun label(value: Double): String {
        val mag = abs(value)
        if (unit == MetricUnit.Fraction || unit == MetricUnit.Percent ||
            unit == MetricUnit.Bytes || unit == MetricUnit.BytesPerSecond
        ) {
            return base.label(mag)
        }
        // "0/s", not "0.0k/s".
        if (mag == 0.0 && unit == MetricUnit.OpsPerSecond) return "0/s"
        val scaled = mag / divisor
        val number = if (decimals == 0) {
            scaled.roundToInt().toString()
        } else {
            String.format(Locale.ROOT, "%.${decimals}f", scaled)
        }
        return if (suffix.isEmpty()) number else "$number$suffix"
    }
}

/** Builds a round single-unit Y axis for [unit] covering [peak] (and optional [ceiling]). */
internal fun metricAxis(
    unit: MetricUnit,
    peak: Double,
    ceiling: Double? = null,
    mirrored: Boolean = false,
    maxTicks: Int = 4,
): MetricAxis {
    val safePeak = if (peak.isFinite() && peak > 0.0) peak else 0.0
    val safeCeiling = ceiling?.takeIf { it.isFinite() && it > 0.0 }
    val target = if (safeCeiling != null) maxOf(safePeak, safeCeiling) else safePeak
    val headroom = if (safeCeiling != null && safePeak <= safeCeiling) 1.0 else 1.04
    val halfTicks = if (mirrored) maxOf(2, maxTicks / 2) else maxTicks

    val kind = when (unit) {
        MetricUnit.Fraction -> AxisKind.Fraction
        MetricUnit.Percent -> AxisKind.Percent
        MetricUnit.Bytes -> AxisKind.Bytes
        MetricUnit.BytesPerSecond -> AxisKind.Rate
        MetricUnit.OpsPerSecond, MetricUnit.Milliseconds, MetricUnit.Load, MetricUnit.Cores,
        MetricUnit.Celsius, MetricUnit.Megahertz, MetricUnit.TurnsPerMinute, MetricUnit.MegabitsPerSecond -> AxisKind.Count
    }
    val raw = axisScale(kind, target, maxTicks = halfTicks, headroom = headroom)
    val base = if (safeCeiling != null && raw.top < safeCeiling) {
        axisScale(kind, safeCeiling, maxTicks = halfTicks, headroom = 1.0)
    } else {
        raw
    }

    val (divisor, suffix, decimals) = when (unit) {
        MetricUnit.OpsPerSecond -> if (base.top >= 2000.0) {
            val d = if (base.top / 1000.0 < 4.0) 1 else 0
            Triple(1000.0, "k/s", d)
        } else {
            Triple(1.0, "/s", 0)
        }
        MetricUnit.Milliseconds -> Triple(1.0, " ms", if (base.top < 10.0) maxOf(1, base.decimals) else base.decimals)
        MetricUnit.Load, MetricUnit.Cores -> Triple(1.0, "", base.decimals)
        MetricUnit.Celsius -> Triple(1.0, " °C", base.decimals)
        MetricUnit.Megahertz -> Triple(1000.0, " GHz", 1)
        MetricUnit.TurnsPerMinute -> Triple(1.0, " rpm", base.decimals)
        MetricUnit.MegabitsPerSecond -> Triple(1.0, " Mbit/s", base.decimals)
        else -> Triple(base.divisor, base.unit, base.decimals)
    }

    val ticks = if (mirrored) {
        val top = base.top
        listOf(-top, -top / 2.0, 0.0, top / 2.0, top)
    } else {
        base.ticks
    }
    return MetricAxis(unit, base, mirrored, ticks, suffix, divisor, decimals)
}

/** Formats a cursor timestamp for table headers and tooltips, matching the visible span. */
fun formatCursorTime(epochSeconds: Double, spanSeconds: Double, zone: ZoneId = ZoneId.systemDefault()): String {
    if (!epochSeconds.isFinite()) return "—"
    val pattern = when {
        spanSeconds < 3600.0 -> "HH:mm:ss"
        spanSeconds < 24 * 3600.0 -> "HH:mm:ss"
        spanSeconds < 30 * 86400.0 -> "dd MMM HH:mm"
        else -> "dd MMM yy"
    }
    return DateTimeFormatter.ofPattern(pattern, Locale.ROOT)
        .withZone(zone)
        .format(Instant.ofEpochSecond(epochSeconds.toLong()))
}

/**
 * Computes latest, min, time-weighted average and max for [band] inside [from]..[to].
 *
 * Min and max use `band.min` and `band.max` when present. Average weights by time (using stretch steps when
 * provided, and trapezoidal integration over contiguous finite runs otherwise) so mixed resolutions never bias it.
 */
fun computeBandStats(band: MetricBand, from: Double, to: Double): BandStats {
    if (band.size == 0 || !from.isFinite() || !to.isFinite() || to < from) {
        return BandStats(null, null, null, null)
    }
    val start = lowerBound(band.times, from)
    val end = upperBound(band.times, to)
    if (start >= end) return BandStats(null, null, null, null)

    var latest: Double? = null
    var minVal = Double.POSITIVE_INFINITY
    var maxVal = Double.NEGATIVE_INFINITY
    var validCount = 0
    var plainSum = 0.0

    val useStretches = band.stretches.isNotEmpty()
    var stretchWeightedSum = 0.0
    var stretchWeight = 0.0

    var trapSum = 0.0
    var trapWeight = 0.0
    var prevTime = Double.NaN
    var prevVal = Double.NaN

    for (i in start until end) {
        val t = band.times[i]
        val v = band.avg[i]
        if (!t.isFinite() || !v.isFinite()) {
            prevTime = Double.NaN
            prevVal = Double.NaN
            continue
        }
        latest = v
        validCount++
        plainSum += v

        val lo = band.min?.get(i)?.takeIf { it.isFinite() } ?: v
        val hi = band.max?.get(i)?.takeIf { it.isFinite() } ?: v
        if (lo < minVal) minVal = lo
        if (hi > maxVal) maxVal = hi

        if (useStretches) {
            val step = stretchStepAt(band.stretches, t)
            if (step > 0.0) {
                stretchWeightedSum += v * step
                stretchWeight += step
            }
        }
        if (prevTime.isFinite() && prevVal.isFinite()) {
            val dt = t - prevTime
            if (dt > 0.0) {
                trapSum += 0.5 * (prevVal + v) * dt
                trapWeight += dt
            }
        }
        prevTime = t
        prevVal = v
    }

    if (validCount == 0) return BandStats(null, null, null, null)
    val avg = when {
        useStretches && stretchWeight > 0.0 -> stretchWeightedSum / stretchWeight
        trapWeight > 0.0 -> trapSum / trapWeight
        else -> plainSum / validCount
    }
    return BandStats(latest = latest, min = minVal, avg = avg, max = maxVal)
}

private fun stretchStepAt(stretches: List<MetricStretch>, time: Double): Double {
    for (s in stretches) {
        if (time >= s.from && time <= s.to && s.step.isFinite() && s.step > 0.0) return s.step
    }
    return 0.0
}
