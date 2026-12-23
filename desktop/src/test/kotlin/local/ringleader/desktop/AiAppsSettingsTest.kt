@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package local.ringleader.desktop

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.ringleader.core.AI_ACTIVITY_FILE
import local.ringleader.core.AI_SHARING_FILE
import local.ringleader.core.AiActivityLog
import local.ringleader.core.AiActivityOutcome
import local.ringleader.core.AiActivityStore
import local.ringleader.core.AiGuestFilters
import local.ringleader.core.AiGuestKind
import local.ringleader.core.AiGuestList
import local.ringleader.core.AiHiddenItem
import local.ringleader.core.AiInventoryFailure
import local.ringleader.core.AiInventoryResult
import local.ringleader.core.AiInventoryService
import local.ringleader.core.AiNodeList
import local.ringleader.core.AiShareOutcome
import local.ringleader.core.AiSharingDocument
import local.ringleader.core.AiSharingService
import local.ringleader.core.AiSharingStore
import local.ringleader.core.AiTokenVault
import local.ringleader.core.Connection
import local.ringleader.core.ConnectionProfile
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.PDM_KIND
import local.ringleader.core.ReadOnlyPermissionsVerdict
import local.ringleader.core.ReadOnlyTokenCheck
import local.ringleader.core.ReadOnlyTokenGateway
import local.ringleader.core.SecretVault
import local.ringleader.core.VaultStatus
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState

class AiAppsSettingsTest {
    private val samplePin = "a".repeat(64)
    private val pveProfile = ConnectionProfile(
        UUID.fromString("11111111-1111-1111-1111-111111111111").toString(),
        "Homelab PVE",
        DIRECT_PVE_KIND,
        "https://pve.example.test:8006",
        "ops@pve!desk",
        samplePin,
    )
    private val pdmProfile = ConnectionProfile(
        UUID.fromString("22222222-2222-2222-2222-222222222222").toString(),
        "Fleet PDM",
        PDM_KIND,
        "https://pdm.example.test:8443",
        "ops@pam!desk",
        null,
    )
    private val passwordProfile = ConnectionProfile(
        UUID.fromString("33333333-3333-3333-3333-333333333333").toString(),
        "Backup Node",
        DIRECT_PVE_KIND,
        "https://backup.example.test:8006",
        "root@pam",
        samplePin,
    )
    private val sampleExe = "C:\\Program Files\\RingMASTER\\RingMASTER.exe"

    private class FakeVault(var status: VaultStatus = VaultStatus.Available) : SecretVault {
        override val name = "Fake Vault"
        val map = LinkedHashMap<String, CharArray>()
        var forgetAllCalls = 0
        override fun status(): VaultStatus = status
        override fun store(profileId: String, login: String, label: String, secret: CharArray) {
            map.put(profileId, secret.copyOf())?.fill('\u0000')
        }
        override fun read(profileId: String): CharArray? = map[profileId]?.copyOf()
        override fun forget(profileId: String) { map.remove(profileId)?.fill('\u0000') }
        override fun forgetAll() {
            forgetAllCalls++
            map.values.forEach { it.fill('\u0000') }
            map.clear()
        }
    }

    private class FakeGateway(
        var responder: suspend (Connection) -> ReadOnlyTokenCheck = { ReadOnlyPermissionsVerdict.ReadOnly },
    ) : ReadOnlyTokenGateway {
        override suspend fun check(connection: Connection): ReadOnlyTokenCheck = responder(connection)
    }

    private class FakeInventory : AiInventoryService {
        private val now = Instant.parse("2026-12-13T10:00:00Z")
        override suspend fun nodes(connection: Connection) = AiInventoryResult.Ok(AiNodeList(emptyList(), 0), now)
        override suspend fun guests(connection: Connection, filters: AiGuestFilters) = AiInventoryResult.Ok(AiGuestList(emptyList(), 0), now)
        override suspend fun nodeStatus(connection: Connection, node: String, remote: String?) =
            AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, now)
        override suspend fun guestStatus(connection: Connection, kind: AiGuestKind, vmid: Int, node: String, remote: String?) =
            AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, now)
        override suspend fun checkReachability(connection: Connection) = AiInventoryResult.Ok(Unit, now)
    }

    @Test fun clientSnippetsFormatOwnProgramPathSafely() {
        assertEquals(sampleExe, ringmasterProgramPath(jpackagePath = sampleExe, processCommand = null, osName = "Windows 11"))
        assertEquals(
            "/opt/ringmaster/bin/RingMASTER",
            ringmasterProgramPath(jpackagePath = null, processCommand = "/opt/ringmaster/bin/RingMASTER", osName = "Linux"),
        )
        assertEquals(
            "ringmaster",
            ringmasterProgramPath(jpackagePath = null, processCommand = "/usr/lib/jvm/bin/java", osName = "Linux"),
        )

        val toml = chatGptMcpConfig(sampleExe)
        assertTrue("[mcp_servers.ringmaster]" in toml)
        assertTrue("command = \"C:\\\\Program Files\\\\RingMASTER\\\\RingMASTER.exe\"" in toml)
        assertTrue("args = [\"--mcp\"]" in toml)

        val jsonText = antigravityMcpConfig(sampleExe)
        val parsed = Json.parseToJsonElement(jsonText).jsonObject
        val rm = parsed["mcpServers"]!!.jsonObject["ringmaster"]!!.jsonObject
        assertEquals(sampleExe, rm["command"]!!.jsonPrimitive.content)
        assertEquals(listOf("--mcp"), rm["args"]!!.jsonArray.map { it.jsonPrimitive.content })

        assertEquals(
            "grok mcp add ringmaster -- \"$sampleExe\" --mcp",
            grokBuildMcpCommand(sampleExe),
        )
        assertEquals(
            "grok mcp add ringmaster -- /usr/bin/ringmaster --mcp",
            grokBuildMcpCommand("/usr/bin/ringmaster"),
        )
    }

    @Test fun aiAppsSectionIsAbsentInBrowserMode() = runSceneTest {
        Appearance.preview(false)
        val workspace = Workspace(this)
        val scene = ImageComposeScene(960, 720, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true, LocalAppHost provides AppHost(web = true)) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        SettingsSheet(WorkspaceState(), workspace, SettingsSection.AiApps, {}, {}, {})
                    }
                }
            }
        }
        val ui = CreateScene(scene)
        try {
            ui.frames()
            val allTexts = ui.nodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }
            assertFalse(allTexts.any { it.equals("AI apps", ignoreCase = true) }, "AI apps tab must be hidden in --web")
            assertTrue(allTexts.any { it.equals("Appearance", ignoreCase = true) }, "Requesting AiApps in --web falls back to Appearance")
        } finally {
            scene.close()
            workspace.close()
        }
    }

    @Test fun sceneSupportsToggleDisconnectStopSharingAndCopy() = runSceneTest {
        inTempDirSuspend { dir ->
            Appearance.preview(false)
            val vault = FakeVault()
            val service = AiSharingService(
                AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault,
                FakeGateway(),
                { listOf(pveProfile, pdmProfile, passwordProfile) },
                io = Dispatchers.Unconfined,
            )
            assertIs<AiShareOutcome.Shared>(service.share(pveProfile, "ai-reader@pve!mcp", "sample-secret-1".toCharArray()))
            assertTrue(service.setEnabled(true).isSuccess)

            val disconnectCalls = AtomicInteger(0)
            val copied = mutableListOf<String>()
            val controller = AiSharingController(
                service = service,
                disconnectChannel = { disconnectCalls.incrementAndGet(); true },
                programPath = sampleExe,
                copyToClipboard = { copied += it },
            )
            val workspace = Workspace(this)
            val scene = ImageComposeScene(960, 1280, coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(
                        LocalReduceMotion provides true,
                        LocalAppHost provides DesktopAppHost(),
                        LocalAiSharing provides controller,
                    ) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            SettingsSheet(WorkspaceState(), workspace, SettingsSection.AiApps, {}, {}, {})
                        }
                    }
                }
            }
            val ui = CreateScene(scene)
            try {
                ui.frames()
                ui.text("AI apps")
                ui.text("Allow AI apps to read shared connections")
                ui.text(AI_SHARING_DESCRIPTION)
                ui.text("Homelab PVE")
                ui.text("Fleet PDM")
                ui.text("Backup Node")
                ui.text("~/.codex/config.toml")
                ui.text("~/.gemini/config/mcp_config.json")
                ui.text("Grok Build")

                // Click Disconnect AI: calls McpChannel.disconnectAll() and service.disconnectAi(), keeps tokens.
                clickText(scene, ui, "DISCONNECT AI")
                assertEquals(1, disconnectCalls.get())
                assertFalse(service.isEnabled)
                assertNotNull(vault.map[AiTokenVault.KEY_PREFIX + pveProfile.id])

                // Click Copy on ChatGPT snippet.
                clickText(scene, ui, "COPY")
                assertEquals(chatGptMcpConfig(sampleExe), copied.first())

                // Click Stop sharing on Homelab PVE.
                clickText(scene, ui, "STOP SHARING")
                assertNull(vault.map[AiTokenVault.KEY_PREFIX + pveProfile.id])

                // Click Share on Homelab PVE (first SHARE button) and verify PVE steps.
                clickText(scene, ui, "SHARE", index = 0)
                ui.text(AI_PVE_TOKEN_STEPS)
                ui.text("CHECK AND SHARE")

                // Click Share on Fleet PDM (now the only SHARE button) and verify PDM steps.
                clickText(scene, ui, "SHARE", index = 0)
                ui.text(AI_PDM_TOKEN_STEPS)
                ui.text("CHECK AND SHARE")
            } finally {
                scene.close()
                workspace.close()
            }
        }
    }

    @Test fun residentChannelStartsAndStopsWithoutRestartOnlyWithInstanceLock() = runBlocking {
        inShortTempDirSuspend { dir ->
            val vault = FakeVault()
            val sharing = AiSharingService(
                AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault,
                FakeGateway(),
                { listOf(pveProfile) },
                io = Dispatchers.Unconfined,
            )
            assertIs<AiShareOutcome.Shared>(sharing.share(pveProfile, "ai-reader@pve!mcp", "sample-secret".toCharArray()))

            // Without instance lock, MCP channel never starts even if sharing turns on.
            val unlocked = ResidentRuntime(
                engine = null,
                engineProblem = "No lock",
                lock = null,
                engineScope = null,
                preferences = MotionPreferences(dir.resolve("motion-unlocked.txt")),
                trayFactory = { _, _, _ -> noopTray() },
                aiSharing = sharing,
            )
            sharing.onEnabledChanged = { on -> unlocked.syncMcpChannel(on) }
            unlocked.serve(dir)
            assertFalse(unlocked.isMcpRunning())
            assertTrue(sharing.setEnabled(true).isSuccess)
            assertFalse(unlocked.isMcpRunning(), "Process without InstanceLock must never start McpChannel")
            assertTrue(sharing.setEnabled(false).isSuccess)

            // With instance lock, MCP channel starts and stops dynamically on switch change without restart.
            val owner = assertIs<InstanceLock.Outcome.Owner>(InstanceLock.acquire(dir))
            val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val activity = AiActivityLog(AiActivityStore(AiActivityStore.inDirectory(dir)), activityScope, coalesceMs = 0L)
            val runtime = ResidentRuntime(
                engine = null,
                engineProblem = null,
                lock = owner.lock,
                engineScope = null,
                preferences = MotionPreferences(dir.resolve("motion.txt")),
                trayFactory = { _, _, _ -> noopTray() },
                aiSharing = sharing,
                aiActivity = activity,
                aiInventory = FakeInventory(),
            )
            sharing.onEnabledChanged = { on -> runtime.syncMcpChannel(on) }
            try {
                runtime.serve(dir)
                assertFalse(runtime.isMcpRunning())
                assertEquals(McpReply.Error(McpError.SHARING_OFF), McpChannel.call(dir, sampleCall))

                assertTrue(sharing.setEnabled(true).isSuccess)
                assertTrue(runtime.isMcpRunning())
                val reply = assertIs<McpReply.Result>(McpChannel.call(dir, sampleCall))
                assertEquals(1, reply.data["connections"]!!.jsonArray.size)
                assertEquals(1, activity.state.value.entries.size)

                // Disconnect AI stops active channel and keeps saved tokens.
                val controller = AiSharingController(sharing, runtime::disconnectMcp, sampleExe, activity = activity)
                assertTrue(controller.disconnectAi().isSuccess)
                assertFalse(runtime.isMcpRunning())
                assertFalse(sharing.isEnabled)
                assertEquals(McpReply.Error(McpError.SHARING_OFF), McpChannel.call(dir, sampleCall))
                assertNotNull(vault.map[AiTokenVault.KEY_PREFIX + pveProfile.id])
            } finally {
                val exited = CountDownLatch(1)
                runtime.attach { exited.countDown() }
                runtime.quit()
                assertTrue(exited.await(5, TimeUnit.SECONDS))
                activityScope.cancel()
            }
        }
    }

    @Test fun clearEverythingRemovesAiSharingAndActivityAndWriterNeverRecreatesActivity() = runBlocking {
        inTempDirSuspend { root ->
            val config = Files.createDirectories(root.resolve("config"))
            val cache = Files.createDirectories(root.resolve("cache"))
            val vault = FakeVault()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sharing = AiSharingService(
                AiSharingStore(config.resolve(AI_SHARING_FILE)),
                vault,
                FakeGateway(),
                { listOf(pveProfile) },
                io = Dispatchers.Unconfined,
            )
            assertIs<AiShareOutcome.Shared>(sharing.share(pveProfile, "ai@pve!mcp", "secret".toCharArray()))
            assertTrue(sharing.setEnabled(true).isSuccess)
            val activity = AiActivityLog(AiActivityStore(config.resolve(AI_ACTIVITY_FILE)), scope, coalesceMs = 5_000L)
            activity.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed)
            activity.flush()
            // Queue another delayed write that must NOT recreate ai-activity.json after clear.
            activity.record("ChatGPT", "nodes", pveProfile.id, pveProfile.displayName, AiActivityOutcome.Allowed)
            assertTrue(Files.exists(config.resolve(AI_SHARING_FILE)))
            assertTrue(Files.exists(config.resolve(AI_ACTIVITY_FILE)))

            val runtime = ResidentRuntime(
                engine = null,
                engineProblem = null,
                lock = null,
                engineScope = scope,
                preferences = MotionPreferences(config.resolve("motion.txt")),
                trayFactory = { _, _, _ -> noopTray() },
                aiSharing = sharing,
                aiActivity = activity,
            )
            assertEquals(emptyList(), runtime.clearData({ AppData.clearAll(config, cache, vault) }))
            assertFalse(Files.exists(config.resolve(AI_SHARING_FILE)))
            assertFalse(Files.exists(config.resolve(AI_ACTIVITY_FILE)))
            assertEquals(1, vault.forgetAllCalls)
            assertTrue(vault.map.isEmpty())

            // Further record/flush calls after Clear everything must never recreate ai-activity.json.
            activity.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed)
            activity.flush()
            assertFalse(Files.exists(config.resolve(AI_ACTIVITY_FILE)))
            scope.cancel()
        }
    }

    @Test fun activitySectionShowsEmptyStatePagingClearAndWriteProblem() = runSceneTest {
        inTempDirSuspend { dir ->
            Appearance.preview(false)
            val vault = FakeVault()
            val service = AiSharingService(
                AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault,
                FakeGateway(),
                { listOf(pveProfile) },
                io = Dispatchers.Unconfined,
            )
            val logScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val activity = AiActivityLog(
                AiActivityStore(file = null),
                logScope,
                io = Dispatchers.Unconfined,
                coalesceMs = 0L,
            )
            val baseTime = Instant.parse("2026-12-13T10:00:00Z")
            val controller = AiSharingController(
                service = service,
                disconnectChannel = { true },
                programPath = sampleExe,
                activity = activity,
                timeZone = ZoneOffset.UTC,
            )
            val workspace = Workspace(this)
            val scene = ImageComposeScene(960, 1600, coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(
                        LocalReduceMotion provides true,
                        LocalAppHost provides DesktopAppHost(),
                        LocalAiSharing provides controller,
                    ) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            SettingsSheet(WorkspaceState(), workspace, SettingsSection.AiApps, {}, {}, {})
                        }
                    }
                }
            }
            val ui = CreateScene(scene)
            try {
                ui.frames()
                ui.text("Activity")
                ui.text(AI_EMPTY_ACTIVITY)

                // Record 12 entries; newest first, 10 shown initially, "Show more" reveals remaining 2.
                for (i in 1..12) {
                    activity.record(
                        clientName = "App-$i",
                        tool = if (i % 2 == 0) "guests" else "nodes",
                        connectionId = pveProfile.id,
                        connectionLabel = pveProfile.displayName,
                        outcome = if (i == 12) AiActivityOutcome.Refused else AiActivityOutcome.Allowed,
                        time = baseTime.plusSeconds(i.toLong()),
                    )
                }
                ui.frames()
                ui.text("App-12")
                ui.text("UNVERIFIED")
                ui.text("Refused")
                ui.text("Showing 10 of 12")
                assertFalse(allTexts(ui).any { it == "App-1" }, "Oldest entry must wait behind Show more")

                clickText(scene, ui, "SHOW MORE")
                ui.text("App-1")

                clickText(scene, ui, "CLEAR")
                ui.text(AI_EMPTY_ACTIVITY)
            } finally {
                scene.close()
                workspace.close()
                logScope.cancel()
            }

            // Write problem from corrupt file is shown on the settings page.
            val corrupt = dir.resolve(AI_ACTIVITY_FILE)
            Files.writeString(corrupt, "{not valid json")
            val problemScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val blockedLog = AiActivityLog(AiActivityStore(corrupt), problemScope, io = Dispatchers.Unconfined, coalesceMs = 0L)
            val blockedController = AiSharingController(service, { true }, sampleExe, activity = blockedLog, timeZone = ZoneOffset.UTC)
            val ws2 = Workspace(this)
            val scene2 = ImageComposeScene(960, 1280, coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(
                        LocalReduceMotion provides true,
                        LocalAppHost provides DesktopAppHost(),
                        LocalAiSharing provides blockedController,
                    ) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            SettingsSheet(WorkspaceState(), ws2, SettingsSection.AiApps, {}, {}, {})
                        }
                    }
                }
            }
            val ui2 = CreateScene(scene2)
            try {
                ui2.frames()
                ui2.text(AiActivityStore.UNREADABLE_REASON)
            } finally {
                scene2.close()
                ws2.close()
                problemScope.cancel()
            }
        }
    }

    @Test fun writeAiAppsPreviewPictures() = runSceneTest {
        val outDir = File(repoRoot(), "desktop/build/mcp-previews").apply { mkdirs() }
        Appearance.preview(false)

        // 1. Empty state
        renderPreview(
            file = File(outDir, "ai-apps-empty.png"),
            profiles = emptyList(),
            shared = false,
            enabled = false,
            initialForm = null,
        )

        // 2. One connection shared
        renderPreview(
            file = File(outDir, "ai-apps-shared.png"),
            profiles = listOf(pveProfile, pdmProfile, passwordProfile),
            shared = true,
            enabled = true,
            initialForm = null,
        )

        // 3. Share form open
        renderPreview(
            file = File(outDir, "ai-apps-share-form.png"),
            profiles = listOf(pveProfile, pdmProfile),
            shared = false,
            enabled = false,
            initialForm = AiAppsInitialForm(profileId = pveProfile.id, tokenId = "ai-reader@pve!mcp"),
        )

        // 4. Refused token
        renderPreview(
            file = File(outDir, "ai-apps-refused-token.png"),
            profiles = listOf(pveProfile, pdmProfile),
            shared = false,
            enabled = false,
            initialForm = AiAppsInitialForm(
                profileId = pveProfile.id,
                tokenId = "ai-admin@pve!mcp",
                resultMessage = "This API token can do more than read (VM.PowerMgmt, VM.Config.Options).",
                resultIsError = true,
            ),
        )

        // 5. Activity section with entries (scrolled to show Activity clearly)
        renderPreview(
            file = File(outDir, "ai-apps-activity.png"),
            profiles = listOf(pveProfile, pdmProfile),
            shared = true,
            enabled = true,
            initialForm = null,
            activityEntries = true,
            initialScroll = 420,
        )

        val expected = listOf(
            "ai-apps-empty.png",
            "ai-apps-shared.png",
            "ai-apps-share-form.png",
            "ai-apps-refused-token.png",
            "ai-apps-activity.png",
        )
        for (name in expected) {
            val file = File(outDir, name)
            assertTrue(file.isFile && file.length() > 1024, "Expected non-empty preview PNG at ${file.absolutePath}")
        }
    }

    @Test fun writeHiddenItemPreviewsAndUnhideAnItemMissingFromInventory() = runSceneTest {
        val out = File(repoRoot(), "desktop/build/mcp-previews").apply { mkdirs() }
        val vanished = AiHiddenItem.Guest(null, AiGuestKind.Lxc, 408)
        for (light in listOf(false, true)) for (narrow in listOf(false, true)) {
            Appearance.preview(light)
            val file = File(out, "ai-hide-${if (light) "light" else "dark"}-${if (narrow) "narrow" else "normal"}.png")
            renderPreview(file, listOf(pveProfile), shared = true, enabled = true, initialForm = null,
                initialScroll = if (narrow) 250 else 200, hideItem = vanished, narrow = narrow)
            assertTrue(file.isFile && file.length() > 1024)
        }
        Appearance.preview(false)
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.renderPreview(
        file: File,
        profiles: List<ConnectionProfile>,
        shared: Boolean,
        enabled: Boolean,
        initialForm: AiAppsInitialForm?,
        activityEntries: Boolean = false,
        initialScroll: Int = 0,
        hideItem: AiHiddenItem? = null,
        narrow: Boolean = false,
    ) {
        val vault = FakeVault()
        val service = AiSharingService(
            AiSharingStore(file = null),
            vault,
            FakeGateway(),
            { profiles },
            io = Dispatchers.Unconfined,
        )
        if (shared && profiles.isNotEmpty()) {
            assertIs<AiShareOutcome.Shared>(service.share(profiles.first(), "ai-reader@pve!mcp", "sample-token-secret".toCharArray()))
        }
        if (enabled) {
            assertTrue(service.setEnabled(true).isSuccess)
        }
        service.refresh()
        val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val activity = AiActivityLog(AiActivityStore(file = null), activityScope, io = Dispatchers.Unconfined, coalesceMs = 0L)
        if (activityEntries) {
            val t = Instant.parse("2026-12-13T10:15:00Z")
            activity.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed, t.minusSeconds(180))
            activity.record("ChatGPT", "nodes", pveProfile.id, pveProfile.displayName, AiActivityOutcome.Allowed, t.minusSeconds(120))
            activity.record("Antigravity", "guests", pveProfile.id, pveProfile.displayName, AiActivityOutcome.Allowed, t.minusSeconds(90))
            activity.record("Grok Build", "guest_status", pdmProfile.id, pdmProfile.displayName, AiActivityOutcome.Refused, t.minusSeconds(45))
            activity.record("ChatGPT", "node_status", pveProfile.id, pveProfile.displayName, AiActivityOutcome.Cancelled, t)
        }
        if (hideItem != null) service.setHiddenItems(profiles.first().id, setOf(hideItem)).getOrThrow()
        val controller = AiSharingController(service, { true }, sampleExe, {}, activity = activity, timeZone = ZoneOffset.UTC,
            inventory = {
                listOf(
                    AiHideChoice(AiHiddenItem.Node(null, "pve-west"), "Node pve-west"),
                    AiHideChoice(AiHiddenItem.Node(null, "pve-east"), "Node pve-east"),
                    AiHideChoice(AiHiddenItem.Guest(null, AiGuestKind.Qemu, 210), "Media server · VM 210"),
                )
            },
        )
        val workspace = Workspace(this)
        val canvasHeight = if (hideItem == null) 740 else 840
        val scene = ImageComposeScene(if (narrow) 590 else 980, canvasHeight, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(
                    LocalReduceMotion provides true,
                    LocalAppHost provides DesktopAppHost(),
                    LocalAiSharing provides controller,
                ) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            SettingsSheet(
                                state = WorkspaceState(),
                                workspace = workspace,
                                section = SettingsSection.AiApps,
                                onSection = {},
                                onClose = {},
                                onWiped = {},
                                modifier = Modifier.size(if (narrow) 550.dp else 900.dp, (canvasHeight - 60).dp),
                                initialScroll = initialScroll,
                                modal = true,
                                aiAppsInitialForm = initialForm,
                            )
                        }
                    }
                }
            }
        }
        val ui = CreateScene(scene)
        try {
            ui.frames()
            if (hideItem != null) {
                clickText(scene, ui, "Hide from AI")
                ui.text("Container 408 (no longer listed)")
            }
            val bytes = scene.render().encodeToData()!!.bytes
            file.writeBytes(bytes)
            if (hideItem != null) {
                val search = ui.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                assertEquals(true, search.config.getOrNull(SemanticsProperties.Focused))
                ui.type("408")
                assertFalse("Node pve-west" in allTexts(ui))
                ui.key(androidx.compose.ui.input.key.Key.Tab)
                ui.key(androidx.compose.ui.input.key.Key.Spacebar)
                clickText(scene, ui, "Save hidden items")
                kotlinx.coroutines.withTimeout(5_000) { while (allTexts(ui).any { "hidden" in it }) { scene.render(); kotlinx.coroutines.delay(20) } }
                assertTrue(service.state.value.connections.single().hidden.isEmpty())
            }
        } finally {
            scene.close()
            workspace.close()
            activityScope.cancel()
        }
    }

    private fun allTexts(ui: CreateScene): List<String> = ui.nodes().flatMap { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    private suspend fun clickText(scene: ImageComposeScene, ui: CreateScene, label: String, index: Int = 0) {
        val node = findNodeByText(ui, label, index)
        val onClick = node.config.getOrNull(SemanticsActions.OnClick)
        if (onClick != null) {
            onClick.action?.invoke()
        } else {
            val center = node.boundsInWindow.center
            scene.sendPointerEvent(PointerEventType.Move, center)
            scene.sendPointerEvent(PointerEventType.Press, center)
            scene.sendPointerEvent(PointerEventType.Release, center)
        }
        ui.frames()
    }

    private fun findNodeByText(ui: CreateScene, label: String, index: Int = 0): SemanticsNode =
        ui.nodes().filter { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.equals(label, ignoreCase = true) } == true
        }[index]

    private fun noopTray() = object : TrayPort {
        override fun install() = TrayStatus.Installed
        override fun update(tooltip: String, line: String) {}
        override fun notify(title: String, text: String) {}
        override fun remove() {}
    }

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    @OptIn(ExperimentalPathApi::class)
    private fun inTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("rm-ai-ui")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private suspend fun inTempDirSuspend(block: suspend (Path) -> Unit) {
        val dir = Files.createTempDirectory("rm-ai-ui")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private suspend fun inShortTempDirSuspend(block: suspend (Path) -> Unit) {
        val base = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
        val dir = Files.createTempDirectory(base, "rm")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private val sampleCall = McpCall("connections", JsonObject(emptyMap()), "resident-test")
}
