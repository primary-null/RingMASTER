package local.ringleader.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AiSharingServiceTest {
    private val pinA = "a".repeat(64)
    private val pinB = "b".repeat(64)
    private val spkiA = "c".repeat(64)
    private val pveId = UUID.fromString("11111111-1111-1111-1111-111111111111").toString()
    private val pdmId = UUID.fromString("22222222-2222-2222-2222-222222222222").toString()
    private val passId = UUID.fromString("33333333-3333-3333-3333-333333333333").toString()

    private val pveProfile = ConnectionProfile(
        pveId, "Lab PVE", DIRECT_PVE_KIND, "https://pve.example.test:8006", "ops@pve!desk", pinA, spkiA,
    )
    private val pdmProfile = ConnectionProfile(
        pdmId, "Lab PDM", PDM_KIND, "https://pdm.example.test:8443", "ops@pam!desk", null,
    )
    private val passwordProfile = ConnectionProfile(
        passId, "Password PVE", DIRECT_PVE_KIND, "https://pass.example.test:8006", "root@pam", pinA,
    )

    private class FakeVault(
        var currentStatus: VaultStatus = VaultStatus.Available,
        var readError: VaultException? = null,
        var storeError: VaultException? = null,
    ) : SecretVault {
        override val name = "Fake Vault"
        val secrets = LinkedHashMap<String, CharArray>()
        var onStore: () -> Unit = {}
        val readKeys = mutableListOf<String>()
        val storeKeys = mutableListOf<String>()
        val forgetKeys = mutableListOf<String>()

        override fun status(): VaultStatus = currentStatus
        override fun store(profileId: String, login: String, label: String, secret: CharArray) {
            storeKeys += profileId
            storeError?.let { throw it }
            secrets.put(profileId, secret.copyOf())?.fill('\u0000')
            onStore()
        }
        override fun read(profileId: String): CharArray? {
            readKeys += profileId
            readError?.let { throw it }
            return secrets[profileId]?.copyOf()
        }
        override fun forget(profileId: String) {
            forgetKeys += profileId
            secrets.remove(profileId)?.fill('\u0000')
        }
        override fun forgetAll() {
            secrets.values.forEach { it.fill('\u0000') }
            secrets.clear()
        }
    }

    private class FakeGateway(
        var responder: suspend (Connection) -> ReadOnlyTokenCheck = { ReadOnlyPermissionsVerdict.ReadOnly },
    ) : ReadOnlyTokenGateway {
        var calls = 0
        val seenTokens = mutableListOf<String>()
        override suspend fun check(connection: Connection): ReadOnlyTokenCheck {
            calls++
            seenTokens += connection.tokenId
            return responder(connection)
        }
    }

    @Test fun shareRequiresReadOnlyApiTokenDifferentFromLoginAndNeverLeaksSecrets() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val gateway = FakeGateway()
            val saved = mutableListOf(pveProfile, passwordProfile)
            val service = AiSharingService(AiSharingStore(file), vault, gateway, { saved.toList() }, io = Dispatchers.Unconfined)

            val secretText = "planted-ai-secret-998877"
            val aiToken = "ai-reader@pve!mcp"

            // Password profile cannot be shared; nothing sent.
            val passOutcome = service.share(passwordProfile, aiToken, secretText.toCharArray())
            assertFalse(passOutcome.allowed)
            assertEquals(0, gateway.calls)

            // Non-token AI identity refused; nothing sent.
            val nonToken = service.share(pveProfile, "ai-reader@pve", secretText.toCharArray())
            assertFalse(nonToken.allowed)
            assertEquals(0, gateway.calls)

            // Same token ID as login refused; nothing sent and token ID never in message.
            val sameToken = service.share(pveProfile, pveProfile.tokenId, secretText.toCharArray())
            assertFalse(sameToken.allowed)
            assertFalse(pveProfile.tokenId in sameToken.message)
            assertEquals(0, gateway.calls)

            // Blank secret refused; nothing sent.
            assertFalse(service.share(pveProfile, aiToken, "   ".toCharArray()).allowed)
            assertEquals(0, gateway.calls)

            // Valid read-only check stores entry and secret under dedicated prefix.
            val shared = service.share(pveProfile, aiToken, secretText.toCharArray())
            assertIs<AiShareOutcome.Shared>(shared)
            assertEquals(1, gateway.calls)
            assertEquals(listOf(aiToken), gateway.seenTokens)
            assertEquals(listOf(AiTokenVault.KEY_PREFIX + pveProfile.id), vault.storeKeys)
            assertNull(vault.secrets[pveProfile.id])
            assertEquals(secretText, vault.secrets[AiTokenVault.KEY_PREFIX + pveProfile.id]?.concatToString())

            val onDisk = Files.readString(file)
            assertFalse(secretText in onDisk, "Secret must never appear in ai-sharing.json")
            assertFalse(secretText in shared.message)
            assertFalse(aiToken in shared.message)
        }
    }

    @Test fun failedCheckStoresNothingAndKeepsPreviouslyValidSharing() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val gateway = FakeGateway()
            val service = AiSharingService(AiSharingStore(file), vault, gateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined)

            val goodSecret = "good-secret-1111"
            val badSecret = "bad-secret-2222"
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-good@pve!mcp", goodSecret.toCharArray()))

            val refusals = listOf(
                ReadOnlyPermissionsVerdict.ExcessPrivileges(listOf("VM.PowerMgmt")),
                ReadOnlyPermissionsVerdict.NoPermissions,
                ReadOnlyPermissionsVerdict.InvalidAnswer,
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.SignIn, TOKEN_CHECK_SIGN_IN_REFUSED),
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.NotSupported, TOKEN_CHECK_NOT_SUPPORTED),
            )
            for (verdict in refusals) {
                gateway.responder = { verdict }
                val outcome = service.share(pveProfile, "ai-bad@pve!mcp", badSecret.toCharArray())
                assertIs<AiShareOutcome.Refused>(outcome)
                assertEquals(readOnlyTokenMessage(verdict), outcome.message)
                assertFalse(badSecret in outcome.message)
                assertFalse("ai-bad@pve!mcp" in outcome.message)
                // Existing valid entry and vault secret remain intact.
                val loaded = AiSharingStore(file).load()
                assertEquals("ai-good@pve!mcp", loaded.connections.single().aiTokenId)
                assertEquals(goodSecret, vault.secrets[AiTokenVault.KEY_PREFIX + pveProfile.id]?.concatToString())
            }
        }
    }

    @Test fun openChecksEverythingOnEveryCallRechecksAfterRestartAndNeverReadsLoginSecret() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            vault.secrets[pveProfile.id] = "user-login-secret".toCharArray()
            val gateway = FakeGateway()
            var profiles = listOf(pveProfile)
            var approved = emptyList<ApprovedCertificate>()

            val firstRun = AiSharingService(
                AiSharingStore(file), vault, gateway, { profiles }, { approved }, io = Dispatchers.Unconfined,
            )
            assertIs<AiShareOutcome.Shared>(firstRun.share(pveProfile, "ai-reader@pve!mcp", "ai-secret-value".toCharArray()))
            assertEquals(1, gateway.calls)

            // Main switch is off by default -> sends nothing.
            val off = firstRun.open(pveProfile.id)
            assertIs<AiOpenOutcome.Refused>(off)
            assertEquals(AiOpenRefusal.SharingOff, off.reason)
            assertEquals(1, gateway.calls)

            assertTrue(firstRun.setEnabled(true).isSuccess)
            // Already verified during share() in this run.
            val opened1 = assertIs<AiOpenOutcome.Ready>(firstRun.open(pveProfile.id))
            assertEquals(1, gateway.calls)
            assertEquals("ai-reader@pve!mcp", opened1.connection.tokenId)
            assertEquals(pveProfile.origin, opened1.connection.address)
            assertEquals(pinA, opened1.connection.fingerprint)
            assertEquals(spkiA, opened1.connection.knownSpki)
            opened1.connection.withSecret { assertEquals("ai-secret-value", it) }
            opened1.connection.close()

            // Simulate app restart: new service on same store and vault must re-check once on first use.
            val secondRun = AiSharingService(
                AiSharingStore(file), vault, gateway, { profiles }, { approved }, io = Dispatchers.Unconfined,
            )
            val opened2 = assertIs<AiOpenOutcome.Ready>(secondRun.open(pveProfile.id))
            assertEquals(2, gateway.calls, "First use after restart must run read-only check again")
            opened2.connection.close()

            val opened3 = assertIs<AiOpenOutcome.Ready>(secondRun.open(pveProfile.id))
            assertEquals(2, gateway.calls, "Second use in same run reuses verified check")
            opened3.connection.close()

            // Login secret was NEVER read.
            assertFalse(pveProfile.id in vault.readKeys, "Login secret must never be read by AI sharing")

            // Unshared, changed (origin, kind, pin, login token), deleted profile, missing token, locked vault -> send nothing!
            assertEquals(AiOpenRefusal.NotShared, assertIs<AiOpenOutcome.Refused>(secondRun.open(pdmProfile.id)).reason)
            for (changed in listOf(
                pveProfile.copy(origin = "https://other.example.test:8006"),
                pveProfile.copy(kind = PDM_KIND),
                pveProfile.copy(sha256Pin = pinB),
                pveProfile.copy(tokenId = "other@pve!desk"),
            )) {
                val callsBeforeChange = gateway.calls
                profiles = listOf(changed)
                assertEquals(AiOpenRefusal.ProfileChanged, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)
                profiles = listOf(pveProfile)
                assertEquals(AiOpenRefusal.ProfileChanged, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)
                assertEquals(callsBeforeChange, gateway.calls)
                assertIs<AiShareOutcome.Shared>(secondRun.share(pveProfile, "ai-reader@pve!mcp", "ai-secret-value".toCharArray()))
            }
            val callsBefore = gateway.calls

            profiles = emptyList()
            assertEquals(AiOpenRefusal.ProfileChanged, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)

            profiles = listOf(pveProfile)
            vault.currentStatus = VaultStatus.Unavailable("Locked.")
            assertEquals(AiOpenRefusal.VaultUnavailable, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)

            vault.currentStatus = VaultStatus.Available
            vault.readError = VaultException("The password safe stayed locked.")
            assertEquals(AiOpenRefusal.VaultUnavailable, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)

            vault.readError = null
            vault.secrets.remove(AiTokenVault.KEY_PREFIX + pveProfile.id)
            assertEquals(AiOpenRefusal.TokenMissing, assertIs<AiOpenOutcome.Refused>(secondRun.open(pveProfile.id)).reason)

            assertEquals(callsBefore, gateway.calls, "No network check may run for any pre-check refusal")
        }
    }

    @Test fun firstUseRecheckFailureRefusesAndMarksNeedsAttention() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val gateway = FakeGateway()
            val service1 = AiSharingService(AiSharingStore(file), vault, gateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(service1.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service1.setEnabled(true).isSuccess)

            // Server widened token permissions before next app start.
            gateway.responder = { ReadOnlyPermissionsVerdict.ExcessPrivileges(listOf("VM.PowerMgmt")) }
            val service2 = AiSharingService(AiSharingStore(file), vault, gateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            val refused = assertIs<AiOpenOutcome.Refused>(service2.open(pveProfile.id))
            assertEquals(AiOpenRefusal.TokenNotReadOnly, refused.reason)
            assertTrue("VM.PowerMgmt" in refused.message)
            val row = service2.list().single()
            assertIs<AiConnectionStatus.NeedsAttention>(row.status)
        }
    }

    @Test fun disconnectAiTurnsOffImmediatelyEvenWhenFileCannotBeWrittenAndKeepsTokens() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val gateway = FakeGateway()
            val enabledChanges = mutableListOf<Boolean>()
            val service = AiSharingService(
                AiSharingStore(file), vault, gateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined,
                onEnabledChanged = { enabledChanges += it },
            )
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)
            assertTrue(service.isEnabled)

            // Replace ai-sharing.json with a directory so saving fails cleanly on every OS.
            Files.delete(file)
            Files.createDirectory(file)

            val result = service.disconnectAi()
            assertTrue(result.isFailure)
            assertFalse(service.isEnabled)
            assertFalse(service.state.value.enabled)
            assertEquals(false, enabledChanges.last())
            // Vault token is kept!
            assertEquals("ai-secret", vault.secrets[AiTokenVault.KEY_PREFIX + pveProfile.id]?.concatToString())
            // Subsequent open() refuses immediately with SharingOff and sends nothing.
            val before = gateway.calls
            val refused = assertIs<AiOpenOutcome.Refused>(service.open(pveProfile.id))
            assertEquals(AiOpenRefusal.SharingOff, refused.reason)
            assertEquals(before, gateway.calls)
        }
    }

    @Test fun concurrentDisconnectAiDuringFirstUseCheckClosesConnectionAndRefuses() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val service1 = AiSharingService(AiSharingStore(file), vault, FakeGateway(), { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(service1.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service1.setEnabled(true).isSuccess)

            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var checkedConn: Connection? = null
            val slowGateway = FakeGateway { conn ->
                checkedConn = conn
                entered.complete(Unit)
                release.await()
                ReadOnlyPermissionsVerdict.ReadOnly
            }
            val service2 = AiSharingService(AiSharingStore(file), vault, slowGateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            val opening = async { service2.open(pveProfile.id) }
            entered.await()
            assertTrue(service2.disconnectAi().isSuccess)
            release.complete(Unit)
            val outcome = opening.await()
            assertIs<AiOpenOutcome.Refused>(outcome)
            assertEquals(AiOpenRefusal.SharingOff, outcome.reason)
            // Connection created for open() must be closed (secret wiped).
            val conn = checkedConn!!
            val err = kotlin.runCatching { conn.withSecret { it } }.exceptionOrNull()
            assertNotEquals(null, err)
        }
    }

    @Test fun stoppingAndDisconnectingFinishEvenWhenTheWindowClosesStraightAway() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val io = StandardTestDispatcher(testScheduler)
            val service = AiSharingService(AiSharingStore(file), vault, FakeGateway(), { listOf(pveProfile) }, io = io)
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)

            val disconnecting = async(start = CoroutineStart.UNDISPATCHED) { service.disconnectAi() }
            disconnecting.cancel()
            disconnecting.join()
            assertFalse(AiSharingStore(file).load().enabled)

            val stopping = async(start = CoroutineStart.UNDISPATCHED) { service.stopSharing(pveProfile.id) }
            stopping.cancel()
            stopping.join()
            assertTrue(AiSharingStore(file).load().connections.isEmpty())
            assertTrue(vault.secrets.isEmpty())
        }
    }

    @Test fun forgettingEverythingDuringACheckStoresNothing() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gateway = FakeGateway {
                entered.complete(Unit)
                release.await()
                ReadOnlyPermissionsVerdict.ReadOnly
            }
            val service = AiSharingService(AiSharingStore(file), vault, gateway, { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            val sharing = async { service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()) }
            entered.await()
            service.revokeLocal(null)
            release.complete(Unit)
            assertFalse(sharing.await().allowed)
            assertTrue(AiSharingStore(file).load().connections.isEmpty())
            assertTrue(vault.secrets.isEmpty())
        }
    }

    @Test fun theChannelIsToldWheneverSharingComesBackOn() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            AiSharingStore(file).save(AiSharingDocument(enabled = true))
            val vault = FakeVault(currentStatus = VaultStatus.Unavailable("Locked."))
            val told = mutableListOf<Boolean>()
            val service = AiSharingService(
                AiSharingStore(file), vault, FakeGateway(), { listOf(pveProfile) },
                io = Dispatchers.Unconfined, onEnabledChanged = { told += it },
            )
            assertFalse(service.refresh().enabled)
            vault.currentStatus = VaultStatus.Available
            assertTrue(service.refresh().enabled)
            assertEquals(listOf(false, true), told)
        }
    }

    @Test fun stopSharingBlocksNewCallsBeforeItsSlowWorkFinishes() = runTest {
        inTempDir { dir ->
            val vault = FakeVault()
            val gateway = FakeGateway()
            val io = StandardTestDispatcher(testScheduler)
            val service = AiSharingService(AiSharingStore(AiSharingStore.inDirectory(dir)), vault, gateway, { listOf(pveProfile) }, io = io)
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)
            vault.readKeys.clear()

            // Suspended before it has touched the file or the password safe.
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { service.stopSharing(pveProfile.id) }
            assertFalse(service.lookupForCall(pveProfile.id).sharedKind != null)
            assertEquals(AiOpenRefusal.NotShared, assertIs<AiOpenOutcome.Refused>(service.open(pveProfile.id)).reason)
            assertTrue(vault.readKeys.isEmpty())
            assertTrue(stopping.await().isSuccess)

            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertIs<AiOpenOutcome.Ready>(service.open(pveProfile.id)).connection.close()
        }
    }

    @Test fun aChangedConnectionStaysWithdrawnWhenItIsChangedBack() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            var saved = listOf(pveProfile)
            val service = AiSharingService(AiSharingStore(file), vault, FakeGateway(), { saved }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)

            saved = listOf(pveProfile.copy(sha256Pin = pinB))
            service.refresh()
            saved = listOf(pveProfile)
            assertIs<AiConnectionStatus.NeedsAttention>(service.refresh().connections.single().status)
            assertEquals(AiOpenRefusal.ProfileChanged, assertIs<AiOpenOutcome.Refused>(service.open(pveProfile.id)).reason)
            assertTrue(vault.secrets.isEmpty())
            assertTrue(AiSharingStore(file).load().connections.single().needsApproval)

            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertIs<AiOpenOutcome.Ready>(service.open(pveProfile.id)).connection.close()
        }
    }

    @Test fun anOlderTurnOnCannotUndoALaterDisconnect() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val io = StandardTestDispatcher(testScheduler)
            val service = AiSharingService(AiSharingStore(file), FakeVault(), FakeGateway(), { listOf(pveProfile) }, io = io)
            val turningOn = async(start = CoroutineStart.UNDISPATCHED) { service.setEnabled(true) }
            assertTrue(service.disconnectAi().isSuccess)
            assertTrue(turningOn.await().isFailure)
            assertFalse(service.isEnabled)
            assertFalse(AiSharingStore(file).load().enabled)
        }
    }

    @Test fun aReplacementTokenThatCannotBeSavedIsNotLeftForTheOldApproval() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val service = AiSharingService(AiSharingStore(file), vault, FakeGateway(), { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)
            vault.onStore = {
                Files.delete(file)
                Files.createDirectory(file)
            }
            assertFalse(service.share(pveProfile, "ai-reader@pve!mcp", "other-secret".toCharArray()).allowed)
            assertTrue(vault.secrets.isEmpty())
        }
    }

    @Test fun withdrawingEveryChoiceSharesNothingAndLeavesForeignFilesAlone() = runTest { inTempDir { dir ->
        val file = AiSharingStore.inDirectory(dir)
        val store = AiSharingStore(file)
        store.save(AiSharingDocument(enabled = true))
        assertTrue(store.withdrawAll())
        assertFalse(store.load().enabled)
        Files.writeString(file, "{\"version\":99}")
        store.load()
        assertFalse(store.withdrawAll())
        assertTrue(Files.exists(file))
    } }

    @Test fun aServerErrorDuringTheTokenCheckIsNotHeldAgainstTheToken() = runTest {
        inTempDir { dir ->
            val store = AiSharingStore(AiSharingStore.inDirectory(dir))
            val vault = FakeVault()
            val first = AiSharingService(store, vault, FakeGateway(), { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(first.share(pveProfile, "ai-reader@pve!mcp", "ai-secret".toCharArray()))
            assertTrue(first.setEnabled(true).isSuccess)
            val failing = FakeGateway { ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.HttpError, "Server error.") }
            val restarted = AiSharingService(store, vault, failing, { listOf(pveProfile) }, io = Dispatchers.Unconfined)
            assertEquals(AiOpenRefusal.ServerUnreachable, assertIs<AiOpenOutcome.Refused>(restarted.open(pveProfile.id)).reason)
            assertEquals(AiConnectionStatus.Shared, restarted.refresh().connections.single().status)
        }
    }

    @Test fun listShowsAllFourStatesWithoutReadingVaultSecrets() = runTest {
        inTempDir { dir ->
            val file = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val gateway = FakeGateway()
            val changedId = UUID.fromString("44444444-4444-4444-4444-444444444444").toString()
            val changedProfile = ConnectionProfile(
                changedId, "Drifted PVE", DIRECT_PVE_KIND, "https://drift.example.test:8006", "ops@pve!desk", pinA,
            )
            var current = listOf(pveProfile, pdmProfile, changedProfile, passwordProfile)
            val service = AiSharingService(AiSharingStore(file), vault, gateway, { current }, io = Dispatchers.Unconfined)
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-pve@pve!mcp", "secret-1".toCharArray()))
            assertIs<AiShareOutcome.Shared>(service.share(changedProfile, "ai-drift@pve!mcp", "secret-2".toCharArray()))

            // Drift the third profile's pin.
            current = listOf(pveProfile, pdmProfile, changedProfile.copy(sha256Pin = pinB), passwordProfile)
            val rows = service.list().associateBy { it.profile.id }
            assertIs<AiConnectionStatus.Shared>(rows.getValue(pveProfile.id).status)
            assertIs<AiConnectionStatus.NotShared>(rows.getValue(pdmProfile.id).status)
            assertIs<AiConnectionStatus.NeedsAttention>(rows.getValue(changedProfile.id).status)
            assertIs<AiConnectionStatus.CannotShare>(rows.getValue(passwordProfile.id).status)
            assertTrue(vault.readKeys.isEmpty(), "Listing must never call vault.read()")
        }
    }

    @Test fun profileDeskDeleteEditForgetAndClearStopSharingAndDeleteAiToken() = runTest {
        inTempDir { dir ->
            val profilesFile = dir.resolve("profiles.json")
            val sharingFile = AiSharingStore.inDirectory(dir)
            val vault = FakeVault()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val workspace = Workspace(this)
            val store = ProfileStore(profilesFile)
            val desk = ProfileDesk(workspace, store, vault = vault, io = dispatcher)
            val sharing = AiSharingService(
                AiSharingStore(sharingFile), vault, FakeGateway(),
                { desk.state.value.profiles }, io = dispatcher,
            )
            desk.aiSharing = sharing
            try {
                // Create two profiles.
                desk.beginCreate()
                desk.updateDraft("First", "https://one.example.test:8006", "ops@pve!desk", pinA, DIRECT_PVE_KIND)
                assertTrue(desk.saveDraft(passwordLogin = false))
                val first = desk.state.value.profiles.single()

                desk.beginCreate()
                desk.updateDraft("Second", "https://two.example.test:8006", "ops@pve!desk", pinA, DIRECT_PVE_KIND)
                assertTrue(desk.saveDraft(passwordLogin = false))
                val second = desk.state.value.profiles.first { it.id != first.id }

                assertIs<AiShareOutcome.Shared>(sharing.share(first, "ai-1@pve!mcp", "sec-1".toCharArray()))
                assertIs<AiShareOutcome.Shared>(sharing.share(second, "ai-2@pve!mcp", "sec-2".toCharArray()))
                assertTrue(sharing.setEnabled(true).isSuccess)

                // Renaming only keeps sharing intact.
                desk.beginEdit(first.id)
                desk.updateDraft("First Renamed", first.origin, first.tokenId, pinA, DIRECT_PVE_KIND)
                assertTrue(desk.saveDraft(passwordLogin = false))
                runCurrent()
                assertIs<AiOpenOutcome.Ready>(sharing.open(first.id)).connection.close()

                // Changing pin stops sharing and deletes AI token.
                desk.beginEdit(first.id)
                desk.updateDraft("First Renamed", first.origin, first.tokenId, pinB, DIRECT_PVE_KIND)
                assertTrue(desk.saveDraft(passwordLogin = false))
                runCurrent()
                assertIs<AiOpenOutcome.Refused>(sharing.open(first.id))
                assertNull(vault.secrets[AiTokenVault.KEY_PREFIX + first.id])

                // Re-share first, then Forget stops sharing and deletes AI token.
                val updatedFirst = desk.state.value.profiles.first { it.id == first.id }
                assertIs<AiShareOutcome.Shared>(sharing.share(updatedFirst, "ai-1b@pve!mcp", "sec-1b".toCharArray()))
                desk.forgetRemembered(first.id)
                runCurrent()
                assertIs<AiOpenOutcome.Refused>(sharing.open(first.id))
                assertNull(vault.secrets[AiTokenVault.KEY_PREFIX + first.id])

                // Deleting second stops sharing and deletes AI token.
                desk.requestDelete(second.id)
                assertTrue(desk.confirmDelete())
                runCurrent()
                assertIs<AiOpenOutcome.Refused>(sharing.open(second.id))
                assertNull(vault.secrets[AiTokenVault.KEY_PREFIX + second.id])

                // Re-share first, then forgetAllRemembered clears AI sharing and vault.
                assertIs<AiShareOutcome.Shared>(sharing.share(updatedFirst, "ai-1c@pve!mcp", "sec-1c".toCharArray()))
                assertNull(desk.forgetAllRemembered())
                runCurrent()
                assertFalse(sharing.isEnabled)
                assertTrue(AiSharingStore(sharingFile).load().connections.isEmpty())
                assertTrue(vault.secrets.isEmpty())
            } finally {
                desk.close()
                workspace.close()
            }
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private suspend fun inTempDir(block: suspend (Path) -> Unit) {
        val dir = Files.createTempDirectory("rm-ai-svc")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
