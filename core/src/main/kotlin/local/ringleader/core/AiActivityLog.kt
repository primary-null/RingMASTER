package local.ringleader.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val AI_ACTIVITY_FILE = "ai-activity.json"
const val AI_ACTIVITY_MAX_ENTRIES = 200
const val AI_UNKNOWN_CLIENT_NAME = "Unknown app"

private val aiActivityAllowedTools = setOf(
    "connections",
    "nodes",
    "guests",
    "node_status",
    "guest_status",
    "storage",
    "tasks",
    "task_log",
    "backup_health",
)

/** Fixed set of AI tool call outcomes stored in `ai-activity.json` and shown in Settings > AI apps. */
enum class AiActivityOutcome(val code: String, val label: String) {
    Allowed("allowed", "Allowed"),
    Refused("refused", "Refused"),
    NotFound("not_found", "Not found"),
    CertificateProblem("certificate_problem", "Certificate problem"),
    Unreachable("unreachable", "Server unreachable"),
    TimedOut("timed_out", "Timed out"),
    Failed("failed", "Failed"),
    Cancelled("cancelled", "Cancelled");

    companion object {
        fun fromCode(code: String): AiActivityOutcome? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One recorded AI tool call. Never holds arguments, results, secrets, token IDs, or server addresses.
 * [clientName] is what the connecting AI app claimed and must be shown as unverified.
 */
data class AiActivityEntry(
    val time: Instant,
    val clientName: String,
    val tool: String,
    val connectionId: String?,
    val connectionLabel: String?,
    val outcome: AiActivityOutcome,
) {
    init {
        require(tool in aiActivityAllowedTools) { "Unknown AI tool name." }
        require(clientName.isNotBlank() && clientName.fitsName()) { "Invalid client name." }
        require(connectionId == null || canonicalActivityProfileId(connectionId) == connectionId) {
            "Invalid connection ID."
        }
        require(connectionLabel == null || (connectionLabel.isNotBlank() && connectionLabel.fitsName())) {
            "Invalid connection label."
        }
    }
}

/** UI state for the Activity section in Settings > AI apps. Entries are newest first. */
data class AiActivitySnapshot(
    val entries: List<AiActivityEntry> = emptyList(),
    val writeProblem: String? = null,
)

/** True for AI sharing and activity files (and their temp files), which must never enter configuration backups. */
fun isAiLocalConfigFile(name: String): Boolean =
    name == AI_SHARING_FILE ||
        name == AI_ACTIVITY_FILE ||
        (name.startsWith(".ai-sharing-") && name.endsWith(".tmp")) ||
        (name.startsWith(".ai-activity-") && name.endsWith(".tmp"))

// Counted like sanitizeAiServerText: one emoji is one character, though it takes two Kotlin chars.
private fun String.fitsName() = codePointCount(0, length) <= AI_NAME_MAX_LENGTH

private fun canonicalActivityProfileId(id: String): String? = try {
    UUID.fromString(id).toString()
} catch (failure: IllegalArgumentException) {
    null
}

/**
 * `ai-activity.json` beside `profiles.json`: newest 200 authenticated AI tool calls, written atomically and
 * owner-only. Corrupt, oversized, symlinked, or newer-version files are left untouched and block saving.
 */
class AiActivityStore(val file: Path? = defaultFile()) {
    private var memory: List<AiActivityEntry> = emptyList()
    @Volatile var blockedReason: String? = null
        private set
    internal var onWriteAttempt: (() -> Unit)? = null

    @Synchronized fun load(): List<AiActivityEntry> {
        val path = file ?: return memory
        blockedReason = null
        val parent = path.parent
        if (parent != null && Files.isSymbolicLink(parent)) return block(LINK_REASON)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (Files.isSymbolicLink(path)) return block(LINK_REASON)
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return block(UNREADABLE_REASON)
        val bytes = try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        } catch (failure: IOException) {
            return block(UNREADABLE_REASON)
        } catch (failure: SecurityException) {
            return block(UNREADABLE_REASON)
        }
        if (bytes.size > MAX_BYTES) return block(UNREADABLE_REASON)
        val text = decodeUtf8(bytes) ?: return block(UNREADABLE_REASON)
        try {
            rejectDuplicateKeys(text)
        } catch (failure: ProfileStoreException) {
            return block(UNREADABLE_REASON)
        }
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: IllegalArgumentException) {
            return block(UNREADABLE_REASON)
        } catch (failure: SerializationException) {
            return block(UNREADABLE_REASON)
        } ?: return block(UNREADABLE_REASON)

        val versionElement = root["version"] as? JsonPrimitive ?: return block(UNREADABLE_REASON)
        val version = if (versionElement.isString) null else versionElement.intOrNull
        if (version == null) return block(UNREADABLE_REASON)
        if (version > VERSION) return block(NEWER_REASON)
        if (version != VERSION) return block(UNREADABLE_REASON)
        if (root.keys != documentKeys) return block(UNREADABLE_REASON)

        val rawList = root["entries"] as? JsonArray ?: return block(UNREADABLE_REASON)
        if (rawList.size > AI_ACTIVITY_MAX_ENTRIES) return block(UNREADABLE_REASON)
        return rawList.map { item ->
            decodeEntry(item as? JsonObject) ?: return block(UNREADABLE_REASON)
        }
    }

    @Synchronized fun save(entries: List<AiActivityEntry>) {
        onWriteAttempt?.invoke()
        blockedReason?.let { throw IllegalStateException(it) }
        val bounded = entries.take(AI_ACTIVITY_MAX_ENTRIES)
        val path = file ?: run {
            memory = bounded.toList()
            return
        }
        val directory = path.parent ?: throw IllegalStateException("$AI_ACTIVITY_FILE has no folder.")
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(path)) {
            throw IllegalStateException(LINK_REASON)
        }
        val payload = encode(bounded)
        val encodedBytes = payload.toByteArray(Charsets.UTF_8)
        if (encodedBytes.size > MAX_BYTES) {
            throw IllegalStateException("AI activity log is too large to save.")
        }
        var temporary: Path? = null
        try {
            createOwnerOnlyDirectories(directory)
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(path)) {
                throw IllegalStateException(LINK_REASON)
            }
            val temp = Files.createTempFile(directory, ".ai-activity-", ".tmp")
            temporary = temp
            if (Files.isSymbolicLink(temp)) {
                throw IllegalStateException("AI activity log could not be saved safely.")
            }
            writeOwnerOnlyText(temp, payload)
            FileChannel.open(temp, StandardOpenOption.WRITE).use { it.force(true) }
            if (Files.isSymbolicLink(path)) {
                throw IllegalStateException(LINK_REASON)
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            temporary = null
        } catch (failure: AtomicMoveNotSupportedException) {
            throw IllegalStateException("AI activity log could not be saved safely.")
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun block(reason: String): List<AiActivityEntry> {
        blockedReason = reason
        return emptyList()
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: CharacterCodingException) {
        null
    }

    private fun decodeEntry(obj: JsonObject?): AiActivityEntry? {
        obj ?: return null
        if (!allowedEntryKeys.containsAll(obj.keys)) return null
        if (!obj.keys.containsAll(requiredEntryKeys)) return null
        fun requiredString(key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val timeText = requiredString("time") ?: return null
        val time = try {
            Instant.parse(timeText)
        } catch (failure: DateTimeParseException) {
            return null
        }
        val rawClient = requiredString("client") ?: return null
        val cleanedClient = sanitizeAiServerText(rawClient, AI_NAME_MAX_LENGTH) ?: return null
        if (cleanedClient != rawClient) return null
        val tool = requiredString("tool")?.takeIf { it in aiActivityAllowedTools } ?: return null
        val outcome = requiredString("outcome")?.let(AiActivityOutcome::fromCode) ?: return null
        val connectionId = if ("connectionId" in obj) {
            val raw = requiredString("connectionId") ?: return null
            canonicalActivityProfileId(raw)?.takeIf { it == raw } ?: return null
        } else {
            null
        }
        val connectionLabel = if ("connectionLabel" in obj) {
            val raw = requiredString("connectionLabel") ?: return null
            sanitizeAiServerText(raw, AI_NAME_MAX_LENGTH)?.takeIf { it == raw } ?: return null
        } else {
            null
        }
        return try {
            AiActivityEntry(time, cleanedClient, tool, connectionId, connectionLabel, outcome)
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val VERSION = 1
        const val MAX_BYTES = 256 * 1024
        internal const val LINK_REASON = "$AI_ACTIVITY_FILE is a link to another file and is left untouched."
        internal const val UNREADABLE_REASON = "$AI_ACTIVITY_FILE could not be read and is left untouched."
        internal const val NEWER_REASON = "$AI_ACTIVITY_FILE was written by a newer RingMASTER and is left untouched."

        private val documentKeys = setOf("version", "entries")
        private val requiredEntryKeys = setOf("time", "client", "tool", "outcome")
        private val allowedEntryKeys = requiredEntryKeys + setOf("connectionId", "connectionLabel")

        fun defaultFile(
            env: Map<String, String> = System.getenv(),
            home: Path = Path.of(System.getProperty("user.home")),
        ): Path = profileFile(env, home).resolveSibling(AI_ACTIVITY_FILE)

        fun inDirectory(dir: Path): Path = dir.resolve(AI_ACTIVITY_FILE)

        internal fun encode(entries: List<AiActivityEntry>): String = buildJsonObject {
            put("version", VERSION)
            put("entries", buildJsonArray {
                entries.take(AI_ACTIVITY_MAX_ENTRIES).forEach { entry ->
                    add(buildJsonObject {
                        put("time", entry.time.toString())
                        put("client", entry.clientName)
                        put("tool", entry.tool)
                        entry.connectionId?.let { put("connectionId", it) }
                        entry.connectionLabel?.let { put("connectionLabel", it) }
                        put("outcome", entry.outcome.code)
                    })
                }
            })
        }.toString() + "\n"
    }
}

/**
 * Non-blocking, coalesced writer and observable state for `ai-activity.json`.
 * [record] never blocks on disk I/O and never fails a tool call; a burst of calls coalesces into one disk write.
 */
class AiActivityLog(
    private val store: AiActivityStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val coalesceMs: Long = DEFAULT_COALESCE_MS,
    private val clock: () -> Instant = Instant::now,
) {
    private val lock = Any()
    private val writeMutex = Mutex()
    private var entries: List<AiActivityEntry> = emptyList()
    private var loaded: Boolean = store.file == null
    private var dirty: Boolean = false
    private var cleared: Boolean = false
    private var closed: Boolean = false
    private var writeProblem: String? = null
    private var pendingTimer: Job? = null

    private val mutableState = MutableStateFlow(AiActivitySnapshot())
    val state: StateFlow<AiActivitySnapshot> = mutableState.asStateFlow()

    /** Loads existing entries from disk off the UI thread. Safe to call repeatedly. */
    suspend fun load() {
        writeMutex.withLock {
            ensureLoadedLocked()
        }
    }

    /**
     * Appends one authenticated call newest-first in memory and schedules a coalesced disk write.
     * Never blocks on disk I/O and never throws to fail a tool call.
     */
    fun record(
        clientName: String,
        tool: String,
        connectionId: String?,
        connectionLabel: String?,
        outcome: AiActivityOutcome,
        time: Instant = clock(),
    ) {
        if (tool !in aiActivityAllowedTools) return
        val cleanedClient = sanitizeAiServerText(clientName, AI_NAME_MAX_LENGTH) ?: AI_UNKNOWN_CLIENT_NAME
        val validId = connectionId?.let(::canonicalActivityProfileId)
        val cleanedLabel = if (validId != null) sanitizeAiServerText(connectionLabel, AI_NAME_MAX_LENGTH) else null
        val entry = AiActivityEntry(time, cleanedClient, tool, validId, cleanedLabel, outcome)
        val shouldSchedule = synchronized(lock) {
            if (closed) return
            entries = (listOf(entry) + entries).take(AI_ACTIVITY_MAX_ENTRIES)
            dirty = true
            publishLocked()
            pendingTimer?.isActive != true
        }
        if (shouldSchedule) scheduleFlush()
    }

    /** Clears all recorded entries and persists the empty log off the UI thread (unless the file is blocked). */
    suspend fun clear() {
        val timer = synchronized(lock) {
            if (closed) return
            entries = emptyList()
            dirty = true
            cleared = true
            publishLocked()
            pendingTimer.also { pendingTimer = null }
        }
        timer?.cancel()
        writeMutex.withLock {
            ensureLoadedLocked()
            flushUnderMutex()
        }
    }

    /** Flushes any pending entries to disk immediately. Safe on normal quit and in tests. */
    suspend fun flush() {
        val timer = synchronized(lock) {
            if (closed) return
            pendingTimer.also { pendingTimer = null }
        }
        timer?.cancel()
        writeMutex.withLock {
            ensureLoadedLocked()
            flushUnderMutex()
        }
    }

    /** Flushes pending entries on normal quit (bounded by [timeout]) and stops further writes. */
    fun flushAndClose(timeout: Duration = Duration.ofSeconds(2)) {
        val timer = synchronized(lock) {
            if (closed) return
            pendingTimer.also { pendingTimer = null }
        }
        timer?.cancel()
        runCatching {
            runBlocking {
                withTimeoutOrNull(timeout.toMillis().coerceAtLeast(1L)) {
                    writeMutex.withLock {
                        ensureLoadedLocked()
                        flushUnderMutex()
                        synchronized(lock) {
                            closed = true
                            dirty = false
                        }
                    }
                }
            }
        }
        synchronized(lock) {
            closed = true
            dirty = false
            pendingTimer?.cancel()
            pendingTimer = null
        }
    }

    /**
     * Stops the writer and waits for any in-flight write to finish before "Clear everything" deletes config files,
     * ensuring the writer can never recreate `ai-activity.json` afterwards.
     */
    suspend fun shutdownForClear(timeout: Duration = Duration.ofSeconds(5)): Boolean {
        val timer = synchronized(lock) {
            closed = true
            dirty = false
            entries = emptyList()
            publishLocked()
            pendingTimer.also { pendingTimer = null }
        }
        timer?.cancel()
        val drained = withTimeoutOrNull(timeout.toMillis().coerceAtLeast(1L)) {
            writeMutex.withLock { Unit }
        }
        return drained != null
    }

    private fun scheduleFlush() {
        val job = scope.launch {
            try {
                if (coalesceMs > 0L) delay(coalesceMs)
                val shouldWrite = synchronized(lock) {
                    if (pendingTimer === coroutineContext[Job]) pendingTimer = null
                    !closed && dirty
                }
                if (!shouldWrite) return@launch
                withContext(NonCancellable) {
                    writeMutex.withLock {
                        ensureLoadedLocked()
                        flushUnderMutex()
                    }
                }
                val needsAnother = synchronized(lock) { !closed && dirty && pendingTimer?.isActive != true }
                if (needsAnother) scheduleFlush()
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        }
        synchronized(lock) {
            if (closed) {
                job.cancel()
            } else if (pendingTimer?.isActive != true) {
                pendingTimer = job
            } else {
                job.cancel()
            }
        }
    }

    private suspend fun ensureLoadedLocked() {
        val shouldLoad = synchronized(lock) { !loaded && !closed }
        if (!shouldLoad) return
        val disk = withContext(io) { store.load() }
        val blocked = store.blockedReason
        synchronized(lock) {
            if (loaded || closed) return
            loaded = true
            if (blocked != null) {
                writeProblem = blocked
            } else if (!cleared && disk.isNotEmpty()) {
                entries = (entries + disk).take(AI_ACTIVITY_MAX_ENTRIES)
            }
            publishLocked()
        }
    }

    private suspend fun flushUnderMutex() {
        val snapshot = synchronized(lock) {
            if (closed || !dirty) return
            dirty = false
            entries.toList()
        }
        val problem = try {
            withContext(io) { store.save(snapshot) }
            null
        } catch (cancelled: CancellationException) {
            synchronized(lock) { if (!closed) dirty = true }
            throw cancelled
        } catch (failure: IOException) {
            SAVE_FAILED_MESSAGE
        } catch (failure: IllegalStateException) {
            failure.message ?: SAVE_FAILED_MESSAGE
        }
        synchronized(lock) {
            writeProblem = problem ?: store.blockedReason
            publishLocked()
        }
    }

    private fun publishLocked() {
        mutableState.value = AiActivitySnapshot(entries = entries, writeProblem = writeProblem)
    }

    companion object {
        const val DEFAULT_COALESCE_MS = 500L
        internal const val SAVE_FAILED_MESSAGE = "AI activity log could not be saved."
    }
}
