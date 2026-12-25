package local.ringleader.core.metrics.archive

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import local.ringleader.core.createOwnerOnlyDirectories
import local.ringleader.core.grantOwnerOnly

internal const val WRITE_CHUNK_SAMPLES: Int = 256
internal const val MAX_OPEN_INDICES: Int = 32
internal const val MAX_INDEX_CACHE_BYTES: Long = 8L * 1024L * 1024L
internal const val INDEX_IDLE_SECONDS: Double = 600.0

/** Compact primitive list of samples for one key and resolution. */
internal class SampleList(val hasMinMax: Boolean, initialCapacity: Int = 64) {
    private var times = LongArray(initialCapacity)
    private var avgs = FloatArray(initialCapacity)
    private var mins = if (hasMinMax) FloatArray(initialCapacity) else null
    private var maxs = if (hasMinMax) FloatArray(initialCapacity) else null
    private var slotsLow = if (hasMinMax) LongArray(initialCapacity) else null
    private var slotsHigh = if (hasMinMax) IntArray(initialCapacity) else null

    var size: Int = 0
        private set

    fun timeMs(i: Int): Long = times[i]
    fun avg(i: Int): Float = avgs[i]
    fun min(i: Int): Float = mins?.get(i) ?: Float.NaN
    fun max(i: Int): Float = maxs?.get(i) ?: Float.NaN

    /** The 10 s slots a 1 min or 15 min row counted, one bit each. */
    fun low(i: Int): Long = slotsLow?.get(i) ?: 0L
    fun high(i: Int): Int = slotsHigh?.get(i) ?: 0

    fun add(timeMs: Long, avg: Float, min: Float = Float.NaN, max: Float = Float.NaN, low: Long = 0L, high: Int = 0) {
        if (size == times.size) grow()
        times[size] = timeMs
        avgs[size] = avg
        mins?.set(size, min)
        maxs?.set(size, max)
        slotsLow?.set(size, low)
        slotsHigh?.set(size, high)
        size++
    }

    fun clear() { size = 0 }

    private fun grow() {
        val next = size * 2 + 16
        times = times.copyOf(next)
        avgs = avgs.copyOf(next)
        mins = mins?.copyOf(next)
        maxs = maxs?.copyOf(next)
        slotsLow = slotsLow?.copyOf(next)
        slotsHigh = slotsHigh?.copyOf(next)
    }
}

/** Compact primitive list of file offsets for one key inside a segment file. */
internal class LongOffsetList(initialCapacity: Int = 8) {
    private var items = LongArray(initialCapacity)
    var size: Int = 0
        private set

    fun get(i: Int): Long = items[i]

    fun add(offset: Long) {
        if (size == items.size) items = items.copyOf(size * 2 + 8)
        items[size++] = offset
    }

    fun estimatedBytes(): Long = 32L + items.size.toLong() * 8L
}

/**
 * In-memory index of one segment file: maps each key number to the file offsets of its blocks.
 * Built once by scanning the segment, updated incrementally on appends, and dropped when idle or over cap.
 */
internal class SegmentIndex(
    val path: Path,
    val resolution: ArchiveResolution,
    var validEnd: Long,
    var untouchable: Boolean,
    var newerVersion: Boolean,
    var lastUsedTime: Double,
) {
    private val byKey = HashMap<Int, LongOffsetList>()
    var estimatedBytes: Long = 128L
        private set

    fun addOffset(keyId: Int, offset: Long) {
        val existing = byKey[keyId]
        if (existing == null) {
            val list = LongOffsetList(8)
            list.add(offset)
            byKey[keyId] = list
            estimatedBytes += 48L + list.estimatedBytes()
        } else {
            val before = existing.estimatedBytes()
            existing.add(offset)
            estimatedBytes += existing.estimatedBytes() - before
        }
    }

    fun offsetsFor(keyId: Int): LongOffsetList? = byKey[keyId]
}

/** Bounded LRU + idle-evicting cache of per-segment indices. Single-threaded (archive dispatcher only). */
internal class SegmentIndexCache(
    private val maxEntries: Int = MAX_OPEN_INDICES,
    private val maxBytes: Long = MAX_INDEX_CACHE_BYTES,
    private val idleSeconds: Double = INDEX_IDLE_SECONDS,
) {
    private val entries = LinkedHashMap<Path, SegmentIndex>(32, 0.75f, true)
    var totalBytes: Long = 0L
        private set

    fun size(): Int = entries.size

    fun getOrLoad(path: Path, resolution: ArchiveResolution, now: Double): SegmentIndex {
        evictIdle(now)
        val cached = entries[path]
        val fileSize = safeFileSize(path)
        if (cached != null) {
            cached.lastUsedTime = now
            if (cached.untouchable || fileSize == cached.validEnd) return cached
            if (fileSize > cached.validEnd) {
                val before = cached.estimatedBytes
                scanSegmentTail(path, resolution, cached)
                totalBytes += cached.estimatedBytes - before
                evictIfOverLimit(keep = path)
                return cached
            }
            // File shrank externally: drop and rebuild cleanly.
            remove(path)
        }
        val built = scanSegmentFile(path, resolution, now)
        if (!built.untouchable && built.validEnd >= HEADER_BYTES) {
            entries[path] = built
            totalBytes += built.estimatedBytes
            evictIfOverLimit(keep = path)
        }
        return built
    }

    /** Updates a cached index in place when the writer appends a verified block at [blockOffset]. */
    fun recordAppended(path: Path, keyId: Int, blockOffset: Long, newValidEnd: Long, now: Double) {
        val index = entries[path] ?: return
        if (index.untouchable || index.validEnd != blockOffset) return
        val before = index.estimatedBytes
        index.addOffset(keyId, blockOffset)
        index.validEnd = newValidEnd
        index.lastUsedTime = now
        totalBytes += index.estimatedBytes - before
        evictIfOverLimit(keep = path)
    }

    fun evictIdle(now: Double) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val age = now - e.value.lastUsedTime
            if (age > idleSeconds || age < -idleSeconds) {
                totalBytes -= e.value.estimatedBytes
                it.remove()
            }
        }
        if (totalBytes < 0L) totalBytes = 0L
    }

    fun invalidate(path: Path) { remove(path) }

    fun clear() {
        entries.clear()
        totalBytes = 0L
    }

    private fun remove(path: Path) {
        val removed = entries.remove(path) ?: return
        totalBytes = maxOf(0L, totalBytes - removed.estimatedBytes)
    }

    private fun evictIfOverLimit(keep: Path) {
        val it = entries.entries.iterator()
        while ((entries.size > maxEntries || totalBytes > maxBytes) && it.hasNext()) {
            val e = it.next()
            if (e.key == keep && entries.size == 1) break
            if (e.key == keep) continue
            totalBytes = maxOf(0L, totalBytes - e.value.estimatedBytes)
            it.remove()
        }
    }
}

/** Encodes a slice `[fromIdx, toIdx)` of [samples] (in rising time order) into a framed segment block. */
internal fun encodeSegmentBlock(
    keyId: Int,
    resolution: ArchiveResolution,
    samples: SampleList,
    fromIdx: Int,
    toIdx: Int,
    writer: ByteWriter = ByteWriter(512),
): ByteArray {
    val count = toIdx - fromIdx
    require(count in 1..MAX_SAMPLES_PER_BLOCK) { "Invalid block sample count: $count" }
    writer.reset()
    writer.writeUVarInt(keyId)
    writer.writeUVarInt(count)
    var prevTime = samples.timeMs(fromIdx)
    writer.writeLongBe(prevTime)
    writeValues(writer, resolution, samples, fromIdx)
    for (i in (fromIdx + 1) until toIdx) {
        val t = samples.timeMs(i)
        val delta = maxOf(0L, t - prevTime)
        writer.writeUVarLong(delta)
        prevTime = t
        writeValues(writer, resolution, samples, i)
    }
    return writer.framed()
}

/** The lowest, the highest and the counted slots of a rollup row: 4 + 4 + 8 + 4 bytes. */
private const val ROLLUP_EXTRA_BYTES = 20

private fun writeValues(writer: ByteWriter, resolution: ArchiveResolution, samples: SampleList, i: Int) {
    writer.writeFloatBe(samples.avg(i))
    if (!resolution.hasMinMax) return
    writer.writeFloatBe(samples.min(i))
    writer.writeFloatBe(samples.max(i))
    writer.writeLongBe(samples.low(i))
    writer.writeIntBe(samples.high(i))
}

/**
 * Decodes one verified payload into [out] (if [out] is non-null and key matches [wantedKeyId]),
 * returning the block's `keyId` or -1 if structurally invalid.
 */
internal fun decodeSegmentPayload(
    payload: ByteArray,
    length: Int,
    resolution: ArchiveResolution,
    wantedKeyId: Int = -1,
    out: SampleList? = null,
    fromMs: Long = Long.MIN_VALUE,
    toMs: Long = Long.MAX_VALUE,
): Int {
    val reader = ByteReader(payload, length)
    val keyId = reader.readUVarInt() ?: return -1
    if (keyId <= 0 || keyId > MAX_DICT_ENTRIES) return -1
    val count = reader.readUVarInt() ?: return -1
    if (count !in 1..MAX_SAMPLES_PER_BLOCK) return -1
    val startTime = reader.readLongBe() ?: return -1
    if (startTime < 0L) return -1
    val minBytesPerSample = if (resolution.hasMinMax) 4 + ROLLUP_EXTRA_BYTES else 4
    // Quick bound check before iterating: sample 0 needs minBytesPerSample, rest need at least 1 + minBytesPerSample.
    val minRequired = minBytesPerSample.toLong() + (count - 1).toLong() * (minBytesPerSample + 1)
    if (reader.remaining.toLong() < minRequired) return -1

    val collect = out != null && (wantedKeyId < 0 || keyId == wantedKeyId)
    var timeMs = startTime
    for (i in 0 until count) {
        if (i > 0) {
            val delta = reader.readUVarLong() ?: return -1
            if (Long.MAX_VALUE - timeMs < delta) return -1
            timeMs += delta
        }
        val avg = reader.readFloatBe() ?: return -1
        if (!avg.isFinite()) return -1
        val minVal: Float
        val maxVal: Float
        var low = 0L
        var high = 0
        if (resolution.hasMinMax) {
            minVal = reader.readFloatBe() ?: return -1
            maxVal = reader.readFloatBe() ?: return -1
            if (!minVal.isFinite() || !maxVal.isFinite()) return -1
            low = reader.readLongBe() ?: return -1
            high = reader.readIntBe() ?: return -1
        } else {
            minVal = Float.NaN
            maxVal = Float.NaN
        }
        if (collect && timeMs in fromMs..toMs) {
            out.add(timeMs, avg, minVal, maxVal, low, high)
        }
    }
    if (reader.remaining != 0) return -1
    return keyId
}

/** Scans a segment file from byte 0 to build its [SegmentIndex] and find its [SegmentIndex.validEnd]. */
internal fun scanSegmentFile(path: Path, resolution: ArchiveResolution, now: Double): SegmentIndex {
    if (Files.isSymbolicLink(path) || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
        return SegmentIndex(path, resolution, 0L, untouchable = Files.isSymbolicLink(path), newerVersion = false, lastUsedTime = now)
    }
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        return SegmentIndex(path, resolution, 0L, untouchable = true, newerVersion = false, lastUsedTime = now)
    }
    try {
        FileChannel.open(path, StandardOpenOption.READ).use { ch ->
            val fileSize = ch.size()
            if (fileSize < HEADER_BYTES) {
                // The app stopped while it made this file. There is nothing in it yet, so the writer starts it again.
                return SegmentIndex(path, resolution, 0L, untouchable = false, newerVersion = false, lastUsedTime = now)
            }
            val hdr = ByteArray(HEADER_BYTES)
            if (!readFully(ch, hdr, 0L)) {
                return SegmentIndex(path, resolution, 0L, untouchable = true, newerVersion = false, lastUsedTime = now)
            }
            when (checkFileHeader(hdr, SEGMENT_MAGIC, resolution)) {
                HeaderStatus.Valid -> {
                    val index = SegmentIndex(path, resolution, HEADER_BYTES.toLong(), untouchable = false, newerVersion = false, lastUsedTime = now)
                    scanBlocksFrom(ch, fileSize, resolution, index)
                    return index
                }
                HeaderStatus.NewerVersion -> {
                    return SegmentIndex(path, resolution, 0L, untouchable = true, newerVersion = true, lastUsedTime = now)
                }
                HeaderStatus.Older -> {
                    // Nothing of it can be read. It counts as empty, and the writer starts it again.
                    return SegmentIndex(path, resolution, 0L, untouchable = false, newerVersion = false, lastUsedTime = now)
                }
                HeaderStatus.Invalid -> {
                    return SegmentIndex(path, resolution, 0L, untouchable = true, newerVersion = false, lastUsedTime = now)
                }
            }
        }
    } catch (_: IOException) {
        // Unread is not empty: a writer that took it for empty would cut the file off.
        return SegmentIndex(path, resolution, 0L, untouchable = true, newerVersion = false, lastUsedTime = now)
    }
}

/** Scans any blocks appended after [index.validEnd]. */
internal fun scanSegmentTail(path: Path, resolution: ArchiveResolution, index: SegmentIndex) {
    if (index.untouchable || Files.isSymbolicLink(path)) return
    try {
        FileChannel.open(path, StandardOpenOption.READ).use { ch ->
            val fileSize = ch.size()
            if (fileSize > index.validEnd) scanBlocksFrom(ch, fileSize, resolution, index)
        }
    } catch (_: IOException) {
        // Keep previously indexed prefix.
    }
}

private fun scanBlocksFrom(ch: FileChannel, fileSize: Long, resolution: ArchiveResolution, index: SegmentIndex) {
    // Buffered sequential scan avoids one syscall per block while indexing multi-megabyte segments.
    val chunkSize = 65_536
    val chunk = ByteArray(chunkSize)
    var chunkFilePos = index.validEnd
    var chunkLen = 0
    var chunkPos = 0

    fun ensureBytes(needed: Int): Boolean {
        val avail = chunkLen - chunkPos
        if (avail >= needed) return true
        if (avail > 0) System.arraycopy(chunk, chunkPos, chunk, 0, avail)
        chunkFilePos += chunkPos
        chunkPos = 0
        chunkLen = avail
        while (chunkLen < needed) {
            val remainingInFile = fileSize - (chunkFilePos + chunkLen)
            if (remainingInFile <= 0L) return false
            val toRead = minOf((chunk.size - chunkLen).toLong(), remainingInFile).toInt()
            val n = ch.read(ByteBuffer.wrap(chunk, chunkLen, toRead), chunkFilePos + chunkLen)
            if (n <= 0) return false
            chunkLen += n
        }
        return true
    }

    var offset = index.validEnd
    val scratchPayload = ByteArray(MAX_BLOCK_BYTES)
    while (offset + BLOCK_HEADER_BYTES <= fileSize) {
        if (!ensureBytes(BLOCK_HEADER_BYTES)) break
        val length = getIntBe(chunk, chunkPos)
        val expectedCrc = getIntBe(chunk, chunkPos + 4)
        if (length !in 1..MAX_BLOCK_BYTES) break
        if (offset + BLOCK_HEADER_BYTES + length > fileSize) break
        chunkPos += BLOCK_HEADER_BYTES

        var copied = 0
        while (copied < length) {
            val avail = chunkLen - chunkPos
            if (avail == 0) {
                if (!ensureBytes(1)) break
            }
            val take = minOf(length - copied, chunkLen - chunkPos)
            System.arraycopy(chunk, chunkPos, scratchPayload, copied, take)
            chunkPos += take
            copied += take
        }
        if (copied != length) break
        if (blockCrc32c(length, scratchPayload, 0) != expectedCrc) break
        val keyId = decodeSegmentPayload(scratchPayload, length, resolution)
        if (keyId <= 0) break
        index.addOffset(keyId, offset)
        offset += BLOCK_HEADER_BYTES + length
    }
    index.validEnd = offset
}

/** Reads only the blocks for [keyId] in [path] using [index], appending points within `[fromMs, toMs]` to [out]. */
internal fun readIndexedKeySamples(
    path: Path,
    resolution: ArchiveResolution,
    index: SegmentIndex,
    keyId: Int,
    fromMs: Long,
    toMs: Long,
    out: SampleList,
) {
    if (index.untouchable || Files.isSymbolicLink(path)) return
    val offsets = index.offsetsFor(keyId) ?: return
    if (offsets.size == 0) return
    try {
        FileChannel.open(path, StandardOpenOption.READ).use { ch ->
            val fileSize = ch.size()
            val hdr = ByteArray(BLOCK_HEADER_BYTES)
            var payload = ByteArray(4096)
            for (i in 0 until offsets.size) {
                val off = offsets.get(i)
                if (off < HEADER_BYTES || off + BLOCK_HEADER_BYTES > fileSize) break
                if (!readFully(ch, hdr, off)) break
                val length = getIntBe(hdr, 0)
                val expectedCrc = getIntBe(hdr, 4)
                if (length !in 1..MAX_BLOCK_BYTES) break
                if (off + BLOCK_HEADER_BYTES + length > fileSize) break
                if (payload.size < length) payload = ByteArray(length)
                if (!readFully(ch, payload, off + BLOCK_HEADER_BYTES, length)) break
                if (blockCrc32c(length, payload, 0) != expectedCrc) break
                val readKey = decodeSegmentPayload(payload, length, resolution, wantedKeyId = keyId, out = out, fromMs = fromMs, toMs = toMs)
                if (readKey <= 0) break
            }
        }
    } catch (_: IOException) {
        // Return whatever was cleanly read before the error.
    }
}

/**
 * Append-only writer for one segment file.
 * An existing file in an older form is started again.
 * On first open of an existing valid file, truncates any trailing cut-off or corrupt block before appending.
 * Never touches a file with a bad header or newer format version.
 */
internal class SegmentWriter(
    val path: Path,
    val resolution: ArchiveResolution,
    private val indexCache: SegmentIndexCache,
) {
    private var channel: FileChannel? = null
    private var validEnd: Long = 0L
    var untouchable: Boolean = false
        private set
    var newerVersion: Boolean = false
        private set

    /** Appends framed blocks for [keyId] and returns the number of bytes written. Throws [IOException] on failure. */
    fun appendSamples(keyId: Int, samples: SampleList, now: Double, writer: ByteWriter): Long {
        if (samples.size == 0) return 0L
        val ordered = orderByTimeIfNeeded(samples)
        val ch = ensureOpen(now)
        if (untouchable) return 0L
        var totalWritten = 0L
        var i = 0
        while (i < ordered.size) {
            val end = minOf(i + WRITE_CHUNK_SAMPLES, ordered.size)
            val framed = encodeSegmentBlock(keyId, resolution, ordered, i, end, writer)
            val blockOffset = validEnd
            writeFully(ch, ByteBuffer.wrap(framed))
            validEnd += framed.size
            totalWritten += framed.size
            indexCache.recordAppended(path, keyId, blockOffset, validEnd, now)
            i = end
        }
        return totalWritten
    }

    fun close() {
        channel?.let { ch ->
            try { ch.close() } catch (_: IOException) { /* best effort */ }
        }
        channel = null
    }

    private fun ensureOpen(now: Double): FileChannel {
        channel?.let { if (it.isOpen) return it }
        if (Files.isSymbolicLink(path)) {
            untouchable = true
            throw IOException("Segment path is a symbolic link.")
        }
        val parent = path.parent ?: throw IOException("Segment has no parent folder.")
        createOwnerOnlyDirectories(parent)
        val existed = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        if (existed) {
            val scanned = indexCache.getOrLoad(path, resolution, now)
            if (scanned.untouchable) {
                untouchable = true
                newerVersion = scanned.newerVersion
                return openDummyGuard()
            }
            validEnd = scanned.validEnd
            val ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)
            try {
                if (ch.size() > validEnd) ch.truncate(validEnd)
                ch.position(validEnd)
                if (validEnd < HEADER_BYTES) {
                    writeFully(ch, buildSegmentHeader(resolution))
                    validEnd = HEADER_BYTES.toLong()
                }
            } catch (e: IOException) {
                try { ch.close() } catch (_: IOException) { /* best effort */ }
                throw e
            }
            channel = ch
            return ch
        } else {
            val ch = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)
            try {
                grantOwnerOnly(path)
                writeFully(ch, buildSegmentHeader(resolution))
                validEnd = HEADER_BYTES.toLong()
            } catch (e: IOException) {
                try { ch.close() } catch (_: IOException) { /* best effort */ }
                throw e
            }
            channel = ch
            return ch
        }
    }

    private fun openDummyGuard(): FileChannel {
        throw UntouchableSegmentException(newerVersion)
    }
}

/** Raised internally when an existing segment has a newer format version or invalid header and must not be modified. */
internal class UntouchableSegmentException(val newerVersion: Boolean) : IOException("Segment file cannot be modified.")

private fun orderByTimeIfNeeded(samples: SampleList): SampleList {
    var ordered = true
    for (i in 1 until samples.size) {
        if (samples.timeMs(i) < samples.timeMs(i - 1)) {
            ordered = false
            break
        }
    }
    if (ordered) return samples
    val indices = (0 until samples.size).sortedBy { samples.timeMs(it) }
    val out = SampleList(samples.hasMinMax, samples.size)
    for (idx in indices) out.add(samples.timeMs(idx), samples.avg(idx), samples.min(idx), samples.max(idx), samples.low(idx), samples.high(idx))
    return out
}
