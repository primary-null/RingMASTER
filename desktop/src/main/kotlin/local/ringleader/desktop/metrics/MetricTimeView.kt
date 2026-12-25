package local.ringleader.desktop.metrics

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** Standard time-range presets offered by [MetricToolbar]. */
enum class MetricTimePreset(val label: String, val seconds: Double) {
    Min15("15 min", 15 * 60.0),
    Min30("30 min", 30 * 60.0),
    Hour1("1 h", 3600.0),
    Hour6("6 h", 6 * 3600.0),
    Day("Day", 86_400.0),
    Week("Week", 7 * 86_400.0),
    Month("Month", 30 * 86_400.0),
    Year("Year", 365 * 86_400.0),
}

/**
 * Shared time window, zoom history, live-follow state and cursor for every chart and heat map on one page.
 *
 * Zooming or panning pauses live following so the window stays put while reading; [resumeLive] returns to now.
 * Reading [cursor] happens only in the crosshair overlay, stats readout and tooltip so pointer motion never
 * invalidates cached plot paths.
 */
@Stable
class MetricTimeView(
    initialPreset: MetricTimePreset = MetricTimePreset.Min30,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    private data class Snapshot(
        val from: Double,
        val to: Double,
        val preset: MetricTimePreset?,
        val live: Boolean,
    )

    private val zoomStack = ArrayDeque<Snapshot>()

    var to: Double by mutableStateOf(clock())
        private set
    var from: Double by mutableStateOf(to - initialPreset.seconds)
        private set
    var preset: MetricTimePreset? by mutableStateOf(initialPreset)
        private set
    var live: Boolean by mutableStateOf(true)
        private set
    var cursor: Double? by mutableStateOf(null)
        private set
    var cursorPinned: Boolean by mutableStateOf(false)
        private set
    var canZoomBack: Boolean by mutableStateOf(false)
        private set

    /** Optional earliest epoch second the user may pan back to (default 0.0 = Unix epoch). */
    var earliestBound: Double = 0.0

    val span: Double get() = (to - from).coerceAtLeast(1.0)
    val zoomDepth: Int get() = zoomStack.size

    /** Switches to a preset window ending at now, clears zoom history and resumes live following. */
    fun selectPreset(target: MetricTimePreset) {
        val now = safeNow()
        zoomStack.clear()
        canZoomBack = false
        preset = target
        live = true
        to = now
        from = maxOf(earliestBound, now - target.seconds)
        trimCursor()
    }

    /** Applies a validated custom range `[fromEpoch, toEpoch]`, pausing live mode. */
    fun setCustomRange(fromEpoch: Double, toEpoch: Double): Boolean {
        if (!fromEpoch.isFinite() || !toEpoch.isFinite()) return false
        if (toEpoch - fromEpoch < MIN_SPAN_SECONDS) return false
        zoomStack.clear()
        canZoomBack = false
        preset = null
        live = false
        from = maxOf(earliestBound, fromEpoch)
        to = maxOf(from + MIN_SPAN_SECONDS, toEpoch)
        trimCursor()
        return true
    }

    /** Advances the live window to [nowEpoch]. Does nothing while paused. */
    fun tick(nowEpoch: Double = clock()) {
        if (!live || !nowEpoch.isFinite()) return
        val duration = preset?.seconds ?: span
        val nextTo = maxOf(nowEpoch, earliestBound + MIN_SPAN_SECONDS)
        val nextFrom = maxOf(earliestBound, nextTo - duration)
        from = nextFrom
        to = nextTo
        trimCursor()
    }

    /** Zooms to `[start, end]`, pushing the current window onto the zoom stack and pausing live mode. */
    fun zoomTo(start: Double, end: Double): Boolean {
        if (!start.isFinite() || !end.isFinite()) return false
        var lo = minOf(start, end)
        var hi = maxOf(start, end)
        if (hi - lo < 1e-3) return false
        if (hi - lo < MIN_SPAN_SECONDS) {
            val mid = (lo + hi) * 0.5
            lo = mid - MIN_SPAN_SECONDS * 0.5
            hi = mid + MIN_SPAN_SECONDS * 0.5
        }
        val maxTime = maxOf(to, safeNow())
        if (hi > maxTime) {
            val shift = hi - maxTime
            hi = maxTime
            lo -= shift
        }
        if (lo < earliestBound) {
            val shift = earliestBound - lo
            lo = earliestBound
            hi = minOf(maxTime, hi + shift)
        }
        if (hi - lo < MIN_SPAN_SECONDS - 1e-6) return false
        if (kotlin.math.abs(lo - from) < 1e-3 && kotlin.math.abs(hi - to) < 1e-3) return false
        pushZoom()
        from = lo
        to = hi
        live = false
        trimCursor()
        return true
    }

    /**
     * Zooms about [anchorTime] by [factor] (< 1 zooms in, > 1 zooms out), pausing live mode.
     * Clamps the window within `[earliestBound, now]` and `[MIN_SPAN_SECONDS, MAX_SPAN_SECONDS]`.
     */
    fun zoomAround(anchorTime: Double, factor: Double): Boolean {
        if (!anchorTime.isFinite() || !factor.isFinite() || factor <= 0.0) return false
        val anchor = anchorTime.coerceIn(from, to)
        val targetSpan = (span * factor).coerceIn(MIN_SPAN_SECONDS, MAX_SPAN_SECONDS)
        if (kotlin.math.abs(targetSpan - span) < 0.5) return false
        val ratio = (anchor - from) / span
        var lo = anchor - targetSpan * ratio
        var hi = lo + targetSpan
        val maxTime = maxOf(to, safeNow())
        if (hi > maxTime) {
            val shift = hi - maxTime
            hi = maxTime
            lo -= shift
        }
        if (lo < earliestBound) {
            lo = earliestBound
            hi = minOf(maxTime, lo + targetSpan)
        }
        if (hi - lo < MIN_SPAN_SECONDS - 1e-6) return false
        pushZoom()
        from = lo
        to = hi
        live = false
        trimCursor()
        return true
    }

    /** Steps back one level in the zoom stack, restoring its window and live state. */
    fun zoomBack(): Boolean {
        val prev = zoomStack.removeLastOrNull() ?: return false
        canZoomBack = zoomStack.isNotEmpty()
        from = prev.from
        to = prev.to
        preset = prev.preset
        live = prev.live
        if (live) tick()
        trimCursor()
        return true
    }

    /**
     * Pans the visible window by [deltaSeconds] (negative = earlier, positive = later) and pauses live mode.
     * Refuses to pan past `now` into the future or before [earliestBound].
     */
    fun panBy(deltaSeconds: Double) {
        if (!deltaSeconds.isFinite() || deltaSeconds == 0.0) return
        val width = span
        val maxTime = maxOf(to, safeNow())
        var nextFrom = from + deltaSeconds
        var nextTo = nextFrom + width
        if (nextTo > maxTime) {
            nextTo = maxTime
            nextFrom = maxOf(earliestBound, nextTo - width)
        }
        if (nextFrom < earliestBound) {
            nextFrom = earliestBound
            nextTo = minOf(maxTime, nextFrom + width)
        }
        from = nextFrom
        to = nextTo
        live = false
        trimCursor()
    }

    /** Pauses live following while keeping the current window. */
    fun pauseLive() {
        live = false
    }

    /** Resumes live following at now, clearing the zoom stack. */
    fun resumeLive() {
        val now = safeNow()
        val duration = preset?.seconds ?: span
        zoomStack.clear()
        canZoomBack = false
        live = true
        to = now
        from = maxOf(earliestBound, now - duration)
        trimCursor()
    }

    /** Moves the shared hover cursor unless the cursor is currently pinned. */
    fun hoverCursor(time: Double?) {
        if (!cursorPinned) cursor = time?.takeIf { it.isFinite() }
    }

    /** Clears an unpinned cursor when the pointer leaves a plot. */
    fun clearHover() {
        if (!cursorPinned) cursor = null
    }

    /** Pins the cursor at [time], or releases it if already pinned. */
    fun togglePin(time: Double?) {
        if (cursorPinned) {
            cursorPinned = false
            cursor = null
        } else if (time != null && time.isFinite()) {
            cursor = time
            cursorPinned = true
        }
    }

    /** Moves the cursor explicitly (keyboard navigation), keeping pin state intact. */
    fun stepCursor(time: Double) {
        if (time.isFinite()) cursor = time
    }

    /** Releases both pin and hover cursor (Escape). */
    fun releaseCursor() {
        cursorPinned = false
        cursor = null
    }

    private fun pushZoom() {
        if (zoomStack.size >= MAX_ZOOM_DEPTH) zoomStack.removeFirst()
        zoomStack.addLast(Snapshot(from, to, preset, live))
        canZoomBack = true
    }

    private fun trimCursor() {
        val c = cursor ?: return
        if (c < from || c > to) {
            cursor = null
            cursorPinned = false
        }
    }

    private fun safeNow(): Double = clock().takeIf { it.isFinite() } ?: (System.currentTimeMillis() / 1000.0)

    companion object {
        const val MIN_SPAN_SECONDS = 10.0
        const val MAX_SPAN_SECONDS = 10.0 * 365 * 86_400.0
        private const val MAX_ZOOM_DEPTH = 64
    }
}

private val customDateTimeFormats = listOf(
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT),
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT),
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT),
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm", Locale.ROOT),
)

private val customDateOnlyFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
private val displayDateTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/** Formats an epoch second for the custom-range text fields (`YYYY-MM-DD HH:MM`). */
fun formatMetricDateTime(epochSeconds: Double, zone: ZoneId = ZoneId.systemDefault()): String {
    if (!epochSeconds.isFinite()) return ""
    return displayDateTimeFormat.withZone(zone).format(Instant.ofEpochSecond(epochSeconds.toLong()))
}

/** Parses a user-entered local date-time string into epoch seconds, or null if invalid. */
fun parseMetricDateTime(text: String, zone: ZoneId = ZoneId.systemDefault()): Double? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    for (fmt in customDateTimeFormats) {
        try {
            return LocalDateTime.parse(trimmed, fmt).atZone(zone).toEpochSecond().toDouble()
        } catch (_: DateTimeParseException) {
            // Try the next accepted pattern.
        }
    }
    return try {
        LocalDate.parse(trimmed, customDateOnlyFormat).atStartOfDay(zone).toEpochSecond().toDouble()
    } catch (_: DateTimeParseException) {
        null
    }
}

/** Result of validating the two custom-range text fields. */
internal data class CustomRangeCheck(
    val from: Double? = null,
    val to: Double? = null,
    val fromError: String? = null,
    val toError: String? = null,
) {
    val valid: Boolean get() = from != null && to != null && fromError == null && toError == null
}

/** Validates custom start/end date-time inputs with plain-English messages. */
internal fun validateCustomRange(
    fromText: String,
    toText: String,
    zone: ZoneId = ZoneId.systemDefault(),
): CustomRangeCheck {
    val start = parseMetricDateTime(fromText, zone)
    val end = parseMetricDateTime(toText, zone)
    val fromErr = if (start == null) "Use YYYY-MM-DD HH:MM" else null
    val toErr = when {
        end == null -> "Use YYYY-MM-DD HH:MM"
        start != null && end <= start -> "End must be after start"
        start != null && end - start < MetricTimeView.MIN_SPAN_SECONDS -> "Range must be at least 10 seconds"
        else -> null
    }
    return CustomRangeCheck(start, end, fromErr, toErr)
}
