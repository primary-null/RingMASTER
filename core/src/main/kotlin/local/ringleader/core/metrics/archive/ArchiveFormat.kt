package local.ringleader.core.metrics.archive

import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.zip.CRC32C
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget

/** Of the dictionary and the 10 s files. */
internal const val ARCHIVE_FORMAT_VERSION: Int = 1
/** Of the 1 min and 15 min files: since 2 every row says which of its 10 s slots it counted. */
internal const val ROLLUP_FORMAT_VERSION: Int = 2
internal const val HEADER_BYTES: Int = 8
internal const val BLOCK_HEADER_BYTES: Int = 8
internal const val MAX_BLOCK_BYTES: Int = 65_536
internal const val MAX_SAMPLES_PER_BLOCK: Int = 4_096
internal const val MAX_DICT_FILE_BYTES: Long = 16L * 1024L * 1024L
internal const val MAX_DICT_ENTRIES: Int = 200_000
internal const val MAX_KEY_TEXT_BYTES: Int = 4_096
internal const val MAX_FUTURE_SECONDS: Double = 600.0
internal const val ARCHIVE_GAP_STEPS: Double = 2.5
internal const val MAX_READ_POINTS: Int = 6_000
internal const val DOWNSAMPLE_BUCKETS: Int = 2_900

const val ARCHIVE_MB: Long = 1024L * 1024L
const val DEFAULT_ARCHIVE_LIMIT_BYTES: Long = 250L * ARCHIVE_MB

internal val SEGMENT_MAGIC = byteArrayOf('R'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte(), 'S'.code.toByte())
internal val DICT_MAGIC = byteArrayOf('R'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte(), 'K'.code.toByte())

internal const val DICT_FILE_NAME = "keys.rmk"
internal const val LOCK_FILE_NAME = "lock"

private val SERVER_DIR_PATTERN = Regex("^[0-9a-f]{32}$")
private val DAILY_SEG_PATTERN = Regex("^(10s|1m)-(\\d{4})-(\\d{2})-(\\d{2})\\.rma$")
private val MONTHLY_SEG_PATTERN = Regex("^15m-(\\d{4})-(\\d{2})\\.rma$")

/**
 * Resolutions stored on disk, ordered finest to coarsest.
 * Each has its own retention window and file cadence (UTC day for 10 s and 1 min, UTC month for 15 min).
 */
enum class ArchiveResolution(
    val code: Byte,
    val filePrefix: String,
    val stepSeconds: Int,
    val retentionSeconds: Long,
    val monthly: Boolean,
    val hasMinMax: Boolean,
) {
    Fine10s(1, "10s", 10, 48L * 3600L, monthly = false, hasMinMax = false),
    Medium1m(2, "1m", 60, 14L * 86_400L, monthly = false, hasMinMax = true),
    Coarse15m(3, "15m", 900, 90L * 86_400L, monthly = true, hasMinMax = true);

    val stepMs: Long get() = stepSeconds * 1000L
    internal val formatVersion: Int get() = if (hasMinMax) ROLLUP_FORMAT_VERSION else ARCHIVE_FORMAT_VERSION

    /** Segment file name for an epoch millisecond timestamp in UTC. */
    fun segmentFileName(timeMs: Long): String {
        val date = Instant.ofEpochMilli(timeMs).atZone(ZoneOffset.UTC).toLocalDate()
        return if (monthly) {
            "%s-%04d-%02d.rma".format(filePrefix, date.year, date.monthValue)
        } else {
            "%s-%04d-%02d-%02d.rma".format(filePrefix, date.year, date.monthValue, date.dayOfMonth)
        }
    }

    /** Segment key (UTC day number for daily, year*12 + month-1 for monthly). */
    fun segmentKey(timeMs: Long): Long {
        val date = Instant.ofEpochMilli(timeMs).atZone(ZoneOffset.UTC).toLocalDate()
        return if (monthly) date.year.toLong() * 12L + (date.monthValue - 1) else date.toEpochDay()
    }

    /** Segment file name from a [segmentKey]. */
    fun segmentFileNameForKey(segKey: Long): String = if (monthly) {
        val year = Math.floorDiv(segKey, 12L).toInt()
        val month = Math.floorMod(segKey, 12L).toInt() + 1
        "%s-%04d-%02d.rma".format(filePrefix, year, month)
    } else {
        val date = LocalDate.ofEpochDay(segKey)
        "%s-%04d-%02d-%02d.rma".format(filePrefix, date.year, date.monthValue, date.dayOfMonth)
    }

    companion object {
        fun fromCode(code: Byte): ArchiveResolution? = entries.firstOrNull { it.code == code }
    }
}

/** Parsed metadata of one segment file on disk. */
internal data class SegmentFileInfo(
    val path: Path,
    val resolution: ArchiveResolution,
    val startSec: Long,
    val endSec: Long,
)

/** First 32 lowercase hex characters of SHA-256 of [server] UTF-8 bytes. */
internal fun serverFolderName(server: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(server.toByteArray(Charsets.UTF_8))
    val out = StringBuilder(32)
    for (i in 0 until 16) {
        val b = digest[i].toInt() and 0xFF
        out.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
    }
    return out.toString()
}

private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

internal fun isServerFolderName(name: String): Boolean = SERVER_DIR_PATTERN.matches(name)

internal fun isOwnedFileName(name: String): Boolean =
    name == DICT_FILE_NAME || name == LOCK_FILE_NAME || parseSegmentFileName(name) != null

internal fun parseSegmentFile(path: Path): SegmentFileInfo? {
    val parsed = parseSegmentFileName(path.fileName?.toString() ?: return null) ?: return null
    return SegmentFileInfo(path, parsed.first, parsed.second, parsed.third)
}

/** Returns `(resolution, startEpochSec, endEpochSec)` or null if [name] is not a valid segment name. */
internal fun parseSegmentFileName(name: String): Triple<ArchiveResolution, Long, Long>? {
    DAILY_SEG_PATTERN.matchEntire(name)?.let { m ->
        val res = if (m.groupValues[1] == "10s") ArchiveResolution.Fine10s else ArchiveResolution.Medium1m
        val date = try {
            LocalDate.of(m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt())
        } catch (_: DateTimeException) {
            return null
        } catch (_: NumberFormatException) {
            return null
        }
        val start = date.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val end = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        return Triple(res, start, end)
    }
    MONTHLY_SEG_PATTERN.matchEntire(name)?.let { m ->
        val ym = try {
            YearMonth.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
        } catch (_: DateTimeException) {
            return null
        } catch (_: NumberFormatException) {
            return null
        }
        val start = ym.atDay(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val end = ym.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        return Triple(ArchiveResolution.Coarse15m, start, end)
    }
    return null
}

/** Computes CRC32C over the 4-byte big-endian [length] followed by [payload]. */
internal fun blockCrc32c(length: Int, payload: ByteArray, offset: Int = 0): Int {
    val crc = CRC32C()
    crc.update((length ushr 24) and 0xFF)
    crc.update((length ushr 16) and 0xFF)
    crc.update((length ushr 8) and 0xFF)
    crc.update(length and 0xFF)
    crc.update(payload, offset, length)
    return crc.value.toInt()
}

/** Builds a framed `[length:4][crc32c:4][payload]` buffer ready to write. */
internal fun frameBlock(payload: ByteArray, length: Int = payload.size): ByteArray {
    require(length in 1..MAX_BLOCK_BYTES) { "Block length out of bounds: $length" }
    val out = ByteArray(BLOCK_HEADER_BYTES + length)
    val crc = blockCrc32c(length, payload, 0)
    putIntBe(out, 0, length)
    putIntBe(out, 4, crc)
    System.arraycopy(payload, 0, out, BLOCK_HEADER_BYTES, length)
    return out
}

internal fun putIntBe(buf: ByteArray, at: Int, value: Int) {
    buf[at] = (value ushr 24).toByte()
    buf[at + 1] = (value ushr 16).toByte()
    buf[at + 2] = (value ushr 8).toByte()
    buf[at + 3] = value.toByte()
}

internal fun getIntBe(buf: ByteArray, at: Int): Int =
    ((buf[at].toInt() and 0xFF) shl 24) or
        ((buf[at + 1].toInt() and 0xFF) shl 16) or
        ((buf[at + 2].toInt() and 0xFF) shl 8) or
        (buf[at + 3].toInt() and 0xFF)

internal fun putLongBe(buf: ByteArray, at: Int, value: Long) {
    buf[at] = (value ushr 56).toByte()
    buf[at + 1] = (value ushr 48).toByte()
    buf[at + 2] = (value ushr 40).toByte()
    buf[at + 3] = (value ushr 32).toByte()
    buf[at + 4] = (value ushr 24).toByte()
    buf[at + 5] = (value ushr 16).toByte()
    buf[at + 6] = (value ushr 8).toByte()
    buf[at + 7] = value.toByte()
}

internal fun getLongBe(buf: ByteArray, at: Int): Long =
    ((buf[at].toLong() and 0xFF) shl 56) or
        ((buf[at + 1].toLong() and 0xFF) shl 48) or
        ((buf[at + 2].toLong() and 0xFF) shl 40) or
        ((buf[at + 3].toLong() and 0xFF) shl 32) or
        ((buf[at + 4].toLong() and 0xFF) shl 24) or
        ((buf[at + 5].toLong() and 0xFF) shl 16) or
        ((buf[at + 6].toLong() and 0xFF) shl 8) or
        (buf[at + 7].toLong() and 0xFF)

/** Minimal growable byte writer for block payloads. */
internal class ByteWriter(initialCapacity: Int = 256) {
    private var data = ByteArray(initialCapacity)
    var size: Int = 0
        private set

    fun reset() { size = 0 }

    fun writeByte(b: Int) {
        ensure(1)
        data[size++] = b.toByte()
    }

    fun writeBytes(src: ByteArray, offset: Int = 0, len: Int = src.size) {
        ensure(len)
        System.arraycopy(src, offset, data, size, len)
        size += len
    }

    fun writeIntBe(v: Int) {
        ensure(4)
        putIntBe(data, size, v)
        size += 4
    }

    fun writeLongBe(v: Long) {
        ensure(8)
        putLongBe(data, size, v)
        size += 8
    }

    fun writeFloatBe(v: Float) = writeIntBe(v.toRawBits())

    fun writeUVarInt(value: Int) {
        require(value >= 0) { "Negative varint: $value" }
        writeUVarLong(value.toLong())
    }

    fun writeUVarLong(value: Long) {
        require(value >= 0L) { "Negative varlong: $value" }
        var v = value
        ensure(10)
        while ((v and 0x7FL.inv()) != 0L) {
            data[size++] = ((v.toInt() and 0x7F) or 0x80).toByte()
            v = v ushr 7
        }
        data[size++] = (v.toInt() and 0x7F).toByte()
    }

    fun toByteArray(): ByteArray = data.copyOf(size)

    fun framed(): ByteArray = frameBlock(data, size)

    private fun ensure(extra: Int) {
        val needed = size + extra
        if (needed <= data.size) return
        var cap = data.size
        while (cap < needed) cap = cap * 2 + 16
        data = data.copyOf(cap)
    }
}

/** Bounds-checked byte reader over a single block payload. Returns null on any malformed input. */
internal class ByteReader(private val data: ByteArray, private val end: Int = data.size) {
    var pos: Int = 0
        private set

    val remaining: Int get() = end - pos

    fun readIntBe(): Int? {
        if (remaining < 4) return null
        val v = getIntBe(data, pos)
        pos += 4
        return v
    }

    fun readLongBe(): Long? {
        if (remaining < 8) return null
        val v = getLongBe(data, pos)
        pos += 8
        return v
    }

    fun readFloatBe(): Float? = readIntBe()?.let { Float.fromBits(it) }

    fun readUVarLong(): Long? {
        var result = 0L
        var shift = 0
        while (shift <= 63) {
            if (pos >= end) return null
            val b = data[pos++].toInt() and 0xFF
            if (shift == 63 && b > 1) return null
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        return null
    }

    fun readUVarInt(): Int? {
        val v = readUVarLong() ?: return null
        return if (v in 0L..Int.MAX_VALUE.toLong()) v.toInt() else null
    }

    fun readBytes(length: Int): ByteArray? {
        if (length < 0 || remaining < length) return null
        val out = data.copyOfRange(pos, pos + length)
        pos += length
        return out
    }
}

/** Header check result for a segment or dictionary file. Older: ours, but in a form this version no longer reads. */
internal enum class HeaderStatus { Valid, NewerVersion, Older, Invalid }

internal fun checkFileHeader(header: ByteArray, expectedMagic: ByteArray, expectedResolution: ArchiveResolution? = null): HeaderStatus {
    if (header.size < HEADER_BYTES) return HeaderStatus.Invalid
    for (i in 0 until 4) if (header[i] != expectedMagic[i]) return HeaderStatus.Invalid
    val version = ((header[4].toInt() and 0xFF) shl 8) or (header[5].toInt() and 0xFF)
    val ours = expectedResolution?.formatVersion ?: ARCHIVE_FORMAT_VERSION
    if (version > ours) return HeaderStatus.NewerVersion
    if (version < 1) return HeaderStatus.Invalid
    if (expectedResolution != null) {
        if (header[6] != expectedResolution.code || header[7] != 0.toByte()) return HeaderStatus.Invalid
    } else {
        if (header[6] != 0.toByte() || header[7] != 0.toByte()) return HeaderStatus.Invalid
    }
    return if (version < ours) HeaderStatus.Older else HeaderStatus.Valid
}

internal fun buildSegmentHeader(resolution: ArchiveResolution): ByteBuffer = ByteBuffer.wrap(
    byteArrayOf(
        SEGMENT_MAGIC[0], SEGMENT_MAGIC[1], SEGMENT_MAGIC[2], SEGMENT_MAGIC[3],
        (resolution.formatVersion ushr 8).toByte(), (resolution.formatVersion and 0xFF).toByte(),
        resolution.code, 0,
    ),
)

internal fun buildDictHeader(): ByteBuffer = ByteBuffer.wrap(
    byteArrayOf(
        DICT_MAGIC[0], DICT_MAGIC[1], DICT_MAGIC[2], DICT_MAGIC[3],
        (ARCHIVE_FORMAT_VERSION ushr 8).toByte(), (ARCHIVE_FORMAT_VERSION and 0xFF).toByte(),
        0, 0,
    ),
)

/**
 * Explicit, unambiguous text encoding for [MetricKey].
 *
 * Uses tab-separated fields: `<targetType>\t<metricName>\t<opt(instance)>\t<targetFields...>`.
 * Non-null strings escape `\`, `\t`, `\n`, `\r`; optional strings prefix `+` for non-null and `-` for null.
 * Unknown target types or unknown metric names return null on decode so newer entries are skipped cleanly.
 */
internal object MetricKeyCodec {
    private val metricsByName: Map<String, Metric> = Metric.entries.associateBy { it.name }

    /** Encodes [key], or returns null for targets that are never archived ([MetricTarget.Inside]). */
    fun encode(key: MetricKey): String? {
        val metric = key.metric.name
        val inst = encodeOpt(key.instance)
        return when (val t = key.target) {
            is MetricTarget.Node -> "node\t$metric\t$inst\t${escape(t.name)}\t${escape(t.scope)}"
            is MetricTarget.Guest -> {
                val r = t.resource
                "guest\t$metric\t$inst\t${escape(r.remote)}\t${escape(r.scope)}\t${escape(r.kind)}\t${r.vmid}"
            }
            is MetricTarget.Storage -> "storage\t$metric\t$inst\t${escape(t.node)}\t${escape(t.storage)}\t${escape(t.scope)}"
            is MetricTarget.Backup -> "backup\t$metric\t$inst\t${escape(t.scope)}\t${encodeOpt(t.store)}"
            is MetricTarget.Inside -> null
        }
    }

    /** Decodes [text], returning null for unknown target types, unknown metrics, or malformed fields. */
    fun decode(text: String): MetricKey? {
        val parts = text.split('\t')
        if (parts.size < 4) return null
        val metric = metricsByName[parts[1]] ?: return null
        val instance = decodeOpt(parts[2]) ?: return null
        val target: MetricTarget = when (parts[0]) {
            "node" -> {
                if (parts.size != 5) return null
                val name = unescape(parts[3]) ?: return null
                val scope = unescape(parts[4]) ?: return null
                MetricTarget.Node(name, scope)
            }
            "guest" -> {
                if (parts.size != 7) return null
                val remote = unescape(parts[3]) ?: return null
                val scope = unescape(parts[4]) ?: return null
                val kind = unescape(parts[5]) ?: return null
                val vmid = parts[6].toIntOrNull() ?: return null
                try {
                    MetricTarget.Guest(ResourceId(remote, scope, kind, vmid))
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            "storage" -> {
                if (parts.size != 6) return null
                val node = unescape(parts[3]) ?: return null
                val storage = unescape(parts[4]) ?: return null
                val scope = unescape(parts[5]) ?: return null
                MetricTarget.Storage(node, storage, scope)
            }
            "backup" -> {
                if (parts.size != 5) return null
                val scope = unescape(parts[3]) ?: return null
                val store = decodeOpt(parts[4]) ?: return null
                MetricTarget.Backup(scope, store.value)
            }
            else -> return null
        }
        return MetricKey(target, metric, instance.value)
    }

    private class OptString(val value: String?)

    private fun encodeOpt(value: String?): String = if (value == null) "-" else "+${escape(value)}"

    private fun decodeOpt(raw: String): OptString? = when {
        raw == "-" -> OptString(null)
        raw.startsWith("+") -> unescape(raw.substring(1))?.let { OptString(it) }
        else -> null
    }

    private fun escape(s: String): String {
        val out = StringBuilder(s.length + 4)
        for (ch in s) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '\t' -> out.append("\\t")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun unescape(s: String): String? {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i++]
            if (ch != '\\') {
                out.append(ch)
            } else {
                if (i >= s.length) return null
                when (s[i++]) {
                    '\\' -> out.append('\\')
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> return null
                }
            }
        }
        return out.toString()
    }
}
