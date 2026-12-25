@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import local.ringleader.core.*
import local.ringleader.core.guesthelper.*
import local.ringleader.core.integrations.ServiceWire
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import kotlin.test.*

/** The guided setup: where the Engine can go, what a console waits for, and that only a root prompt gets the command. */
class EngineWalkthroughTest {
    private val pin = "0123456789abcdef".repeat(4)
    private val result = "RINGMASTER-ENGINE-PAIRING version=0.3.0 port=8696 sha256=$pin token=0A1B2-C3D4E-F5G6H-7J8K9-MNPQR"

    @Test fun onlyARootPromptGetsTheCommandByItself() {
        for (line in listOf("root@pve-a:~#", "[root@box ~]#", "/ #", "#")) assertEquals(ConsolePrompt.Root, consolePrompt(line), line)
        for (line in listOf("me@box:~$", "box%")) assertEquals(ConsolePrompt.NotRoot, consolePrompt(line), line)
        for (line in listOf("pve-a login:", "Password:", "[sudo] password for me:", "Enter passphrase for key 'x':")) {
            assertEquals(ConsolePrompt.SignIn, consolePrompt(line), line)
        }
        for (line in listOf("", "Linux pve-a 6.8", "Continue? [y/N]", "Last login: Mon Dec 1")) assertEquals(ConsolePrompt.Other, consolePrompt(line), line)
    }

    @Test fun theLineUnderTheCursorAndTheResultAreReadFromTheTerminal() {
        for (width in listOf(40, 80, 132)) TerminalModel(width, 24).use { model ->
            model.feed("Linux pve-a\r\nroot@pve-a:~# ".toByteArray())
            drawn { consolePrompt(cursorLine(model)) == ConsolePrompt.Root }
            assertEquals(0, installerResults(model).count)
            // Longer than the window, so its start has scrolled away.
            model.feed(("installed\r\n" + result + "\r\nRINGMASTER-ENGINE-ADDRESSES 192.0.2.7\r\n" + "a line\r\n".repeat(40)).toByteArray())
            drawn { cursorLine(model).isEmpty() && installerResults(model).last?.addresses?.isNotEmpty() == true }
            val found = assertNotNull(installerResults(model).last, "$width")
            assertEquals(pin, found.fingerprint)
            assertEquals(listOf("192.0.2.7"), found.addresses)
        }
    }

    @Test fun onlyAResultPrintedAfterTheCommandWasFilledInIsTaken() {
        fun shown(text: String) = findInstallerResults(text)
        val again = result.replace("8696", "8697")
        val new = NewResult()
        new.commandFilledIn(shown("$result\nroot@a:~# "))
        assertNull(new.of(shown("$result\nroot@a:~# the command")), "it stood there before")
        assertNull(new.of(shown("$result\nroot@a:~# the command\n${again.take(70)}")), "not complete yet")
        assertEquals(8697, new.of(shown("$result\nroot@a:~# the command\n$again\n"))?.port)
        assertEquals(8696, new.of(shown("$result\nroot@a:~# the command\n$result\n"))?.port, "the same words, printed again")
        // The person cleared the screen in between.
        assertNull(new.of(shown("root@a:~# ")))
        assertEquals(8697, new.of(shown("root@a:~# the command\n$again\n"))?.port)
        val empty = NewResult()
        empty.commandFilledIn(shown("root@a:~# "))
        assertEquals(8696, empty.of(shown("root@a:~# the command\n$result\n"))?.port)
    }

    /** The terminal draws on its own thread. */
    private fun drawn(done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!done()) { assertTrue(System.nanoTime() < end, "The terminal never showed it."); Thread.sleep(5) }
    }

    @Test fun nodesComeFirstAndOnlyWhatRunsIsListed() = runSceneTest {
        val workspace = sampleWorkspace(this)
        try {
            workspace.state.first { it.overview != null }
            val state = workspace.state.value
            val all = engineTargets(state)
            assertTrue(all.first().guest == null)
            assertEquals(all.sortedBy { it.guest != null }.map { it.place }, all.map { it.place })
            assertTrue(all.mapNotNull { it.guest }.all { it.status == "running" && !it.template })
            val one = all.first { it.guest != null }
            assertTrue(engineTargets(state, "${one.guest!!.id} ${one.title.uppercase()}").any { it.place == one.place })
            assertTrue(engineTargets(state, "no-such-name").isEmpty())
            assertTrue(engineTargets(state.copy(kind = PDM_KIND)).isEmpty())
            val node = all.first()
            assertEquals(TerminalTarget(node.title), engineConsole(node.place, state))
            assertNull(engineConsole(node.place, state.copy(kind = PDM_KIND)))
            all.firstOrNull { it.guest?.kind == "VM" }?.let { assertNull(engineConsole(it.place, state), "a VM has no text console") }
        } finally { workspace.close() }
    }

    @Test fun theNodeAddressIsTheOneItsOwnTrafficUses() {
        fun port(name: String, active: Boolean, cidr: String?, gateway: String?) = NodeInterface(name = name, type = "bridge", active = active,
            autostart = true, cidr = cidr, cidr6 = null, gateway = gateway, gateway6 = null, members = emptyList(), bondMode = null,
            vlanId = null, vlanRaw = null, vlanAware = false, mtu = null, comment = null)
        assertEquals("192.0.2.4", nodeAddress(listOf(port("vmbr1", true, "198.51.100.4/24", null), port("vmbr0", true, "192.0.2.4/24", "192.0.2.1"))))
        assertNull(nodeAddress(listOf(port("vmbr0", false, "192.0.2.4/24", "192.0.2.1"))))
        assertEquals("192.0.2.1", serverHost(GuestHelperPlace.Node("a", remote = "https://192.0.2.1:8006")))
        assertEquals("2001:db8::1", serverHost(GuestHelperPlace.Node("a", remote = "https://[2001:db8::1]:8006")))
        assertNull(serverHost(GuestHelperPlace.Node("a")))
    }

    @Test fun theFirstReadingsAreCounted() {
        val inside = MetricTarget.Inside(MetricTarget.Node("a"))
        val keys = setOf(MetricKey(inside, Metric.CoreBusy, "0"), MetricKey(inside, Metric.CoreBusy, "1"), MetricKey(inside, Metric.DiskRead, "sda"),
            MetricKey(inside, Metric.DiskBusy, "sda"), MetricKey(inside, Metric.Temperature, "cpu"), MetricKey(inside, Metric.Temperature, "nvme"))
        assertEquals("2 CPU threads, 1 disk, 2 temperature sensors", engineFinds(keys, null))
        assertEquals("", engineFinds(emptySet(), null))
        assertTrue(engineConnectText(null, "").startsWith("Paired."))
        val away = EngineMetricState(EngineMetricStatus.Unreachable, "0.3.0", "It did not answer.")
        assertEquals("It did not answer.", engineConnectText(away, ""))
    }

    @Test fun aNodeIsWalkedToItsConsole() = runSceneTest {
        val workspace = sampleWorkspace(this)
        val file = Files.createTempFile("engine", ".tar.gz")
        try {
            workspace.state.first { it.overview != null }
            val wire = ServiceWire("RingMASTER/test")
            val bundle = GuestHelperBundle("x86_64", "0.3.0", file, "a".repeat(64), true)
            val hub = EngineHub(GuestHelperPairings(GuestHelperStore(null), NoVault("Test"), wire), wire, { listOf(bundle) })
            val node = engineTargets(workspace.state.value).first()
            val scene = ImageComposeScene(1100, 900, coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) { EngineWalkthrough(hub, workspace, workspace.state.value) {} }
                }
            }
            try {
                var at = 0L
                suspend fun frames(n: Int = 6) { repeat(n) { at += 16_000_000L; scene.render(at).close(); yield(); delay(5) } }
                fun texts() = allNodes(scene).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                fun click(label: String) {
                    val hit = allNodes(scene).firstOrNull { n ->
                        n.config.getOrNull(SemanticsActions.OnClick) != null &&
                            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.equals(label, ignoreCase = true) } == true
                    }
                    assertTrue(assertNotNull(hit, "$label in ${texts()}").config[SemanticsActions.OnClick].action!!.invoke())
                }
                fun shot(name: String) {
                    val dir = System.getenv("RINGMASTER_METRIC_SHOTS")?.takeIf { it.isNotBlank() } ?: return
                    at += 16_000_000L
                    val png = scene.render(at).use { it.encodeToData()!!.bytes }
                    Files.write(Files.createDirectories(Path.of(dir)).resolve("walkthrough-$name.png"), png)
                }
                frames()
                shot("1-where")
                assertTrue(texts().none { it.equals("Continue", ignoreCase = true) })
                click(node.title)
                frames(20)
                assertTrue(texts().any { it.startsWith("It only reads") })
                shot("2-about")
                click("Continue")
                frames()
                shot("3-install")
                assertTrue(texts().any { it.equals("Open its console here", ignoreCase = true) }, texts().toString())
                assertTrue(texts().none { it.startsWith("It only reads") }, "said once")
                click("Back")
                frames()
                assertTrue(texts().any { it.startsWith("It only reads") })
            } finally { scene.close() }
        } finally {
            workspace.close()
            Files.deleteIfExists(file)
        }
    }
}
