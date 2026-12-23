package local.ringleader.desktop

import local.ringleader.core.Redact
import local.ringleader.core.createOwnerOnlyDirectories
import local.ringleader.core.grantOwnerOnly
import local.ringleader.core.ownerFilePermissions
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.LinkedHashMap

/**
 * Local-only crash log (`crash.log`, rotated to `crash.old.log`) and per-process run markers (`running-<pid>.marker`)
 * in the user's config folder. Never sent anywhere; every entry is passed through [Redact.text] before writing.
 *
 * Construction touches no files. Every operation swallows its own failures so logging can never block or break the app.
 */
internal class CrashLog(
    private val dir: Path,
    private val version: String,
    private val pid: Long = ProcessHandle.current().pid(),
    private val clock: () -> Instant = Instant::now,
    /** The start time of the process [pid], or null when no such process runs. */
    private val startOf: (Long) -> Instant? = { id ->
        runCatching {
            ProcessHandle.of(id).filter { it.isAlive }.flatMap { it.info().startInstant() }.orElse(null)
        }.getOrNull()
    },
) {
    private val lock = Any()
    private val seenFailures = object : LinkedHashMap<FailureKey, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FailureKey, Int>?): Boolean =
            size > MAX_TRACKED_FAILURES
    }

    /** Installs this log as the default uncaught exception handler, chaining any handler already set. */
    fun install() {
        runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(handler(previous))
        }
    }

    /**
     * Builds an uncaught exception handler that records the error first and then hands off to [previous],
     * or prints to stderr like the JVM default when there was none. Never holds the lock while calling [previous].
     */
    internal fun handler(previous: Thread.UncaughtExceptionHandler?): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, error ->
            val name = runCatching { thread.name }.getOrDefault("unknown")
            record(name, error)
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                runCatching {
                    System.err.print("Exception in thread \"$name\" ")
                    error.printStackTrace(System.err)
                }.onFailure {
                    runCatching { System.err.println("Exception in thread \"$name\" ${safeHeader(error)}") }
                }
            }
        }

    /** Starts tracking this run and removes our marker when the JVM shuts down normally. */
    fun watchRun() {
        runCatching {
            begin()
            val hook = Thread({ end() }, "ringmaster-crash-marker")
            runCatching { Runtime.getRuntime().addShutdownHook(hook) }.onFailure { end() }
        }
    }

    /**
     * Checks existing run markers for processes that vanished without closing, notes each dead run in `crash.log`,
     * deletes those stale markers, and then writes this process's own marker.
     */
    fun begin() {
        runCatching {
            synchronized(lock) {
                if (Files.isSymbolicLink(dir)) return
                if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    return
                }
                inspectExistingMarkers()
                writeOwnMarker()
            }
        }
    }

    /** Removes this process's run marker on normal exit. Creates nothing if the folder was already wiped. */
    fun end() {
        runCatching {
            synchronized(lock) {
                if (Files.isSymbolicLink(dir)) return
                val own = markerPath()
                if (!Files.isSymbolicLink(own)) Files.deleteIfExists(own)
            }
        }
    }

    /** Appends one redacted, size-capped crash entry, ignoring repeats past [MAX_SAME_FAILURE] per run. */
    fun record(thread: String, error: Throwable) {
        runCatching {
            synchronized(lock) {
                val key = failureKey(error)
                val count = seenFailures[key] ?: 0
                if (count >= MAX_SAME_FAILURE) return
                seenFailures[key] = count + 1
                appendEntry(formatCrashEntry(thread, error))
            }
        }
    }

    private fun inspectExistingMarkers() {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        val markers = Files.list(dir).use { stream ->
            stream.filter { isMarkerFileName(it.fileName.toString()) }
                .sorted(compareBy { it.fileName.toString() })
                .toList()
        }
        for (file in markers) {
            runCatching { inspectMarker(file) }
        }
    }

    private fun inspectMarker(file: Path) {
        if (Files.isSymbolicLink(file)) return
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return
        val name = file.fileName.toString()
        val markerPid = name.removePrefix(MARKER_PREFIX).removeSuffix(MARKER_SUFFIX).toLongOrNull()
        if (markerPid == null || markerPid <= 0L) {
            Files.deleteIfExists(file)
            return
        }
        val bytes = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_MARKER_BYTES + 1) }
        if (bytes.size > MAX_MARKER_BYTES) {
            Files.deleteIfExists(file)
            return
        }
        val text = runCatching {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        val marker = text?.let(::parseMarker)
        if (marker == null) {
            Files.deleteIfExists(file)
            return
        }
        if (isRunning(markerPid, marker.processStart)) return
        appendEntry(formatUncleanRunEntry(marker))
        Files.deleteIfExists(file)
    }

    private fun isRunning(markerPid: Long, recordedStart: Instant?): Boolean {
        val currentStart = runCatching { startOf(markerPid) }.getOrNull() ?: return false
        if (recordedStart == null) return true
        return Duration.between(recordedStart, currentStart).abs() <= START_TOLERANCE
    }

    private fun writeOwnMarker() {
        if (!ensureDir()) return
        val own = markerPath()
        if (!ensureRegularFile(own)) return
        val started = clock()
        val processStart = runCatching { startOf(pid) }.getOrNull()?.toString() ?: UNKNOWN_START
        val cleanVersion = version.replace('\r', ' ').replace('\n', ' ').trim().ifEmpty { "unknown" }
        val bytes = "started=$started\nprocessStart=$processStart\nversion=$cleanVersion\n"
            .toByteArray(StandardCharsets.UTF_8)
        Files.newOutputStream(
            own,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS,
        ).use { it.write(bytes) }
    }

    private fun appendEntry(entry: String) {
        if (!ensureDir()) return
        val log = dir.resolve(LOG_NAME)
        val old = dir.resolve(OLD_LOG_NAME)
        if (Files.isSymbolicLink(log)) return
        if (Files.exists(log, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        val bytes = entry.toByteArray(StandardCharsets.UTF_8)
        val currentSize = if (Files.exists(log, LinkOption.NOFOLLOW_LINKS)) Files.size(log) else 0L
        if (currentSize > 0L && currentSize + bytes.size > MAX_LOG_BYTES) {
            if (!rotate(log, old)) return
        }
        if (!ensureRegularFile(log)) return
        Files.newOutputStream(
            log,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
            LinkOption.NOFOLLOW_LINKS,
        ).use { it.write(bytes) }
    }

    private fun rotate(log: Path, old: Path): Boolean {
        if (Files.isSymbolicLink(log) || Files.isSymbolicLink(old)) return false
        if (Files.exists(old, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        try {
            Files.move(log, old, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(log, old, StandardCopyOption.REPLACE_EXISTING)
        }
        grantOwnerOnly(old)
        return true
    }

    private fun ensureDir(): Boolean {
        if (Files.isSymbolicLink(dir)) return false
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        createOwnerOnlyDirectories(dir)
        return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
    }

    private fun ensureRegularFile(path: Path): Boolean {
        if (Files.isSymbolicLink(path)) return false
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        }
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(ownerFilePermissions()))
        } else {
            Files.createFile(path)
        }
        grantOwnerOnly(path)
        return true
    }

    private fun markerPath(): Path = dir.resolve("$MARKER_PREFIX$pid$MARKER_SUFFIX")

    private fun parseMarker(text: String): Marker? {
        val values = HashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val eq = line.indexOf('=')
            if (eq <= 0) return null
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            if (key in values) return null
            values[key] = value
        }
        val started = values["started"]?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        val version = values["version"]?.takeIf { it.isNotEmpty() && it.length <= MAX_VERSION_CHARS } ?: return null
        val startRaw = values["processStart"] ?: return null
        val processStart = if (startRaw == UNKNOWN_START) {
            null
        } else {
            runCatching { Instant.parse(startRaw) }.getOrNull() ?: return null
        }
        return Marker(started, processStart, version)
    }

    private fun formatCrashEntry(thread: String, error: Throwable): String {
        val raw = StringBuilder(1024)
        appendHeader(raw)
        raw.append("Thread: ").append(thread).append('\n')
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val cut = appendThrowable(raw, error, "", "", seen, depth = 0, limit = RAW_CAPTURE_LIMIT)
        return finalizeEntry(raw.toString(), cut)
    }

    private fun formatUncleanRunEntry(marker: Marker): String {
        val osName = System.getProperty("os.name").orEmpty()
        val actor = if (osName.startsWith("Windows", ignoreCase = true)) "Windows" else "the system"
        val raw = StringBuilder(256)
        appendHeader(raw)
        raw.append("The previous run (started ").append(marker.started)
        raw.append(", version ").append(marker.version)
        raw.append(") ended without closing. If no error is listed just above, ")
        raw.append(actor)
        raw.append(", a power loss or another program ended it, or the Java runtime itself failed.\n")
        return finalizeEntry(raw.toString(), alreadyCut = false)
    }

    private fun appendHeader(out: StringBuilder) {
        val osName = System.getProperty("os.name").orEmpty().ifBlank { "unknown" }
        val osVersion = System.getProperty("os.version").orEmpty()
        val os = if (osVersion.isBlank()) osName else "$osName $osVersion"
        val javaVersion = System.getProperty("java.version").orEmpty().ifBlank { "unknown" }
        out.append("--- ").append(clock()).append(" ---\n")
        out.append("RingMASTER ").append(version).append('\n')
        out.append("OS: ").append(os).append(" | Java: ").append(javaVersion).append('\n')
    }

    private fun appendThrowable(
        out: StringBuilder,
        t: Throwable,
        prefix: String,
        indent: String,
        seen: MutableSet<Throwable>,
        depth: Int,
        limit: Int,
    ): Boolean {
        if (out.length >= limit || depth > MAX_CAUSE_DEPTH) return true
        if (!seen.add(t)) {
            return appendLimited(out, "$indent$prefix[CIRCULAR REFERENCE: ${safeHeader(t)}]\n", limit)
        }
        if (appendLimited(out, "$indent$prefix${safeHeader(t)}\n", limit)) return true
        val frames = runCatching { t.stackTrace }.getOrNull().orEmpty()
        for (frame in frames) {
            val line = runCatching { frame.toString() }.getOrDefault("<frame unavailable>")
            if (appendLimited(out, "$indent\tat $line\n", limit)) return true
        }
        val suppressed = runCatching { t.suppressed }.getOrNull().orEmpty()
        for (item in suppressed) {
            if (appendThrowable(out, item, "Suppressed: ", "$indent\t", seen, depth + 1, limit)) return true
        }
        val cause = runCatching { t.cause }.getOrNull()
        if (cause != null && cause !== t) {
            if (appendThrowable(out, cause, "Caused by: ", indent, seen, depth + 1, limit)) return true
        }
        return false
    }

    private fun appendLimited(out: StringBuilder, text: String, limit: Int): Boolean {
        val room = limit - out.length
        if (room <= 0) return true
        if (text.length <= room) {
            out.append(text)
            return false
        }
        out.append(text, 0, room)
        return true
    }

    private fun finalizeEntry(raw: String, alreadyCut: Boolean): String {
        val redacted = Redact.text(raw)
        val ended = when {
            redacted.endsWith("\n\n") -> redacted
            redacted.endsWith('\n') -> "$redacted\n"
            else -> "$redacted\n\n"
        }
        if (!alreadyCut && ended.length <= MAX_ENTRY_CHARS) return ended
        val keep = (MAX_ENTRY_CHARS - CUT_NOTICE.length).coerceAtLeast(0)
        var end = keep.coerceAtMost(redacted.length)
        if (end > 0 && end < redacted.length && Character.isHighSurrogate(redacted[end - 1])) end--
        return redacted.substring(0, end) + CUT_NOTICE
    }

    private fun safeHeader(t: Throwable): String {
        val text = runCatching { t.toString() }.getOrNull()
        if (text != null) return text
        val name = runCatching { t.javaClass.name }.getOrDefault("Throwable")
        val message = runCatching { t.message }.getOrNull()
        return if (message != null) "$name: $message" else "$name: <message unavailable>"
    }

    private fun failureKey(error: Throwable): FailureKey {
        val type = runCatching { error.javaClass.name }.getOrDefault("Throwable")
        val topFrame = runCatching { error.stackTrace.firstOrNull()?.toString() }.getOrNull()
        return FailureKey(type, topFrame)
    }

    private data class FailureKey(val type: String, val topFrame: String?)
    private data class Marker(val started: Instant, val processStart: Instant?, val version: String)

    internal companion object {
        const val LOG_NAME = "crash.log"
        const val OLD_LOG_NAME = "crash.old.log"
        const val MAX_ENTRY_CHARS = 32_000
        const val MAX_LOG_BYTES = 256L * 1024L
        const val MAX_MARKER_BYTES = 4 * 1024
        const val MAX_SAME_FAILURE = 3
        private const val MARKER_PREFIX = "running-"
        private const val MARKER_SUFFIX = ".marker"
        private const val UNKNOWN_START = "unknown"
        private const val MAX_VERSION_CHARS = 200
        private const val MAX_CAUSE_DEPTH = 32
        private const val MAX_TRACKED_FAILURES = 1024
        private const val RAW_CAPTURE_LIMIT = MAX_ENTRY_CHARS + 4096
        private const val CUT_NOTICE = "\n... [entry cut at 32,000 characters]\n\n"
        private val START_TOLERANCE: Duration = Duration.ofSeconds(2)

        fun isMarkerFileName(name: String): Boolean =
            name.startsWith(MARKER_PREFIX) && name.endsWith(MARKER_SUFFIX) &&
                name.length > MARKER_PREFIX.length + MARKER_SUFFIX.length
    }
}
