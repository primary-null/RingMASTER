@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GUEST_HELPER_UNINSTALL
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperStore
import local.ringleader.core.integrations.ServiceWire
import kotlin.test.*

class WslEngineSceneTest {
    private val wire = ServiceWire("RingMASTER/0.0.0-wsl-scene")

    private fun texts(scene: ImageComposeScene): List<String> =
        allNodes(scene).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }

    private fun findClickable(scene: ImageComposeScene, label: String, prefix: Boolean = false): SemanticsNode {
        var match = allNodes(scene).lastOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                if (prefix) t.text.startsWith(label, ignoreCase = true) else t.text.equals(label, ignoreCase = true)
            } == true
        }
        while (match != null && match.config.getOrNull(SemanticsActions.OnClick) == null) {
            match = match.parent
        }
        return assertNotNull(match, "Clickable '$label' not found in: ${texts(scene)}")
    }

    @Test fun normalAppVisibilityWithoutProxmoxConnectionAndPlatformGating() = runSceneTest {
        val workspace = Workspace(this)
        val vault = WslTestVault()
        val hub = EngineHub(
            pairings = GuestHelperPairings(GuestHelperStore(null), vault, wire),
            wire = wire,
            packaged = { emptyList() },
            wslPairings = GuestHelperPairings(GuestHelperStore(null, wsl = true), vault, wire),
        )
        val disconnected = WorkspaceState() // connected = false, overview = null (no Proxmox connection)
        val discovery = WslDiscovery { WslDetection.Ready(listOf(WslDistro("Ubuntu-24.04", "Running", 2, true))) }
        try {
            assertFalse(disconnected.connected)
            assertNull(disconnected.overview)
            for ((width, height) in listOf(1600 to 900, 960 to 640)) {
                // Windows desktop without any Proxmox connection shows WSL Engine settings cleanly.
                val winScene = ImageComposeScene(width, height, coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(
                            LocalReduceMotion provides true,
                            LocalAppHost provides AppHost(web = false),
                            LocalEngineHub provides hub,
                        ) {
                            SettingsSheet(disconnected, workspace, SettingsSection.Engine, {}, {}, {})
                        }
                    }
                }
                try {
                    repeat(4) { winScene.render((it + 1) * 16_000_000L).close(); yield() }
                    val shown = texts(winScene)
                    assertTrue(shown.any { it.equals("RINGMASTER ENGINE", ignoreCase = true) })
                    if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
                        assertTrue(shown.any { it.equals("WINDOWS SUBSYSTEM FOR LINUX", ignoreCase = true) })
                        assertTrue(shown.any { it.equals("SET UP WSL ENGINE…", ignoreCase = true) })
                    }
                } finally {
                    winScene.close()
                }

                // Explicit Windows discovery injection (deterministic on every CI host) vs browser/non-Windows exclusion.
                val explicitWinScene = ImageComposeScene(width, height, coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(LocalReduceMotion provides true, LocalEngineHub provides hub) {
                            androidx.compose.foundation.layout.Column {
                                EngineSettingsSection(disconnected, workspace, wsl = discovery)
                            }
                        }
                    }
                }
                try {
                    repeat(4) { explicitWinScene.render((it + 1) * 16_000_000L).close(); yield() }
                    assertTrue(texts(explicitWinScene).any { it.equals("SET UP WSL ENGINE…", ignoreCase = true) })
                } finally {
                    explicitWinScene.close()
                }

                // Browser mode and non-Windows desktop omit the WSL section.
                val webScene = ImageComposeScene(width, height, coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(
                            LocalReduceMotion provides true,
                            LocalAppHost provides AppHost(web = true),
                            LocalEngineHub provides hub,
                        ) {
                            SettingsSheet(disconnected, workspace, SettingsSection.Engine, {}, {}, {})
                        }
                    }
                }
                try {
                    repeat(4) { webScene.render((it + 1) * 16_000_000L).close(); yield() }
                    assertFalse(texts(webScene).any { it.equals("WINDOWS SUBSYSTEM FOR LINUX", ignoreCase = true) })
                    assertFalse(texts(webScene).any { it.equals("SET UP WSL ENGINE…", ignoreCase = true) })
                } finally {
                    webScene.close()
                }

                val linuxScene = ImageComposeScene(width, height, coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(LocalReduceMotion provides true, LocalEngineHub provides hub) {
                            androidx.compose.foundation.layout.Column {
                                EngineSettingsSection(disconnected, workspace, wsl = null)
                            }
                        }
                    }
                }
                try {
                    repeat(4) { linuxScene.render((it + 1) * 16_000_000L).close(); yield() }
                    assertFalse(texts(linuxScene).any { it.equals("WINDOWS SUBSYSTEM FOR LINUX", ignoreCase = true) })
                } finally {
                    linuxScene.close()
                }
            }
        } finally {
            workspace.close()
        }
    }

    @Test fun fullWslDialogPairingStatusRadioInventoryAndUnpairFlowWithoutProxmox() = runSceneTest {
        val workspace = Workspace(this)
        val vault = WslTestVault()
        val hub = EngineHub(
            pairings = GuestHelperPairings(GuestHelperStore(null), vault, wire),
            wire = wire,
            packaged = { emptyList() },
            wslPairings = GuestHelperPairings(GuestHelperStore(null, wsl = true), vault, wire),
        )
        val discovery = WslDiscovery {
            WslDetection.Ready(listOf(
                WslDistro("Ubuntu-24.04", "Stopped", 2, isDefault = true),
                WslDistro("Debian-Lab", "Running", 2),
            ))
        }
        LoopbackFakeEngine().use { engine ->
            val scene = ImageComposeScene(1280, 900, coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true, LocalEngineHub provides hub) {
                        androidx.compose.foundation.layout.Column {
                            EngineSettingsSection(WorkspaceState(), workspace, wsl = discovery)
                        }
                    }
                }
            }
            try {
                var tick = 0L
                suspend fun frame() { repeat(5) { scene.render(++tick * 16_000_000L).close(); yield() } }
                frame()

                // Open setup dialog from Settings › RingMASTER Engine with no Proxmox connection.
                assertTrue(findClickable(scene, "Set up WSL Engine…").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    // The stopped default distro warns that WSL stops services on exit. Its bare name is also the field's placeholder.
                    while (texts(scene).none { it.contains("Ubuntu-24.04 is stopped") }) { frame(); delay(10) }
                }
                assertTrue(allNodes(scene).any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "127.0.0.1" })
                assertTrue(texts(scene).any { it.contains("sh install.sh --listen loopback") })

                // Select running Debian-Lab distro and set custom port of loopback Engine.
                assertTrue(findClickable(scene, "Debian-Lab", prefix = true).config[SemanticsActions.OnClick].action!!.invoke())
                frame()
                val portEditor = allNodes(scene).first {
                    it.config.getOrNull(SemanticsProperties.EditableText)?.text == "8696"
                }
                assertTrue(portEditor.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(engine.port.toString())))
                frame()
                assertTrue(texts(scene).any { it.contains("sh install.sh --listen loopback --port ${engine.port}") })

                // Step 1 -> Step 2: Read certificate on 127.0.0.1:<port>.
                assertTrue(findClickable(scene, "Read its certificate").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it == ENGINE_FINGERPRINT_QUESTION }) { frame(); delay(10) }
                }
                assertTrue(findClickable(scene, "Yes, it matches").config[SemanticsActions.OnClick].action!!.invoke())
                frame()

                // Step 3: Enter pairing token into SecretInput and pair.
                val secretEditor = allNodes(scene).first {
                    it.config.getOrNull(SemanticsActions.SetText) != null &&
                        it.config.getOrNull(SemanticsProperties.Password) != null
                }
                assertTrue(secretEditor.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(LoopbackFakeEngine.DISPLAY_TOKEN)))
                frame()
                assertTrue(findClickable(scene, "Pair").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it == "Paired with WSL Debian-Lab." }) { frame(); delay(10) }
                }
                assertTrue(texts(scene).any { it == WSL_KEEP_OPEN })
                assertTrue(findClickable(scene, "Done").config[SemanticsActions.OnClick].action!!.invoke())
                frame()

                // Saved status row appears in Settings › RingMASTER Engine; Proxmox pairings remain empty.
                assertEquals(emptyList(), hub.pairings.list())
                assertEquals(listOf(GuestHelperPlace.Wsl("Debian-Lab")), hub.wslPairings.list().map { it.place })
                assertTrue(texts(scene).any { it.contains("WSL Debian-Lab") })
                assertTrue(texts(scene).any { it.contains("127.0.0.1:${engine.port}") })

                // Check now updates live status.
                assertTrue(findClickable(scene, "Check now").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it.contains("Ubuntu 24.04.1 LTS") }) { frame(); delay(10) }
                }

                // Read radios first with absent radios (no VM wording anywhere), then with attached Bluetooth & Wi-Fi radios.
                assertTrue(findClickable(scene, "Read radios").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it == WSL_NO_RADIOS }) { frame(); delay(10) }
                }
                assertFalse(texts(scene).any { it.contains("This VM sees") })

                engine.radiosOutput = { LoopbackFakeEngine.ATTACHED_RADIOS_PROBE_OUTPUT }
                assertTrue(findClickable(scene, "Read radios").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it.contains("wlan0") }) { frame(); delay(10) }
                }
                assertTrue(texts(scene).any { it.contains("hci0") })
                assertTrue(texts(scene).any { it.contains("Bluetooth is turned off in WSL.") })

                // Removal instructions name WSL, never "in the guest".
                assertTrue(findClickable(scene, "How to remove it").config[SemanticsActions.OnClick].action!!.invoke())
                frame()
                assertTrue(texts(scene).any { it.contains("Run this inside WSL (Debian-Lab), as root") })
                assertTrue(texts(scene).any { it == GUEST_HELPER_UNINSTALL })

                // Unpair removes the WSL record.
                assertTrue(findClickable(scene, "Unpair").config[SemanticsActions.OnClick].action!!.invoke())
                withTimeout(5_000) {
                    while (texts(scene).none { it == WSL_ENGINE_EMPTY }) { frame(); delay(10) }
                }
                assertEquals(emptyList(), hub.wslPairings.list())
            } finally {
                scene.close()
                workspace.close()
            }
        }
    }
}
