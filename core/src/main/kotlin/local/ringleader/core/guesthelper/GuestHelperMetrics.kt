package local.ringleader.core.guesthelper

/*
 * `GET /v1/metrics` as the app reads it (native/ringmaster-engine/src/metrics.rs). The answer is a guest's or node's own
 * claim and may be hostile, so it is read in one pass by a small scanner that stops at the first thing the protocol does not
 * allow. Nothing is built that the text itself does not pay for: a value takes at least two characters and becomes one number.
 */

/** One series of an answer. [counter] values only grow and are made into rates here; the others are as they are. */
class EngineSeries(val metric: String, val instance: String, val counter: Boolean, val limit: Double?)

/** One answer, in the Engine's own clock. A row may have fewer values than there are [series]; a missing one is NaN. */
class EngineMetricsReply(
    /** Changes when the Engine started again or its clock was set back. No rate is made across that. */
    val run: String,
    val now: Long,
    val cores: Int,
    /** The oldest reading the Engine still has, or null when it has none. */
    val oldest: Long?,
    /** The answer was cut: ask again from the last row. */
    val more: Boolean,
    val series: List<EngineSeries>,
    /** Milliseconds, rising. */
    val times: LongArray,
    val rows: List<DoubleArray>,
)

/** What one answer may hold. The Engine keeps 1024 series and 8640 rows, and ends an answer after about 1 MB of rows. */
internal object EngineMetricLimits {
    const val ANSWER = 1536 * 1024
    const val SERIES = 1024
    const val INSTANCE = 80
    const val CORES = 65_536
    val STEP = 10..3600
    /** A row may be this far ahead of the answer's own clock. */
    const val AHEAD_MS = 60_000L
    /** The Engine reads its query as at most 16 digits. */
    const val TIME = 9_999_999_999_999_999L
    /** A day of readings every ten seconds at [step], the live one, and two for slack. */
    fun rows(step: Int) = 86_400 / step + 3
}

private fun malformed(what: String): Nothing =
    throw GuestHelperException(GuestHelperFailure.Malformed, "The $GUEST_HELPER_NAME's answer is not readable ($what).")

private val METRIC_NAME = Regex("[a-z0-9._]{1,32}")
private val RUN = Regex("[0-9a-f]{1,32}")

/** Reads the answer to a request for the rows after [since], at most one every [step] seconds. */
internal fun parseEngineMetrics(text: String, since: Long, step: Int): EngineMetricsReply {
    val scan = MetricScanner(text)
    val seen = HashSet<String>()
    var api = -1L
    var protocol = -1L
    var run = ""
    var now = -1L
    var cores = 0L
    var oldest: Long? = null
    var more = false
    var series = emptyList<EngineSeries>()
    var times = LongArray(0)
    var rows = emptyList<DoubleArray>()
    scan.fields { key ->
        if (!seen.add(key)) malformed("a field twice")
        when (key) {
            "api" -> api = scan.whole()
            "metrics" -> protocol = scan.whole()
            "run" -> run = scan.string(32)
            "now" -> now = scan.whole()
            "cores" -> cores = scan.whole()
            "oldest" -> oldest = if (scan.isNull()) null else scan.whole()
            "more" -> more = scan.bool()
            "series" -> series = scan.series()
            "rows" -> { val read = scan.rows(EngineMetricLimits.rows(step)); times = read.first; rows = read.second }
            else -> scan.skip()
        }
    }
    scan.end()
    if (!seen.containsAll(REQUIRED)) malformed("a field is missing")
    if (api != GUEST_HELPER_API.toLong() || protocol != 1L) {
        throw GuestHelperException(GuestHelperFailure.UnknownApi, "The $GUEST_HELPER_NAME answered in a version this app cannot read.")
    }
    if (!RUN.matches(run)) malformed("run")
    if (cores !in 1..EngineMetricLimits.CORES) malformed("cores")
    var last = since
    for (time in times) {
        if (time <= last || time > now + EngineMetricLimits.AHEAD_MS) malformed("time")
        last = time
    }
    if (rows.any { it.size > series.size }) malformed("a value without a series")
    // Asking again from the same row would never end.
    if (more && rows.isEmpty()) malformed("more")
    return EngineMetricsReply(run, now, cores.toInt(), oldest, more, series, times, rows)
}

private val REQUIRED = setOf("api", "metrics", "run", "now", "cores", "oldest", "more", "series", "rows")

/**
 * A name chosen by a device or a person (a Windows network card). Control characters never come from an Engine and are
 * refused; characters that would hide or reorder text on the screen are shown as the replacement mark.
 */
private fun printable(instance: String): String {
    if (instance.any { it.isISOControl() } || instance.codePointCount(0, instance.length) > EngineMetricLimits.INSTANCE) malformed("instance")
    return shownName(instance)
}

/** Reads JSON left to right. Every loop moves forward in [text] or stops, and nothing nests deeper than [skip] allows. */
private class MetricScanner(private val text: String) {
    private var at = 0

    private fun peek(): Char {
        while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\r' || text[at] == '\t')) at++
        return if (at < text.length) text[at] else END
    }
    private fun next(c: Char): Boolean = (peek() == c).also { if (it) at++ }
    private fun take(c: Char) { if (!next(c)) malformed("not JSON") }
    private fun word(word: String): Boolean { peek(); return text.startsWith(word, at).also { if (it) at += word.length } }

    fun end() { if (peek() != END || at < text.length) malformed("not JSON") }
    fun isNull() = word("null")
    fun bool(): Boolean = if (word("true")) true else if (word("false")) false else malformed("not true or false")

    inline fun fields(field: (String) -> Unit) {
        take('{')
        if (next('}')) return
        do { val key = string(32); take(':'); field(key) } while (next(','))
        take('}')
    }

    private inline fun items(most: Int, item: () -> Unit) {
        take('[')
        if (next(']')) return
        var count = 0
        do { if (++count > most) malformed("too many entries"); item() } while (next(','))
        take(']')
    }

    fun string(most: Int): String {
        take('"')
        val out = StringBuilder()
        while (true) {
            val c = if (at < text.length) text[at++] else malformed("not JSON")
            when {
                c == '"' -> return out.toString()
                c < ' ' -> malformed("not JSON")
                c != '\\' -> out.append(c)
                else -> out.append(escaped())
            }
            if (out.length > most) malformed("a text is too long")
        }
    }

    private fun escaped(): Char = when (val c = if (at < text.length) text[at++] else END) {
        '"', '\\', '/' -> c
        'b' -> '\b'
        'f' -> '\u000c'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            var code = 0
            repeat(4) {
                val digit = if (at < text.length) HEX.indexOf(text[at++].lowercaseChar()) else -1
                if (digit < 0) malformed("not JSON")
                code = code * 16 + digit
            }
            code.toChar()
        }
        else -> malformed("not JSON")
    }

    fun number(): Double {
        val first = peek()
        val start = at
        while (at < text.length && (text[at] in '0'..'9' || text[at] in "+-.eE")) at++
        if ((first != '-' && first !in '0'..'9') || at - start > 40) malformed("not a number")
        return text.substring(start, at).toDoubleOrNull()?.takeIf { it.isFinite() } ?: malformed("not a number")
    }

    fun whole(): Long {
        peek()
        val start = at
        while (at < text.length && text[at] in '0'..'9') at++
        if (at - start !in 1..16 || (at < text.length && text[at] in "+-.eE")) malformed("not a whole number")
        return text.substring(start, at).toLong()
    }

    /** Passes over a value this app does not know. */
    fun skip(depth: Int = 0) {
        if (depth > 8) malformed("nested too deeply")
        when (peek()) {
            '{' -> fields { skip(depth + 1) }
            '[' -> items(Int.MAX_VALUE) { skip(depth + 1) }
            '"' -> string(Int.MAX_VALUE)
            't', 'f' -> bool()
            'n' -> if (!isNull()) malformed("not JSON")
            else -> number()
        }
    }

    fun series(): List<EngineSeries> {
        val out = ArrayList<EngineSeries>()
        val names = HashSet<Pair<String, String>>()
        items(EngineMetricLimits.SERIES) {
            var metric: String? = null
            var instance: String? = null
            var counter: Boolean? = null
            var limit: Double? = null
            fields { key ->
                when (key) {
                    "m" -> metric = string(32)
                    "i" -> instance = string(2 * EngineMetricLimits.INSTANCE)
                    "c" -> counter = bool()
                    "limit" -> limit = number()
                    else -> skip()
                }
            }
            val name = metric?.takeIf(METRIC_NAME::matches) ?: malformed("series")
            val of = instance ?: malformed("series")
            if (!names.add(name to of)) malformed("a series twice")
            out += EngineSeries(name, printable(of), counter ?: malformed("series"), limit)
        }
        return out
    }

    fun rows(most: Int): Pair<LongArray, List<DoubleArray>> {
        val rows = ArrayList<DoubleArray>()
        val times = ArrayList<Long>()
        val row = DoubleArray(EngineMetricLimits.SERIES)
        items(most) {
            take('[')
            times += whole()
            var n = 0
            while (next(',')) {
                if (n == row.size) malformed("too many values")
                row[n++] = if (isNull()) Double.NaN else number()
            }
            take(']')
            rows += row.copyOf(n)
        }
        return times.toLongArray() to rows
    }

    private companion object {
        const val END = '\u0000'
        const val HEX = "0123456789abcdef"
    }
}
