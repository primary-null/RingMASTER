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
                }
            }
        } finally { Appearance.preview(false) }
    }
}
