package local.ringleader.desktop.sitelinks

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import local.ringleader.core.sitelinks.*
import local.ringleader.desktop.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.assertFalse

class SiteLinksPageTest {
    private val now = Instant.parse("2026-12-20T00:00:00Z")
    private val probe = Link("branch.example.test", "Router → Netwatch target", Signal.ProbeUp, delayMs = 42.0, lossPercent = 6.0)
    private val data = mapOf(
        Source.Router to Snapshot(listOf(
            Report("Netwatch", listOf(probe), at = now.minusSeconds(6)),
            Report("WireGuard", listOf(Link("east", "Router → wg0", Signal.Handshake, now.minusSeconds(53))), at = now.minusSeconds(3)),
        )),
        Source.Tailnet to Snapshot(listOf(Report("Peers", listOf(Link("west", "This computer → direct", Signal.PeerActive)),
            at = now.minusSeconds(90)))),
        Source.Sdn to Snapshot(listOf(Report("WireGuard status", problem = Problem.Unsupported, at = now))),
    )

    @Test fun detailsAndSetupOpenWithoutContactingAnything() = runSceneTest {
        for (width in listOf(900, 1600)) {
        val scene = ImageComposeScene(width, 1200, Density(1f, 1.5f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) { SiteLinksContent(data, now) { Text("Offline setup") } }
        }
        try {
            val ui = CreateScene(scene)
            ui.frames()
            ui.text("▲ Poor")
            ui.text("Delay 42 ms · Loss 6%")
            ui.click("branch.example.test")
            ui.text("Details")
            ui.click("MikroTik setup")
            ui.text("Offline setup")
        } finally { scene.close() }
        }
    }

    @Test fun ordinaryRouterPortsAreCountedNotListedAsDown() = runSceneTest {
        val ports = Report("Interfaces", listOf(Link("ether1", "Router → WAN interface", Signal.Running, wan = true),
            Link("ether5", "Router interface", Signal.Stopped), Link("ether6", "Router interface", Signal.Disabled)), at = now)
        assertEquals("MikroTik · 2 other router interfaces not shown", uplinkNote(ports))
        assertNull(uplinkNote(ports.copy(links = ports.links.take(1))))
        assertEquals(Health.Unknown, health(ports.links.last(), now, now).state)
        val scene = ImageComposeScene(1200, 1200, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) { SiteLinksContent(mapOf(Source.Router to Snapshot(listOf(ports))), now) {} }
        }
        try {
            val ui = CreateScene(scene)
            ui.frames()
            ui.text("● Good")
            assertFailsWith<Throwable> { ui.text("× Down") }
        } finally { scene.close() }
    }

    private fun tailnet(idle: Int, offline: Int = 0, at: Instant = now.minusSeconds(3)) = Report("Peers", buildList {
        add(Link("garage-camera", "This computer → Key expired", Signal.KeyExpired))
        add(Link("office-nas", "This computer → direct", Signal.PeerActive))
        repeat(idle) { add(Link("device-${100 + it}", "This computer → Idle", Signal.PeerOnlineIdle)) }
        repeat(offline) { add(Link("laptop-$it", "This computer → Offline at control server", Signal.PeerOffline)) }
    }, at = at)

    private fun page(report: Report, check: suspend (CreateScene) -> Unit) = runSceneTest {
        val scene = ImageComposeScene(1200, 1400, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) { SiteLinksContent(mapOf(Source.Tailnet to Snapshot(listOf(report))), now) {} }
        }
        try { CreateScene(scene).let { it.frames(); check(it) } } finally { scene.close() }
    }

    private fun CreateScene.shows(text: String) = runCatching { text(text) }.isSuccess

    @Test fun aLongIdleListFoldsAndCanBeSearched() = page(tailnet(idle = 530, offline = 4)) { ui ->
        val order = listOf("Needs attention", "garage-camera", "Active now", "4 offline", "530 online and idle")
            .map { ui.text(it).boundsInWindow.top }
        assertEquals(order.sorted(), order)
        assertFalse(ui.shows("device-100"))
        assertFalse(ui.shows("laptop-0"))
        ui.click("530 online and idle")
        ui.text("device-100")
        ui.type("device-512")
        ui.text("device-512")
        assertFalse(ui.shows("device-100"))
        ui.click("device-512")
        ui.text("Details")
        ui.click("530 online and idle")
        assertFalse(ui.shows("Details"), "a folded list hides the open card")
    }

    @Test fun aShortIdleListStaysOpen() = page(tailnet(idle = 10)) { ui ->
        ui.text("device-100")
        ui.text("device-109")
        assertFalse(ui.shows("Everything else"))
    }

    @Test fun aSourceThatStoppedAnsweringIsOneLine() = page(tailnet(idle = 530, at = now.minusSeconds(120))) { ui ->
        ui.text("532 Tailscale links are out of date")
        assertFalse(ui.shows("device-100"))
        assertFalse(ui.shows("Active now"))
    }

    @Test fun aFilterShowsOneGroupAndEveryLinkIsCounted() = page(tailnet(idle = 530, offline = 4)) { ui ->
        for (chip in listOf("All 536", "Attention 1", "Active 1", "Offline 4", "Idle 530")) ui.text(chip)
        ui.click("Offline 4")
        ui.text("laptop-3")
        assertFalse(ui.shows("garage-camera"))
        ui.click("All 536")
        ui.text("garage-camera")
    }

    @Test fun devicesWithOneNameOpenSeparately() {
        val twin = Link("printer", "This computer → Idle", Signal.PeerOnlineIdle)
        page(Report("Peers", listOf(twin, twin), at = now)) { ui ->
            fun printers() = ui.nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "printer" } == true }
            fun tops() = printers().map { it.boundsInWindow.top }.filter { it > ui.text("Links").boundsInWindow.top }
            assertEquals(2, tops().size)
            val second = printers().last().boundsInWindow.center
            for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) ui.scene.sendPointerEvent(type, second)
            ui.frames()
            assertEquals(2, tops().size)
            assertEquals(tops().last(), ui.text("Details").boundsInWindow.top, "the second one opened, not the first")
        }
    }

    /** RINGMASTER_SITE_LINKS_SHOTS is opt-in. The scene uses only the made-up readings above. */
    @Test fun pictures() = runSceneTest {
        val out = System.getenv("RINGMASTER_SITE_LINKS_SHOTS")?.let(::File) ?: return@runSceneTest
        out.mkdirs()
        try {
            for (theme in listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack, ThemeMode.HighContrast)) {
                Appearance.preview(theme)
                for (width in listOf(900, 1600)) {
                    val scene = ImageComposeScene(width, 1000, Density(1f, if (width == 900) 1.5f else 1f), coroutineContext = coroutineContext) {
                        MaterialTheme(colorScheme = ringColors) {
                            Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                                SiteLinksContent(data, now) { Text("Offline setup") }
                            }
                        }
                    }
                    try {
                        CreateScene(scene).frames()
                        scene.render(350_000_000).use { File(out, "links-$theme-$width.png").writeBytes(it.encodeToData()!!.bytes) }
                    } finally { scene.close() }
                    for (open in listOf(false, true)) {
                        val busy = data + (Source.Tailnet to Snapshot(listOf(tailnet(530, 4))))
                        val many = ImageComposeScene(width, 1300, Density(1f, if (width == 900) 1.5f else 1f), coroutineContext = coroutineContext) {
                            MaterialTheme(colorScheme = ringColors) {
                                Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { SiteLinksContent(busy, now) {} }
                            }
                        }
                        try {
                            val ui = CreateScene(many)
                            ui.frames()
                            if (open) ui.click("530 online and idle")
                            many.render(900_000_000).use {
                                File(out, "many-$theme-$width${if (open) "-open" else ""}.png").writeBytes(it.encodeToData()!!.bytes)
                            }
                        } finally { many.close() }
                    }
                }
            }
        } finally { Appearance.preview(false) }
    }
}
