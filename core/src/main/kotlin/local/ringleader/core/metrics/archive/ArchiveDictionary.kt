package local.ringleader.core.metrics.archive

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import local.ringleader.core.createOwnerOnlyDirectories
import local.ringleader.core.grantOwnerOnly
import local.ringleader.core.metrics.MetricKey

/**
 * Per-server dictionary mapping integer key numbers to encoded [MetricKey] text (`keys.rmk`).
 *
 * New keys are buffered and flushed before any segment block referencing them is written.
 * Unknown target types or metrics from future versions are skipped while preserving their key numbers.
 *
 * The file never grows past [maxBytes], because only that much of it is read back: a key beyond it would be forgotten and its
 * number given to another key, whose line would then show the first one's samples. New keys are refused instead.
 */
internal class ArchiveDictionary(private val file: Path, private val maxBytes: Long = MAX_DICT_FILE_BYTES) {
    private val keyToId = HashMap<MetricKey, Int>()
    private val pending = ArrayList<Pair<Int, String>>()
    /** The most room [pending] can take in the file. */
    private var pendingBytes: Long = 0L
    private var maxKeyId: Int = 0
    private var loaded: Boolean = false
    private var validEnd: Long = 0L
    private var writeChannel: FileChannel? = null

    /** True when the existing dictionary file has a bad header or newer format version and must be left untouched. */
    var untouchable: Boolean = false
        private set
    var newerVersion: Boolean = false
        private set

    fun idOf(key: MetricKey): Int? {
        ensureLoaded()
        return keyToId[key]
    }

    /** Assigns or returns an integer key ID for [key], or null if [key] is not archivable or the dictionary is full/untouchable. */
    fun getOrAssign(key: MetricKey): Int? {
        ensureLoaded()
        if (untouchable) return null
        keyToId[key]?.let { return it }
        if (maxKeyId >= MAX_DICT_ENTRIES) return null
        val encoded = MetricKeyCodec.encode(key) ?: return null
        val encodedBytes = encoded.toByteArray(Charsets.UTF_8)
        if (encodedBytes.isEmpty() || encodedBytes.size > MAX_KEY_TEXT_BYTES) return null
        val room = encodedBytes.size + ENTRY_OVERHEAD_BYTES
        if (maxOf(validEnd, HEADER_BYTES.toLong()) + pendingBytes + room > maxBytes) return null
        pendingBytes += room
        val id = ++maxKeyId
        keyToId[key] = id
        pending.add(id to encoded)
        return id
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    /**
     * Flushes all newly assigned keys to `keys.rmk`, truncating any trailing corrupt block first.
     * Throws [IOException] on disk errors so the caller can disable writing and report a problem.
     */
    fun flushPending(): Long {
        ensureLoaded()
        if (untouchable) throw IOException("Dictionary file is untouchable.")
        if (pending.isEmpty()) return 0L
        val channel = openForWrite()
        var writtenBytes = 0L
        val writer = ByteWriter(1024)
        var idx = 0
        while (idx < pending.size) {
            writer.reset()
            // Pack as many entries as fit inside MAX_BLOCK_BYTES.
            val batch = ArrayList<Pair<Int, ByteArray>>()
            var approx = 5 // entryCount varint
            while (idx < pending.size) {
                val (id, text) = pending[idx]
                val bytes = text.toByteArray(Charsets.UTF_8)
                val entrySize = 10 + bytes.size
                if (batch.isNotEmpty() && approx + entrySize > MAX_BLOCK_BYTES) break
                batch.add(id to bytes)
                approx += entrySize
                idx++
            }
            writer.writeUVarInt(batch.size)
            for ((id, bytes) in batch) {
                writer.writeUVarInt(id)
                writer.writeUVarInt(bytes.size)
                writer.writeBytes(bytes)
            }
            val framed = writer.framed()
            writeFully(channel, ByteBuffer.wrap(framed))
            validEnd += framed.size
            writtenBytes += framed.size
        }
        pending.clear()
        pendingBytes = 0L
        return writtenBytes
    }

    /** Reloads from disk (for example when opened read-only and another process appended new keys). */
    fun reloadIfGrown() {
        if (!loaded) {
            ensureLoaded()
            return
        }
        if (untouchable || writeChannel != null) return
        val size = safeFileSize(file)
        if (size > validEnd) readFromOffset(validEnd)
    }

    fun close() {
        writeChannel?.let { ch ->
            try { ch.close() } catch (_: IOException) { /* closing on shutdown */ }
        }
        writeChannel = null
    }

    fun reset() {
        close()
        keyToId.clear()
        pending.clear()
        pendingBytes = 0L
        maxKeyId = 0
        loaded = false
        validEnd = 0L
        untouchable = false
        newerVersion = false
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (Files.isSymbolicLink(file)) {
            untouchable = true
            return
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            validEnd = 0L
            return
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            untouchable = true
            return
        }
        readFromOffset(0L)
    }

    private fun readFromOffset(startOffset: Long) {
        try {
            FileChannel.open(file, StandardOpenOption.READ).use { ch ->
                val fileSize = ch.size()
                var offset = startOffset
                if (offset == 0L) {
                    if (fileSize < HEADER_BYTES) {
                        untouchable = true
                        return
                    }
                    val hdr = ByteArray(HEADER_BYTES)
                    if (!readFully(ch, hdr, 0L)) {
                        untouchable = true
                        return
                    }
                    when (checkFileHeader(hdr, DICT_MAGIC)) {
                        HeaderStatus.Valid -> offset = HEADER_BYTES.toLong()
                        HeaderStatus.NewerVersion -> {
                            untouchable = true
                            newerVersion = true
                            return
                        }
                        HeaderStatus.Older, HeaderStatus.Invalid -> {
                            untouchable = true
                            return
                        }
                    }
                }
                val scanLimit = minOf(fileSize, maxBytes)
                val blockHdr = ByteArray(BLOCK_HEADER_BYTES)
                while (offset + BLOCK_HEADER_BYTES <= scanLimit) {
                    if (!readFully(ch, blockHdr, offset)) break
                    val length = getIntBe(blockHdr, 0)
                    val expectedCrc = getIntBe(blockHdr, 4)
                    if (length !in 1..MAX_BLOCK_BYTES) break
                    if (offset + BLOCK_HEADER_BYTES + length > scanLimit) break
                    val payload = ByteArray(length)
                    if (!readFully(ch, payload, offset + BLOCK_HEADER_BYTES)) break
                    if (blockCrc32c(length, payload) != expectedCrc) break
                    if (!decodeDictBlock(payload)) break
                    offset += BLOCK_HEADER_BYTES + length
                }
                validEnd = offset
            }
        } catch (_: IOException) {
            // Unreadable dictionary behaves as empty/partial without throwing into the app.
        }
    }

    private fun decodeDictBlock(payload: ByteArray): Boolean {
        val reader = ByteReader(payload)
        val count = reader.readUVarInt() ?: return false
        if (count <= 0 || count > MAX_DICT_ENTRIES) return false
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = ArrayList<Pair<Int, MetricKey?>>(minOf(count, 256))
        for (i in 0 until count) {
            val id = reader.readUVarInt() ?: return false
            if (id <= 0 || id > MAX_DICT_ENTRIES) return false
            val textLen = reader.readUVarInt() ?: return false
            if (textLen !in 1..MAX_KEY_TEXT_BYTES) return false
            val textBytes = reader.readBytes(textLen) ?: return false
            val text = try {
                decoder.decode(ByteBuffer.wrap(textBytes)).toString()
            } catch (_: CharacterCodingException) {
                return false
            }
            decoded.add(id to MetricKeyCodec.decode(text))
        }
        if (reader.remaining != 0) return false
        for ((id, key) in decoded) {
            if (id > maxKeyId) maxKeyId = id
            if (key != null) keyToId[key] = id
        }
        return true
    }

    private fun openForWrite(): FileChannel {
        writeChannel?.let { if (it.isOpen) return it }
        if (Files.isSymbolicLink(file)) throw IOException("Dictionary path is a symbolic link.")
        val parent = file.parent ?: throw IOException("Dictionary has no parent folder.")
        createOwnerOnlyDirectories(parent)
        val existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
        val ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
        try {
            if (!existed) grantOwnerOnly(file)
            val size = ch.size()
            if (size == 0L && validEnd == 0L) {
                writeFully(ch, buildDictHeader())
                validEnd = HEADER_BYTES.toLong()
            } else {
                if (validEnd < HEADER_BYTES) throw IOException("Dictionary header is invalid.")
                if (size > validEnd) ch.truncate(validEnd)
                ch.position(validEnd)
            }
        } catch (e: IOException) {
            try { ch.close() } catch (_: IOException) { /* best effort */ }
            throw e
        }
        writeChannel = ch
        return ch
    }

    private companion object {
        /** Number, length and, at worst, a block of its own around the text of one key. */
        const val ENTRY_OVERHEAD_BYTES = 24
    }
}

internal fun readFully(channel: FileChannel, dest: ByteArray, offset: Long, length: Int = dest.size): Boolean {
    val buf = ByteBuffer.wrap(dest, 0, length)
    var pos = offset
    while (buf.hasRemaining()) {
        val n = channel.read(buf, pos)
        if (n <= 0) return false
        pos += n
    }
    return true
}

internal fun writeFully(channel: FileChannel, src: ByteBuffer) {
    while (src.hasRemaining()) {
        val n = channel.write(src)
        if (n <= 0) throw IOException("Short write to archive file.")
    }
}

internal fun safeFileSize(path: Path): Long = try {
    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) 0L
    else Files.size(path)
} catch (_: IOException) {
    0L
}
