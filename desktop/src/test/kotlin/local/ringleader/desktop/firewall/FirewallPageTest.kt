package local.ringleader.desktop.firewall

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.Guest
import local.ringleader.core.PDM_KIND
import local.ringleader.core.firewall.*
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.ringColors
import kotlin.test.*

class FirewallPageTest {
    @Test fun pdmUsesDifferentPageAndNeverReadsPve() {
        val source = Fixture()
        val pdm = render(900, 480, 1.5f) { FirewallPage(PDM_KIND, source, listOf(example), listOf(example.node)) }
        val disconnected = render(900, 480, 1.5f) { FirewallPage(DIRECT_PVE_KIND, null, emptyList(), emptyList()) }
        assertFalse(pdm.contentEquals(disconnected))
        assertEquals(0, source.calls)
    }

    @Test fun directPageReadsExampleConfiguration() {
        val source = Fixture()
        val image = render(900, 700, 1.5f) { FirewallPage(DIRECT_PVE_KIND, source, listOf(example), listOf(example.node)) }
        assertTrue(image.isNotEmpty())
        assertEquals(setOf("datacenter", "node", "guest"), source.reads)
    }

    /** RINGMASTER_FIREWALL_SHOTS=<folder> renders example-only captures at both supported widths. */
    @Test fun shots() {
        val directory = System.getenv("RINGMASTER_FIREWALL_SHOTS")?.let(::File) ?: return
        directory.mkdirs()
        try {
            for (theme in listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack, ThemeMode.HighContrast)) {
                Appearance.preview(theme)
                for (width in listOf(900, 1600)) {
                    val source = Fixture()
                    val image = render(width, 900, if (width == 900) 1.5f else 1f) {
                        FirewallPage(DIRECT_PVE_KIND, source, listOf(example), listOf(example.node))
                    }
                    File(directory, "firewall-${theme.name.lowercase()}-$width.png").writeBytes(image)
                }
            }
        } finally { Appearance.preview(false) }
    }

    private fun render(width: Int, height: Int, scale: Float, content: @Composable () -> Unit): ByteArray {
        val scene = ImageComposeScene(width, height, Density(1f, scale)) {
            MaterialTheme(colorScheme = ringColors) {
                Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                    Box(Modifier.fillMaxSize().padding(16.dp)) { content() }
                }
            }
        }
        try {
            repeat(3) { i -> scene.render(i * 16_000_000L).close() }
            return scene.render(64_000_000L).use { assertNotNull(it.encodeToData()).bytes }
        } finally { scene.close() }
    }

    private class Fixture : FirewallSource {
        var calls = 0
        val reads = linkedSetOf<String>()
        private fun <T> reading(value: T): FirewallRead<T> { calls++; return FirewallRead(value, Instant.now()) }
        override fun refresh() = Unit
        override suspend fun datacenter(): DatacenterFirewall {
            reads += "datacenter"
            return DatacenterFirewall(reading(FirewallOptions(true)), reading(emptyList()), reading(emptyList()), FirewallObjects(), reading(emptyMap()))
        }
        override suspend fun node(name: String): NodeFirewall {
            reads += "node"
            return NodeFirewall(reading(FirewallOptions(false)), reading(emptyList()))
        }
        override suspend fun guest(guest: Guest): GuestFirewall {
            reads += "guest"
            val cards = listOf(FirewallCard("net0", true), FirewallCard("net1", false))
            return GuestFirewall(reading(FirewallOptions(true)), reading(cards), reading(emptyList()))
        }
        override suspend fun guestObjects(guest: Guest) = FirewallObjects()
    }

    private val example = Guest("https://cluster.example.test:8006", 100, "Example web", "node-example-test", "VM", "running")
}

