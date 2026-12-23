package local.ringleader.core

import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal const val AI_OFF_WITHDRAWN =
    "AI sharing is off. The setting could not be saved, so RingMASTER removed every sharing choice. Share connections again when you need them."
internal const val AI_OFF_WHILE_TURNING_ON = "AI sharing was turned off again before it finished turning on."
internal const val AI_OFF_NOT_SAVED =
    "AI sharing is off for now, but that could not be saved. It may come back on after a restart. Check the disk, then try again."

/**
 * Stops AI sharing for [profileId] (or all connections when [profileId] is null) in `ai-sharing.json` beside
 * [profilesFile], and forwards to [live] when a live [AiSharingService] is active. Returns true when an AI token
 * entry may exist in the password safe and should be forgotten.
 */
internal fun revokeAiSharingStore(profilesFile: Path, profileId: String?, live: AiSharingService?): Boolean {
    if (live != null) return live.revokeLocal(profileId)
    val sharingFile = profilesFile.resolveSibling(AI_SHARING_FILE)
    if (!Files.exists(sharingFile, LinkOption.NOFOLLOW_LINKS)) return false
    val store = AiSharingStore(sharingFile)
    val current = store.load()
    if (store.blockedReason != null) return true
    val next = if (profileId == null) {
        AiSharingDocument(enabled = false, connections = emptyList())
    } else {
        if (current.connections.none { it.profileId == profileId }) return false
        current.copy(connections = current.connections.filterNot { it.profileId == profileId })
    }
    if (runCatching { store.save(next) }.isFailure) store.withdrawAll()
    return true
}

/** Removes the AI token for [profileId] from [vault], leaving the user's login secret untouched. */
internal fun forgetAiTokenFromVault(vault: SecretVault, profileId: String) {
    runCatching { AiTokenVault(vault).forget(profileId) }
}

/** Stops AI sharing immediately and schedules deletion of its AI token on [scope] when one was shared. */
internal fun revokeAiSharingAsync(
    profilesFile: Path,
    profileId: String,
    live: AiSharingService?,
    vault: SecretVault,
    scope: CoroutineScope,
) {
    if (revokeAiSharingStore(profilesFile, profileId, live)) {
        scope.launch { forgetAiTokenFromVault(vault, profileId) }
    }
}

/** Lets an already checked token be recognised without keeping its secret. */
internal fun aiSecretDigest(chars: CharArray): List<Byte> {
    val byteBuffer = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
    val bytes = ByteArray(byteBuffer.remaining())
    byteBuffer.get(bytes)
    if (byteBuffer.hasArray()) byteBuffer.array().fill(0)
    return try {
        MessageDigest.getInstance("SHA-256").digest(bytes).toList()
    } finally {
        bytes.fill(0)
    }
}
