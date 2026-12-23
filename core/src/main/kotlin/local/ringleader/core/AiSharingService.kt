package local.ringleader.core

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val AI_SHARE_SUCCESS = "This API token has only read-only audit permissions. The connection is now shared."
const val AI_SHARING_OFF_MESSAGE = "AI sharing is off."
const val AI_PASSWORD_LOGIN_NOT_ALLOWED = "Password sign-ins cannot be shared. Use a connection with an API token."
const val AI_SAME_TOKEN_REFUSED = "Use a separate API token for AI apps, not your own sign-in token."

/**
 * Coordinates AI sharing state, OS vault storage for AI tokens, strict read-only token checks, and opening fresh
 * per-call [Connection]s. Never reads the user's login secret.
 */
class AiSharingService(
    private val store: AiSharingStore,
    vault: SecretVault,
    private val gateway: ReadOnlyTokenGateway = LiveReadOnlyTokenGateway(),
    private val profiles: () -> List<ConnectionProfile>,
    private val approvedCertificates: () -> List<ApprovedCertificate> = { emptyList() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    var onEnabledChanged: ((Boolean) -> Unit)? = null,
    var onProfileRevoked: ((String) -> Unit)? = null,
) {
    private val aiVault = AiTokenVault(vault)
    private val mutex = Mutex()
    private val epochLock = Any()
    private val profileEpochs = HashMap<String, Long>()
    private var allProfilesEpoch = 0L
    private var offCount = 0L

    /** Connections being withdrawn, or whose withdrawal could not be saved. Guarded by [epochLock] when lifted. */
    private val denied = ConcurrentHashMap.newKeySet<String>()
    private val nextEpoch = AtomicLong(1L)

    @Volatile private var document: AiSharingDocument = store.load()
    @Volatile private var sharingEnabled: Boolean = document.enabled
    @Volatile private var forcedOffInMemory: Boolean = false

    private data class VerifiedToken(val entry: SharedConnection, val secretHash: List<Byte>)
    private val verified = ConcurrentHashMap<String, VerifiedToken>()
    private val attentionByProfile = ConcurrentHashMap<String, String>()

    private val mutableState = MutableStateFlow(
        AiSharingSnapshot(
            enabled = sharingEnabled,
            vaultStatus = VaultStatus.Unavailable("Checking the password safe."),
            vaultName = aiVault.name,
            storeBlockedReason = store.blockedReason,
            connections = emptyList(),
        ),
    )
    val state: StateFlow<AiSharingSnapshot> = mutableState.asStateFlow()

    val isEnabled: Boolean get() = sharingEnabled

    /** Loads current vault status, store state, and saved connections for the setup screen. Never reads vault secrets. */
    suspend fun refresh(): AiSharingSnapshot {
        val vaultStatus = withContext(io) { aiVault.status() }
        val loadedProfiles = withContext(io) { loadProfilesSafely() }
        val approved = withContext(io) { loadApprovedSafely() }
        return mutex.withLock {
            val disk = withContext(io) { store.load() }
            document = if (forcedOffInMemory) disk.copy(enabled = false) else disk
            val effectiveEnabled = !forcedOffInMemory && store.blockedReason == null &&
                vaultStatus is VaultStatus.Available && document.enabled
            if (!effectiveEnabled && sharingEnabled) {
                sharingEnabled = false
                withContext(io) { onEnabledChanged?.invoke(false) }
            } else if (effectiveEnabled && !sharingEnabled) {
                val turnedOn = synchronized(epochLock) { !forcedOffInMemory.also { off -> if (!off) sharingEnabled = true } }
                if (turnedOn) withContext(io) { onEnabledChanged?.invoke(true) }
            }
            if (loadedProfiles != null) withdrawChanged(loadedProfiles, approved)
            val rows = buildRows(
                saved = loadedProfiles.orEmpty(),
                approved = approved,
                vaultStatus = vaultStatus,
                blockedReason = store.blockedReason,
                doc = withoutDenied(document),
            )
            val snapshot = AiSharingSnapshot(
                enabled = sharingEnabled,
                vaultStatus = vaultStatus,
                vaultName = aiVault.name,
                storeBlockedReason = store.blockedReason,
                connections = rows,
            )
            mutableState.value = snapshot
            snapshot
        }
    }

    /** Returns each saved profile with its current sharing state for the setup screen. */
    suspend fun list(): List<AiConnectionRow> = refresh().connections

    suspend fun setHiddenItems(profileId: String, items: Set<AiHiddenItem>): Result<Unit> {
        if (items.size > AI_HIDDEN_LIMIT) return Result.failure(IllegalArgumentException("Choose up to $AI_HIDDEN_LIMIT items."))
        val selected = items.toSet()
        val result = lockedToTheEnd {
            bumpEpoch(profileId)
            val epoch = currentEpoch(profileId)
            onProfileRevoked?.invoke(profileId)
            withContext(io) { store.saveHiddenItems(profileId, selected) { profileId !in denied && currentEpoch(profileId) == epoch } }
                .map { document = it; Unit }
        }
        refresh()
        return result
    }

    /**
     * Validates and checks an API token for [profile] through [ReadOnlyTokenGateway]. Stores nothing and leaves any
     * previously valid entry untouched unless the gateway returns [ReadOnlyPermissionsVerdict.ReadOnly].
     */
    suspend fun share(profile: ConnectionProfile, tokenId: String, secret: CharArray): AiShareOutcome {
        val secretCopy = secret.copyOf()
        try {
            if (profile.kind != DIRECT_PVE_KIND && profile.kind != PDM_KIND) {
                return AiShareOutcome.Refused("Only direct Proxmox VE and PDM connections can be shared.")
            }
            if (profile.passwordLogin) {
                return AiShareOutcome.Refused(AI_PASSWORD_LOGIN_NOT_ALLOWED)
            }
            store.blockedReason?.let { return AiShareOutcome.Refused(it) }

            val cleanedTokenId = tokenId.trim()
            if (cleanedTokenId.isEmpty()) {
                return AiShareOutcome.Refused("Enter an API token ID in user@realm!token form.")
            }
            if ('!' !in cleanedTokenId) {
                return AiShareOutcome.Refused(TOKEN_CHECK_PASSWORD_NOT_ALLOWED)
            }
            if (!isValidAiTokenId(cleanedTokenId)) {
                return AiShareOutcome.Refused("Use an API token ID in user@realm!token form.")
            }
            if (cleanedTokenId == profile.tokenId) {
                return AiShareOutcome.Refused(AI_SAME_TOKEN_REFUSED)
            }
            if (secretCopy.isEmpty() || secretCopy.all { it.isWhitespace() } || secretCopy.any { it == '\r' || it == '\n' }) {
                return AiShareOutcome.Refused("Enter the API token secret.")
            }

            val vaultStatus = withContext(io) { aiVault.status() }
            if (vaultStatus is VaultStatus.Unavailable) {
                return AiShareOutcome.Refused("AI sharing requires a password safe. ${vaultStatus.reason}")
            }

            val savedProfiles = withContext(io) { loadProfilesSafely() }
                ?: return AiShareOutcome.Refused("Saved connections could not be read.")
            val currentProfile = savedProfiles.find { it.id == profile.id }
                ?: return AiShareOutcome.Refused("This saved connection no longer exists.")
            if (!currentProfile.definesSameConnection(profile)) {
                return AiShareOutcome.Refused("This saved connection changed. Open AI apps again and retry.")
            }
            val approved = withContext(io) { loadApprovedSafely() }
            val resolvedPin = resolvePinForSharing(currentProfile, approved, savedProfiles)
            if (resolvedPin.error != null) {
                return AiShareOutcome.Refused(resolvedPin.error)
            }

            val startEpoch = currentEpoch(currentProfile.id)
            val checkConnection = try {
                Connection(
                    address = currentProfile.origin,
                    tokenId = cleanedTokenId,
                    secret = secretCopy.concatToString(),
                    fingerprint = resolvedPin.pin.orEmpty(),
                    kind = currentProfile.kind,
                    knownSpki = resolvedPin.spki,
                )
            } catch (failure: IllegalArgumentException) {
                return AiShareOutcome.Refused(TOKEN_CHECK_INVALID_SETTINGS)
            }

            val verdict = try {
                gateway.check(checkConnection)
            } finally {
                checkConnection.close()
            }
            if (verdict !is ReadOnlyPermissionsVerdict.ReadOnly) {
                return AiShareOutcome.Refused(readOnlyTokenMessage(verdict))
            }

            val digest = aiSecretDigest(secretCopy)
            val commitError = lockedToTheEnd {
                withContext(io) { store.load() }
                store.blockedReason?.let { return@lockedToTheEnd it }
                if (currentEpoch(currentProfile.id) != startEpoch) {
                    return@lockedToTheEnd "This saved connection changed while checking the token. Nothing was stored."
                }
                val latestProfiles = withContext(io) { loadProfilesSafely() }
                    ?: return@lockedToTheEnd "Saved connections could not be read."
                val latestProfile = latestProfiles.find { it.id == currentProfile.id }
                if (latestProfile == null || !latestProfile.definesSameConnection(currentProfile)) {
                    return@lockedToTheEnd "This saved connection changed while checking the token. Nothing was stored."
                }
                val latestApproved = withContext(io) { loadApprovedSafely() }
                val latestPin = resolvePinForSharing(latestProfile, latestApproved, latestProfiles)
                if (latestPin.error != null) return@lockedToTheEnd latestPin.error
                if (latestPin.pin != resolvedPin.pin) {
                    return@lockedToTheEnd "This connection's certificate pin changed while checking the token. Nothing was stored."
                }
                val currentVault = withContext(io) { aiVault.status() }
                if (currentVault is VaultStatus.Unavailable) {
                    return@lockedToTheEnd "AI sharing requires a password safe. ${currentVault.reason}"
                }

                val entry = SharedConnection(
                    profileId = latestProfile.id,
                    aiTokenId = cleanedTokenId,
                    kind = latestProfile.kind,
                    origin = latestProfile.origin,
                    sha256Pin = latestPin.pin,
                    profileTokenId = latestProfile.tokenId,
                )
                try {
                    withContext(io) { aiVault.store(latestProfile, cleanedTokenId, secretCopy) }
                } catch (failure: VaultException) {
                    return@lockedToTheEnd failure.message ?: "The AI token could not be saved in the password safe."
                } catch (failure: RuntimeException) {
                    return@lockedToTheEnd "The AI token could not be saved in the password safe."
                }

                suspend fun dropUnsavedToken() { // An older approval would otherwise start using the new token.
                    verified.remove(latestProfile.id)
                    runCatching { withContext(io) { aiVault.forget(latestProfile.id) } }
                }
                try {
                    document = withContext(io) {
                        store.update { disk ->
                            check(currentEpoch(latestProfile.id) == startEpoch) {
                                "This saved connection changed while checking the token. Nothing was stored."
                            }
                            disk.copy(
                                enabled = disk.enabled && !forcedOffInMemory,
                                connections = disk.connections.filterNot { it.profileId == latestProfile.id } +
                                    entry.copy(hidden = disk.connections.find {
                                        it.profileId == entry.profileId && it.kind == entry.kind && !it.needsApproval
                                    }?.hidden.orEmpty()),
                            )
                        }
                    }
                } catch (failure: IOException) {
                    dropUnsavedToken()
                    return@lockedToTheEnd "The sharing settings could not be saved. Share this connection again."
                } catch (failure: IllegalStateException) {
                    dropUnsavedToken()
                    return@lockedToTheEnd failure.message ?: "AI sharing settings could not be saved."
                }

                verified[latestProfile.id] = VerifiedToken(entry, digest)
                attentionByProfile.remove(latestProfile.id)
                synchronized(epochLock) {
                    if (currentEpoch(latestProfile.id) == startEpoch) denied.remove(latestProfile.id)
                }
                null
            }
            if (commitError != null) return AiShareOutcome.Refused(commitError)
            refresh()
            return AiShareOutcome.Shared
        } finally {
            secretCopy.fill('\u0000')
        }
    }

    /** Stops sharing [profileId], removes its entry from the store, and deletes its AI token from the password safe. */
    suspend fun stopSharing(profileId: String): Result<Unit> {
        deny(profileId)
        verified.remove(profileId)
        attentionByProfile.remove(profileId)
        onProfileRevoked?.invoke(profileId)
        val failure = lockedToTheEnd {
            val tokenRemoved = try {
                withContext(io) { aiVault.forget(profileId) }
                true
            } catch (error: VaultException) {
                false
            } catch (error: RuntimeException) {
                false
            }
            val saved = saveOff(withdrawOnFailure = !tokenRemoved) { disk -> disk.without(profileId) }
            when {
                saved == OffSave.Saved && tokenRemoved -> null
                saved == OffSave.Saved ->
                    "Sharing stopped, but the AI token could not be removed from the password safe. Delete that token in Proxmox."
                tokenRemoved -> "The AI token was removed, so AI apps cannot use this connection, but the setting could not be saved."
                saved == OffSave.Withdrawn -> AI_OFF_WITHDRAWN
                else -> AI_OFF_NOT_SAVED
            }?.let(::IllegalStateException)
        }
        refresh()
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    /** Turns the app-wide AI sharing switch on or off. Turning off takes effect immediately in memory. */
    suspend fun setEnabled(on: Boolean): Result<Unit> {
        if (!on) {
            forceOff()
            mutableState.update { it.copy(enabled = false) }
            // Ends open sessions before waiting for anything else, such as a slow password safe.
            val saveError = withContext(NonCancellable) {
                withContext(io) { onEnabledChanged?.invoke(false) }
                val result = lockedToTheEnd {
                    saveOff(withdrawOnFailure = true) { it.copy(enabled = false) }
                        .also { if (it != OffSave.Failed) forcedOffInMemory = false }
                }
                when (result) {
                    OffSave.Saved -> null
                    OffSave.Withdrawn -> IllegalStateException(AI_OFF_WITHDRAWN)
                    OffSave.Failed -> IllegalStateException(AI_OFF_NOT_SAVED)
                }
            }
            refresh()
            return if (saveError == null) Result.success(Unit) else Result.failure(saveError)
        }

        val offBefore = synchronized(epochLock) { offCount }
        val vaultStatus = withContext(io) { aiVault.status() }
        if (vaultStatus is VaultStatus.Unavailable) {
            return Result.failure(IllegalStateException("AI sharing requires a password safe. ${vaultStatus.reason}"))
        }
        val enableError = lockedToTheEnd {
            try {
                document = withContext(io) {
                    store.update { disk ->
                        check(synchronized(epochLock) { offCount } == offBefore) { AI_OFF_WHILE_TURNING_ON }
                        disk.copy(enabled = true)
                    }
                }
            } catch (error: IOException) {
                return@lockedToTheEnd IllegalStateException("AI sharing settings could not be saved.")
            } catch (error: IllegalStateException) {
                return@lockedToTheEnd error
            }
            val stillWanted = synchronized(epochLock) {
                (offCount == offBefore).also { wanted ->
                    if (wanted) {
                        forcedOffInMemory = false
                        sharingEnabled = true
                    }
                }
            }
            // A later "off" is waiting for this lock and will save itself.
            if (!stillWanted) return@lockedToTheEnd IllegalStateException(AI_OFF_WHILE_TURNING_ON)
            withContext(io) { onEnabledChanged?.invoke(true) }
            if (!sharingEnabled) withContext(io) { onEnabledChanged?.invoke(false) }
            null
        }
        if (enableError != null) {
            refresh()
            return Result.failure(enableError)
        }
        refresh()
        return Result.success(Unit)
    }

    /**
     * Turns AI sharing off immediately, even if saving the file fails, while keeping saved shared connections and
     * AI tokens in the password safe.
     */
    suspend fun disconnectAi(): Result<Unit> = setEnabled(false)

    /** Finishes a change even when the window that asked for it closes, so a revocation is never left half done. */
    private suspend fun <T> lockedToTheEnd(change: suspend () -> T): T =
        withContext(NonCancellable) { mutex.withLock { change() } }

    private enum class OffSave { Saved, Withdrawn, Failed }

    /** Saves a change that takes access away. Call under [mutex]. */
    private suspend fun saveOff(withdrawOnFailure: Boolean, change: (AiSharingDocument) -> AiSharingDocument): OffSave {
        val saved = try {
            document = withContext(io) { store.update(change) }
            true
        } catch (error: IOException) {
            false
        } catch (error: IllegalStateException) {
            false
        }
        if (saved) return OffSave.Saved
        if (!withdrawOnFailure || !withContext(io) { store.withdrawAll() }) return OffSave.Failed
        document = AiSharingDocument()
        return OffSave.Withdrawn
    }

    private fun forceOff() = synchronized(epochLock) {
        sharingEnabled = false
        forcedOffInMemory = true
        offCount++
        allProfilesEpoch = nextEpoch.incrementAndGet()
    }

    private fun deny(profileId: String) = synchronized(epochLock) { // Blocks at once, before any file or password safe work.
        denied.add(profileId)
        bumpEpoch(profileId)
    }

    private fun AiSharingDocument.without(profileId: String) = copy(
        enabled = enabled && !forcedOffInMemory,
        connections = connections.filterNot { it.profileId == profileId },
    )

    private fun withoutDenied(doc: AiSharingDocument) =
        doc.copy(connections = doc.connections.filterNot { it.profileId in denied })

    private suspend fun readGrants(): Pair<AiSharingDocument, String?> = mutex.withLock {
        withContext(io) { withoutDenied(store.load()) to store.blockedReason }
    }

    /** Ends sharing for good when an approved fact changed, so changing it back later cannot restore it. Call under [mutex]. */
    private suspend fun withdrawChanged(saved: List<ConnectionProfile>, approved: List<ApprovedCertificate>?) {
        val changed = document.connections.filter { entry ->
            val profile = saved.find { it.id == entry.profileId }
            !entry.needsApproval && profile != null && factsChanged(entry, profile, saved, approved)
        }.map { it.profileId }.toSet()
        if (changed.isEmpty()) return
        withContext(NonCancellable) {
            changed.forEach { id ->
                bumpEpoch(id)
                verified.remove(id)
                onProfileRevoked?.invoke(id)
            }
            val result = saveOff(withdrawOnFailure = true) { disk ->
                disk.copy(connections = disk.connections.map { if (it.profileId in changed) it.copy(needsApproval = true, hidden = emptySet()) else it })
            }
            if (result == OffSave.Failed) changed.forEach(::deny)
            changed.forEach { id -> runCatching { withContext(io) { aiVault.forget(id) } } }
        }
    }

    private fun factsChanged(
        entry: SharedConnection,
        profile: ConnectionProfile,
        saved: List<ConnectionProfile>,
        approved: List<ApprovedCertificate>?,
    ): Boolean {
        if (profile.kind != entry.kind || profile.origin != entry.origin || profile.tokenId != entry.profileTokenId) return true
        val pin = resolvePinForSharing(profile, approved, saved)
        return pin.error == null && pin.pin != entry.sha256Pin
    }

    private suspend fun withdrawChangedNow() = lockedToTheEnd {
        document = withContext(io) { store.load() }
        val saved = withContext(io) { loadProfilesSafely() }
        if (store.blockedReason == null && saved != null) withdrawChanged(saved, withContext(io) { loadApprovedSafely() })
    }

    fun revocationEpoch(profileId: String): Long = currentEpoch(profileId)
    /** Sends part of a reply only while the approval and hide list it was read under still stand. */
    fun writeIfShared(profileId: String, epoch: Long, write: () -> Int): Int? = synchronized(epochLock) {
        if (sharingEnabled && profileId !in denied && currentEpoch(profileId) == epoch) write() else null
    }

    suspend fun sharedConnections(): AiSharedListOutcome {
        if (!sharingEnabled || forcedOffInMemory) return AiSharedListOutcome.SharingOff
        val (disk, blocked) = readGrants()
        if (blocked != null || !disk.enabled || !sharingEnabled || forcedOffInMemory) return AiSharedListOutcome.SharingOff
        val saved = withContext(io) { loadProfilesSafely() }.orEmpty()
        val approved = withContext(io) { loadApprovedSafely() }
        val vaultStatus = withContext(io) { aiVault.status() }
        val byId = saved.associateBy { it.id }
        val shared = disk.connections.mapNotNull { entry ->
            val profile = byId[entry.profileId] ?: return@mapNotNull null
            // An earlier failed token check is tried again rather than trusted, so a repaired token recovers by itself.
            val status = statusFor(profile, saved, approved, vaultStatus, blocked, disk, pastFailures = false)
            AiSharedConnectionInfo(profile.id, profile.displayName, profile.kind, status !is AiConnectionStatus.Shared)
        }
        return AiSharedListOutcome.Shared(shared)
    }

    suspend fun lookupForCall(profileId: String): AiCallLookup {
        val saved = withContext(io) { loadProfilesSafely() }.orEmpty()
        val profile = saved.find { it.id == profileId }
        if (!sharingEnabled || forcedOffInMemory) {
            return AiCallLookup(false, null, profile?.id, profile?.displayName)
        }
        val (disk, blocked) = readGrants()
        if (blocked != null || !disk.enabled || !sharingEnabled || forcedOffInMemory) {
            return AiCallLookup(false, null, profile?.id, profile?.displayName)
        }
        val entry = disk.connections.find { it.profileId == profileId }
        val sharedKind = if (entry != null && profile != null) entry.kind else null
        return AiCallLookup(true, sharedKind, profile?.id, profile?.displayName)
    }

    suspend fun verifyStillShared(profileId: String, beforeEpoch: Long, connection: Connection? = null): AiOpenRefusal? {
        if (!sharingEnabled || forcedOffInMemory) return AiOpenRefusal.SharingOff
        if (currentEpoch(profileId) != beforeEpoch) return AiOpenRefusal.NotShared
        val (disk, blocked) = readGrants()
        if (blocked != null || !disk.enabled || !sharingEnabled || forcedOffInMemory) return AiOpenRefusal.SharingOff
        val checked = validateSharedProfile(profileId, disk)
        if (checked.refusal == AiOpenRefusal.ProfileChanged) withdrawChangedNow()
        if (checked.refusal != null) return checked.refusal
        if (connection != null && checked.entry?.hidden != connection.hiddenFromAi) return AiOpenRefusal.NotShared
        if (!sharingEnabled || forcedOffInMemory) return AiOpenRefusal.SharingOff
        if (currentEpoch(profileId) != beforeEpoch) return AiOpenRefusal.NotShared
        return null
    }

    private data class ValidatedProfile(
        val entry: SharedConnection? = null,
        val profile: ConnectionProfile? = null,
        val pin: ResolvedPin? = null,
        val refusal: AiOpenRefusal? = null,
        val message: String = "",
    )

    private suspend fun validateSharedProfile(profileId: String, disk: AiSharingDocument): ValidatedProfile {
        val entry = disk.connections.find { it.profileId == profileId }
            ?: return ValidatedProfile(refusal = AiOpenRefusal.NotShared, message = "This connection is not shared with AI apps.")
        val savedProfiles = withContext(io) { loadProfilesSafely() }
            ?: return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "Saved connections could not be read.")
        val profile = savedProfiles.find { it.id == profileId }
            ?: return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "This saved connection no longer exists.")
        if (entry.needsApproval) {
            return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "This connection changed after sharing was approved.")
        }
        if (profile.passwordLogin) {
            return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = AI_PASSWORD_LOGIN_NOT_ALLOWED)
        }
        if (profile.kind != entry.kind) {
            return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "This connection's type changed after sharing was approved.")
        }
        if (profile.origin != entry.origin) {
            return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "This connection's server address changed after sharing was approved.")
        }
        if (profile.tokenId != entry.profileTokenId || entry.aiTokenId == profile.tokenId) {
            return ValidatedProfile(refusal = AiOpenRefusal.ProfileChanged, message = "This connection's login token changed after sharing was approved.")
        }
        val approved = withContext(io) { loadApprovedSafely() }
        val resolvedPin = resolvePinForSharing(profile, approved, savedProfiles)
        if (resolvedPin.error != null) {
            return ValidatedProfile(refusal = AiOpenRefusal.CertificateProblem, message = resolvedPin.error)
        }
        if (resolvedPin.pin != entry.sha256Pin) {
            return ValidatedProfile(
                refusal = AiOpenRefusal.ProfileChanged,
                message = "This connection's certificate pin changed after sharing was approved.",
            )
        }
        return ValidatedProfile(entry = entry, profile = profile, pin = resolvedPin)
    }

    /**
     * Opens a fresh [Connection] built from the AI token and the saved profile's address and pin.
     * Re-checks the switch, the store, and every approved profile fact on every call, and runs the read-only check
     * again the first time a token is used after the app starts. Never reads the login's own secret.
     */
    suspend fun open(profileId: String): AiOpenOutcome {
        if (!sharingEnabled || forcedOffInMemory) {
            return AiOpenOutcome.Refused(AiOpenRefusal.SharingOff, AI_SHARING_OFF_MESSAGE)
        }
        val startEpoch = currentEpoch(profileId)
        val (disk, blocked) = readGrants()
        if (blocked != null) {
            return AiOpenOutcome.Refused(AiOpenRefusal.SharingOff, blocked)
        }
        if (!sharingEnabled || forcedOffInMemory || !disk.enabled) {
            return AiOpenOutcome.Refused(AiOpenRefusal.SharingOff, AI_SHARING_OFF_MESSAGE)
        }
        val checked = validateSharedProfile(profileId, disk)
        if (checked.refusal == AiOpenRefusal.ProfileChanged) withdrawChangedNow()
        if (checked.refusal != null) {
            return AiOpenOutcome.Refused(checked.refusal, checked.message)
        }
        val entry = checked.entry!!
        val profile = checked.profile!!
        val resolvedPin = checked.pin!!

        val vaultStatus = withContext(io) { aiVault.status() }
        if (vaultStatus is VaultStatus.Unavailable) {
            return AiOpenOutcome.Refused(AiOpenRefusal.VaultUnavailable, "The password safe is unavailable. ${vaultStatus.reason}")
        }

        val secretChars = try {
            withContext(io) { aiVault.read(profileId) }
        } catch (failure: VaultException) {
            return AiOpenOutcome.Refused(
                AiOpenRefusal.VaultUnavailable,
                failure.message ?: "The password safe could not be read.",
            )
        } catch (failure: RuntimeException) {
            return AiOpenOutcome.Refused(AiOpenRefusal.VaultUnavailable, "The password safe could not be read.")
        }
        if (secretChars == null || secretChars.isEmpty() || secretChars.all { it.isWhitespace() }) {
            secretChars?.fill('\u0000')
            attentionByProfile[profileId] = "The AI token is no longer in the password safe. Share this connection again."
            return AiOpenOutcome.Refused(AiOpenRefusal.TokenMissing, "The AI token is no longer in the password safe.")
        }

        val digest: List<Byte>
        val connection: Connection
        try {
            digest = aiSecretDigest(secretChars)
            connection = try {
                Connection(
                    address = profile.origin,
                    tokenId = entry.aiTokenId,
                    secret = secretChars.concatToString(),
                    fingerprint = resolvedPin.pin.orEmpty(),
                    kind = profile.kind,
                    knownSpki = resolvedPin.spki,
                ).also { it.hiddenFromAi = entry.hidden }
            } catch (failure: IllegalArgumentException) {
                return AiOpenOutcome.Refused(AiOpenRefusal.ProfileChanged, TOKEN_CHECK_INVALID_SETTINGS)
            }
        } finally {
            secretChars.fill('\u0000')
        }

        val key = VerifiedToken(entry.copy(hidden = emptySet()), digest)
        val alreadyVerified = verified[profileId] == key
        if (currentEpoch(profileId) != startEpoch) {
            connection.close()
            return AiOpenOutcome.Refused(AiOpenRefusal.NotShared, "This connection is no longer shared with AI apps.")
        }
        if (!alreadyVerified) {
            val verdict = try {
                gateway.check(connection)
            } catch (cancelled: CancellationException) {
                connection.close()
                throw cancelled
            }
            if (verdict !is ReadOnlyPermissionsVerdict.ReadOnly) {
                connection.close()
                val message = readOnlyTokenMessage(verdict)
                val refusal = when {
                    verdict is ReadOnlyTokenCheck.CouldNotCheck && verdict.reason == ReadOnlyCheckFailure.Certificate ->
                        AiOpenRefusal.CertificateProblem
                    verdict is ReadOnlyTokenCheck.CouldNotCheck &&
                        (verdict.reason == ReadOnlyCheckFailure.Network || verdict.reason == ReadOnlyCheckFailure.HttpError) ->
                        AiOpenRefusal.ServerUnreachable
                    else -> AiOpenRefusal.TokenNotReadOnly
                }
                if (refusal == AiOpenRefusal.TokenNotReadOnly) {
                    attentionByProfile[profileId] = message
                }
                return AiOpenOutcome.Refused(refusal, message)
            }
            verified[profileId] = key
            attentionByProfile.remove(profileId)
        }

        if (!sharingEnabled || forcedOffInMemory || currentEpoch(profileId) != startEpoch) {
            connection.close()
            val off = !sharingEnabled || forcedOffInMemory
            return AiOpenOutcome.Refused(
                if (off) AiOpenRefusal.SharingOff else AiOpenRefusal.NotShared,
                if (off) AI_SHARING_OFF_MESSAGE else "This connection is no longer shared with AI apps.",
            )
        }
        return AiOpenOutcome.Ready(connection)
    }

    /**
     * Immediate local revocation used by [ProfileDesk] when a profile is deleted, edited, forgotten, or cleared.
     * Invalidates in-memory state and updates `ai-sharing.json` right away; returns true if an AI token may exist
     * for [profileId] and should be removed from the password safe.
     */
    internal fun revokeLocal(profileId: String?): Boolean {
        if (profileId == null) {
            val hadAny = document.connections.isNotEmpty() || store.blockedReason != null
            forceOff()
            verified.clear()
            attentionByProfile.clear()
            document = AiSharingDocument(enabled = false, connections = emptyList())
            mutableState.update { it.copy(enabled = false, connections = emptyList()) }
            onEnabledChanged?.invoke(false)
            if (runCatching { store.update { AiSharingDocument() } }.isSuccess || store.withdrawAll()) forcedOffInMemory = false
            return hadAny
        }
        deny(profileId)
        onProfileRevoked?.invoke(profileId)
        val hadVerified = verified.remove(profileId) != null
        val hadAttention = attentionByProfile.remove(profileId) != null
        var hadEntry = document.connections.any { it.profileId == profileId }
        document = runCatching {
            store.update { disk ->
                hadEntry = hadEntry || disk.connections.any { it.profileId == profileId }
                disk.without(profileId)
            }
        }.getOrElse { if (hadEntry && store.withdrawAll()) AiSharingDocument() else document.without(profileId) }
        mutableState.update { snap ->
            snap.copy(
                connections = snap.connections.map { row ->
                    if (row.profile.id == profileId && row.canEditHidden) {
                        row.copy(status = AiConnectionStatus.NotShared, hidden = emptySet(), canEditHidden = false)
                    } else {
                        row
                    }
                },
            )
        }
        return hadEntry || hadVerified || hadAttention || store.blockedReason != null
    }

    private fun buildRows(
        saved: List<ConnectionProfile>,
        approved: List<ApprovedCertificate>?,
        vaultStatus: VaultStatus,
        blockedReason: String?,
        doc: AiSharingDocument,
    ): List<AiConnectionRow> = saved.map { profile ->
        val entry = doc.connections.find { it.profileId == profile.id }
        AiConnectionRow(
            profile, statusFor(profile, saved, approved, vaultStatus, blockedReason, doc),
            entry?.hidden.orEmpty(), canEditHidden = entry?.needsApproval == false,
        )
    }

    private fun statusFor(
        profile: ConnectionProfile,
        saved: List<ConnectionProfile>,
        approved: List<ApprovedCertificate>?,
        vaultStatus: VaultStatus,
        blockedReason: String?,
        doc: AiSharingDocument,
        pastFailures: Boolean = true,
    ): AiConnectionStatus {
        if (profile.passwordLogin) return AiConnectionStatus.CannotShare(AI_PASSWORD_LOGIN_NOT_ALLOWED)
        if (profile.kind != DIRECT_PVE_KIND && profile.kind != PDM_KIND) {
            return AiConnectionStatus.CannotShare("Only direct Proxmox VE and PDM connections can be shared.")
        }
        if (blockedReason != null) return AiConnectionStatus.CannotShare(blockedReason)
        val entry = doc.connections.find { it.profileId == profile.id }
        if (vaultStatus is VaultStatus.Unavailable) {
            return if (entry != null) {
                AiConnectionStatus.NeedsAttention("The password safe is unavailable. ${vaultStatus.reason}")
            } else {
                AiConnectionStatus.CannotShare("No password safe is available. ${vaultStatus.reason}")
            }
        }
        val resolvedPin = resolvePinForSharing(profile, approved, saved)
        if (entry == null) {
            return if (resolvedPin.error != null) {
                AiConnectionStatus.CannotShare(resolvedPin.error)
            } else {
                AiConnectionStatus.NotShared
            }
        }
        if (entry.needsApproval) {
            return AiConnectionStatus.NeedsAttention("This connection changed after you shared it. Share it again with an AI token.")
        }
        if (entry.kind != profile.kind) {
            return AiConnectionStatus.NeedsAttention("The connection type changed. Share it again with an AI token.")
        }
        if (entry.origin != profile.origin) {
            return AiConnectionStatus.NeedsAttention("The server address changed. Share it again with an AI token.")
        }
        if (entry.profileTokenId != profile.tokenId || entry.aiTokenId == profile.tokenId) {
            return AiConnectionStatus.NeedsAttention("The login token changed. Share it again with an AI token.")
        }
        if (resolvedPin.error != null) {
            return AiConnectionStatus.NeedsAttention(resolvedPin.error)
        }
        if (resolvedPin.pin != entry.sha256Pin) {
            return AiConnectionStatus.NeedsAttention("The certificate pin changed. Share it again with an AI token.")
        }
        if (pastFailures) attentionByProfile[profile.id]?.let { return AiConnectionStatus.NeedsAttention(it) }
        return AiConnectionStatus.Shared
    }

    private fun loadProfilesSafely(): List<ConnectionProfile>? = try {
        profiles()
    } catch (failure: ProfileStoreException) {
        null
    } catch (failure: RuntimeException) {
        null
    }

    private fun loadApprovedSafely(): List<ApprovedCertificate>? = try {
        approvedCertificates()
    } catch (failure: RuntimeException) {
        null
    }

    private fun currentEpoch(profileId: String): Long = synchronized(epochLock) {
        maxOf(allProfilesEpoch, profileEpochs.getOrDefault(profileId, 0L))
    }

    private fun bumpEpoch(profileId: String) {
        synchronized(epochLock) {
            profileEpochs[profileId] = nextEpoch.incrementAndGet()
        }
    }
}
