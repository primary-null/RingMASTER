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
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val AI_SHARING_FILE = "ai-sharing.json"

/** Current sharing state for one saved connection on the setup screen. */
sealed interface AiConnectionStatus {
    data object NotShared : AiConnectionStatus
    data object Shared : AiConnectionStatus
    data class NeedsAttention(val reason: String) : AiConnectionStatus
    data class CannotShare(val reason: String) : AiConnectionStatus
}

data class AiConnectionRow(
    val profile: ConnectionProfile,
    val status: AiConnectionStatus,
    val hidden: Set<AiHiddenItem> = emptySet(),
    val canEditHidden: Boolean = status is AiConnectionStatus.Shared,
)

data class AiSharingSnapshot(
    val enabled: Boolean = false,
    val vaultStatus: VaultStatus = VaultStatus.Unavailable("Checking the password safe."),
    val vaultName: String = "",
    val storeBlockedReason: String? = null,
    val connections: List<AiConnectionRow> = emptyList(),
)

/** Outcome of trying to share a saved connection with a candidate AI token. */
sealed interface AiShareOutcome {
    val allowed: Boolean get() = this is Shared
    val message: String

    data object Shared : AiShareOutcome {
        override val message: String = AI_SHARE_SUCCESS
    }

    data class Refused(override val message: String) : AiShareOutcome
}

enum class AiOpenRefusal {
    SharingOff,
    NotShared,
    ProfileChanged,
    VaultUnavailable,
    TokenMissing,
    CertificateProblem,
    TokenNotReadOnly,
    ServerUnreachable,
}

/** Outcome of opening a fresh AI connection for one saved profile. */
sealed interface AiOpenOutcome {
    data class Ready(val connection: Connection) : AiOpenOutcome
    data class Refused(val reason: AiOpenRefusal, val message: String) : AiOpenOutcome
}

/** One shared connection as seen by MCP `connections`. */
data class AiSharedConnectionInfo(
    val profileId: String,
    val label: String,
    val kind: String,
    val needsAttention: Boolean,
)

/** Outcome of listing currently shared connections for MCP `connections`. */
sealed interface AiSharedListOutcome {
    data object SharingOff : AiSharedListOutcome
    data class Shared(val connections: List<AiSharedConnectionInfo>) : AiSharedListOutcome
}

/** Pre-call lookup for one MCP `connection` argument without touching the network or vault. */
data class AiCallLookup(
    val sharingEnabled: Boolean,
    val sharedKind: String?,
    val knownProfileId: String?,
    val knownLabel: String?,
)

private const val MAX_TOKEN_ID_LENGTH = 256

/**
 * Non-secret facts approved for sharing one saved connection with local AI apps.
 * The AI token secret is never stored here; it lives only in the OS password safe.
 */
data class SharedConnection(
    val profileId: String,
    val aiTokenId: String,
    val kind: String,
    val origin: String,
    val sha256Pin: String?,
    val profileTokenId: String,
    /** Set once the connection changed after approval. Changing it back does not restore sharing; only sharing again does. */
    val needsApproval: Boolean = false,
    val hidden: Set<AiHiddenItem> = emptySet(),
) {
    init {
        require(canonicalSharingProfileId(profileId) == profileId) { "The profile identity is invalid." }
        require(isValidAiTokenId(aiTokenId)) { "Use an API token ID in user@realm!token form." }
        require(kind == DIRECT_PVE_KIND || kind == PDM_KIND) { "Only a direct Proxmox VE or PDM profile can be shared." }
        require(origin == serverOrigin(origin).toString()) { "Use an HTTPS server address, including its port." }
        require(sha256Pin == null || sha256Pin.matches(sha256PinPattern)) {
            "Use a 64-digit SHA-256 certificate fingerprint."
        }
        require(isValidAiTokenId(profileTokenId)) { "Only API token profiles can be shared." }
        require(aiTokenId != profileTokenId) { "Use a separate API token for AI apps." }
        require(validAiHiddenItems(hidden, kind)) { "The hidden items are invalid." }
    }
}

/** App-wide AI sharing switch and approved connections. Non-secret only. */
data class AiSharingDocument(
    val enabled: Boolean = false,
    val connections: List<SharedConnection> = emptyList(),
) {
    init {
        require(connections.map { it.profileId }.distinct().size == connections.size) {
            "Shared connections contain a duplicate profile."
        }
    }
}

internal fun isValidAiTokenId(value: String): Boolean =
    value.isNotEmpty() &&
        value == value.trim() &&
        value.length <= MAX_TOKEN_ID_LENGTH &&
        value.none { it.isISOControl() } &&
        value.matches(tokenIdPattern)

private fun canonicalSharingProfileId(id: String): String = try {
    UUID.fromString(id).toString()
} catch (failure: IllegalArgumentException) {
    throw IllegalArgumentException("The profile identity is invalid.")
}

/**
 * `ai-sharing.json` beside `profiles.json`: the app-wide AI sharing switch and non-secret facts for each shared
 * connection. Written atomically and owner-only. A missing, corrupt, oversized, symlinked or newer-version file means
 * nothing is shared; bad or newer files are left untouched and block saving until resolved.
 */
class AiSharingStore(val file: Path? = defaultFile()) {
    private var memory: AiSharingDocument = AiSharingDocument()
    @Volatile var blockedReason: String? = null
        private set

    @Synchronized fun load(): AiSharingDocument {
        val path = file ?: return memory
        blockedReason = null
        val parent = path.parent
        if (parent != null && Files.isSymbolicLink(parent)) return block(LINK_REASON)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return AiSharingDocument()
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
        } catch (failure: kotlinx.serialization.SerializationException) {
            return block(UNREADABLE_REASON)
        } ?: return block(UNREADABLE_REASON)

        val versionElement = root["version"] as? JsonPrimitive ?: return block(UNREADABLE_REASON)
        val version = if (versionElement.isString) null else versionElement.intOrNull
        if (version == null) return block(UNREADABLE_REASON)
        if (version > VERSION) return block(NEWER_REASON)
        if (version != VERSION) return block(UNREADABLE_REASON)

        if (root.keys != documentKeys) return block(UNREADABLE_REASON)
        val enabledPrimitive = root["enabled"] as? JsonPrimitive ?: return block(UNREADABLE_REASON)
        val enabled = if (enabledPrimitive.isString) null else enabledPrimitive.booleanOrNull
        if (enabled == null) return block(UNREADABLE_REASON)

        val rawList = root["connections"] as? JsonArray ?: return block(UNREADABLE_REASON)
        val connections = rawList.map { item ->
            decodeConnection(item as? JsonObject) ?: return block(UNREADABLE_REASON)
        }
        return try {
            AiSharingDocument(enabled = enabled, connections = connections)
        } catch (failure: IllegalArgumentException) {
            block(UNREADABLE_REASON)
        }
    }

    /** Reads, changes and saves as one step, so two changes at the same moment cannot undo each other. */
    @Synchronized fun update(change: (AiSharingDocument) -> AiSharingDocument): AiSharingDocument {
        val next = change(load())
        save(next)
        return next
    }

    /** Last resort when turning sharing off cannot be saved: without the file nothing is shared. */
    @Synchronized fun withdrawAll(): Boolean {
        if (blockedReason != null) return false
        val path = file ?: run {
            memory = AiSharingDocument()
            return true
        }
        return try {
            Files.deleteIfExists(path)
            true
        } catch (failure: IOException) {
            false
        } catch (failure: SecurityException) {
            false
        }
    }

    @Synchronized fun save(document: AiSharingDocument) {
        blockedReason?.let { throw IllegalStateException(it) }
        val path = file ?: run {
            memory = document.copy(connections = document.connections.toList())
            return
        }
        val directory = path.parent ?: throw IllegalStateException("$AI_SHARING_FILE has no folder.")
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(path)) {
            throw IllegalStateException(LINK_REASON)
        }
        val payload = encode(document)
        val encodedBytes = payload.toByteArray(Charsets.UTF_8)
        if (encodedBytes.size > MAX_BYTES) {
            throw IllegalStateException("AI sharing settings are too large to save.")
        }
        var temporary: Path? = null
        try {
            createOwnerOnlyDirectories(directory)
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(path)) {
                throw IllegalStateException(LINK_REASON)
            }
            val temp = Files.createTempFile(directory, ".ai-sharing-", ".tmp")
            temporary = temp
            if (Files.isSymbolicLink(temp)) {
                throw IllegalStateException("AI sharing settings could not be saved safely.")
            }
            writeOwnerOnlyText(temp, payload)
            FileChannel.open(temp, StandardOpenOption.WRITE).use { it.force(true) }
            if (Files.isSymbolicLink(path)) {
                throw IllegalStateException(LINK_REASON)
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            temporary = null
        } catch (failure: AtomicMoveNotSupportedException) {
            throw IllegalStateException("AI sharing settings could not be saved safely.")
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun block(reason: String): AiSharingDocument {
        blockedReason = reason
        return AiSharingDocument()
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

    private fun decodeConnection(obj: JsonObject?): SharedConnection? {
        obj ?: return null
        if (!allowedConnectionKeys.containsAll(obj.keys)) return null
        if (!obj.keys.containsAll(requiredConnectionKeys)) return null
        fun requiredString(key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val pin = if ("sha256Pin" in obj) {
            (obj["sha256Pin"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        } else {
            null
        }
        val needsApproval = if ("needsApproval" in obj) {
            (obj["needsApproval"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: return null
        } else {
            false
        }
        return try {
            SharedConnection(
                profileId = requiredString("profileId") ?: return null,
                aiTokenId = requiredString("aiTokenId") ?: return null,
                kind = requiredString("kind") ?: return null,
                origin = requiredString("origin") ?: return null,
                sha256Pin = pin,
                profileTokenId = requiredString("profileTokenId") ?: return null,
                needsApproval = needsApproval,
                hidden = decodeAiHiddenItems(obj["hidden"]) ?: return null,
            )
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val VERSION = 1
        const val MAX_BYTES = 256 * 1024
        internal const val LINK_REASON = "$AI_SHARING_FILE is a link to another file and is left untouched."
        internal const val UNREADABLE_REASON = "$AI_SHARING_FILE could not be read and is left untouched."
        internal const val NEWER_REASON = "$AI_SHARING_FILE was written by a newer RingMASTER and is left untouched."

        private val documentKeys = setOf("version", "enabled", "connections")
        private val requiredConnectionKeys = setOf("profileId", "aiTokenId", "kind", "origin", "profileTokenId")
        private val allowedConnectionKeys = requiredConnectionKeys + setOf("sha256Pin", "needsApproval", "hidden")

        fun defaultFile(
            env: Map<String, String> = System.getenv(),
            home: Path = Path.of(System.getProperty("user.home")),
        ): Path = profileFile(env, home).resolveSibling(AI_SHARING_FILE)

        fun inDirectory(dir: Path): Path = dir.resolve(AI_SHARING_FILE)

        fun isEnabledIn(dir: Path): Boolean = AiSharingStore(inDirectory(dir)).load().enabled

        internal fun encode(document: AiSharingDocument): String = buildJsonObject {
            put("version", VERSION)
            put("enabled", document.enabled)
            put("connections", buildJsonArray {
                document.connections.sortedBy { it.profileId }.forEach { entry ->
                    add(buildJsonObject {
                        put("profileId", entry.profileId)
                        put("aiTokenId", entry.aiTokenId)
                        put("kind", entry.kind)
                        put("origin", entry.origin)
                        if (entry.sha256Pin != null) put("sha256Pin", entry.sha256Pin)
                        put("profileTokenId", entry.profileTokenId)
                        if (entry.needsApproval) put("needsApproval", true)
                        if (entry.hidden.isNotEmpty()) put("hidden", encodeAiHiddenItems(entry.hidden))
                    })
                }
            })
        }.toString() + "\n"
    }
}

/**
 * The OS password safe for AI sharing tokens: the `mcp-ai:<profile id>` namespace, which never collides with a user's
 * login secret (`<profile id>`) or a linked service (`service:<link id>`). There is no file fallback.
 */
class AiTokenVault(private val inner: SecretVault) {
    val name: String get() = inner.name

    fun status(): VaultStatus = try {
        inner.status()
    } catch (failure: VaultException) {
        VaultStatus.Unavailable(failure.message ?: UNAVAILABLE_REASON)
    } catch (failure: UnsatisfiedLinkError) {
        VaultStatus.Unavailable(LOAD_FAILED_REASON)
    } catch (failure: NoClassDefFoundError) {
        VaultStatus.Unavailable(LOAD_FAILED_REASON)
    } catch (failure: RuntimeException) {
        VaultStatus.Unavailable(UNAVAILABLE_REASON)
    }

    fun key(profileId: String): String = "$KEY_PREFIX$profileId"

    fun store(profile: ConnectionProfile, aiTokenId: String, secret: CharArray) {
        inner.store(key(profile.id), aiTokenId, "RingMASTER AI \u00b7 ${profile.displayName}", secret)
    }

    fun read(profileId: String): CharArray? = inner.read(key(profileId))

    fun forget(profileId: String) = inner.forget(key(profileId))

    companion object {
        const val KEY_PREFIX = "mcp-ai:"
        private const val UNAVAILABLE_REASON = "The password safe could not be used."
        private const val LOAD_FAILED_REASON = "The password safe could not be loaded."
    }
}
