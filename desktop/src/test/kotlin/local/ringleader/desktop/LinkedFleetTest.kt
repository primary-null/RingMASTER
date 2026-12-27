@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import local.ringleader.core.*
import local.ringleader.core.linked.LinkChoice
import local.ringleader.core.linked.LinkMode
import local.ringleader.core.linked.RemoteEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Datacenter Manager and two servers in one fleet, from the question to a lost server. RINGMASTER_VIEW_SHOTS=<folder> also writes pictures. */
class LinkedFleetTest {
    private val gib = 1_073_741_824L
    private val pdm = "https://pdm.example.test:8443"
    private val east = "https://192.0.2.10:8006"
    private val west = "https://192.0.2.20:8006"
    private val pins = mapOf(east to "aa".repeat(32), west to "bb".repeat(32), pdm to "dd".repeat(32))
    private val names = mapOf(
        "pve-east" to listOf("build-runner", "dns-service"), "pve-west" to listOf("database-primary", "gateway"), "pve-archive" to listOf("media-library"),
    )

    private fun guests(origin: String, server: String, scope: String = "") = names.getValue(server).mapIndexed { n, name ->
        Guest(origin, 100 + n, name, server, if (n == 1) "Container" else "VM", "running", scope = scope,
            metrics = GuestListMetrics(.12 + n * .3, 4.0, (2 + n) * gib, 8 * gib, uptimeSeconds = 86_400))
    }

    private inner class Servers : InventoryGateway, PdmReadGateway {
        var westDown = false
        override suspend fun overview(connection: Connection): Overview {
            val name = if (connection.address == east) "pve-east" else "pve-west"
            if (westDown && name == "pve-west") throw IOException("The server did not answer.")
            return Overview(1, guests(connection.address, name), members = listOf(
                RecordedMember(connection.address, name, "online", null, .31, 16.0, 12 * gib, 64 * gib, null, null, 900_000)))
        }
        override suspend fun details(connection: Connection, guest: Guest) = sampleDetails(guest)
        override suspend fun read(connection: Connection) = PdmFleetDocument("1.1", "1", "", names.keys.map { name ->
            val origin = when (name) { "pve-east" -> east; "pve-west" -> west; else -> "https://192.0.2.30:8006" }
            PdmRemoteRecord(name, "pve", endpoints = listOf(RemoteEndpoint(origin, pins[origin] ?: "cc".repeat(32))))
        }, names.keys.map { PdmResourceGroup(it, null, guests(pdm, it, it), listOf(it)) })
    }

    private class Bench(val sessions: Sessions, val hub: LinkHub, val scene: ImageComposeScene, val shots: File?) {
        private var time = 0L
        suspend fun settle(name: String? = null) {
            repeat(14) { time += 50_000_000L; scene.render(time).close(); yield() }
            if (name != null && shots != null) scene.render(time).use { File(shots, "linked-$name.png").writeBytes(it.encodeToData()!!.bytes) }
        }
        private fun nodes(): List<SemanticsNode> = buildList {
            fun visit(node: SemanticsNode) { add(node); node.children.forEach(::visit) }
            scene.semanticsOwners.forEach { visit(it.unmergedRootSemanticsNode) }
        }
        private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        fun texts() = nodes().map { it.words() }.filter { it.isNotEmpty() }
        /** Where [text] stands in the list. A guest is also named in the summary above it and in the Inspector beside it. */
        fun rows(text: String) = nodes().filter { it.words() == text && it.boundsInWindow.top > 260 && it.boundsInWindow.left < 1000 }
        suspend fun click(text: String) {
            val row = rows(text).firstOrNull() ?: nodes().firstOrNull { it.words() == text }
            val at = assertNotNull(row, "'$text' is not on screen: ${texts()}").boundsInWindow.center
            listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release).forEach { scene.sendPointerEvent(it, at) }
            settle()
        }
        val active get() = sessions.state.value.active.workspace.state.value
    }

    @Composable private fun Window(sessions: Sessions, hub: LinkHub) {
        val all by sessions.state.collectAsState()
        val links = rememberLinkSituations(all.open, hub.store)
        key(all.activeId) {
            val state by all.active.workspace.state.collectAsState()
            val linked = hub.view(links, all.activeId, sessions, {}, {})
            Row(Modifier.fillMaxSize()) {
                NavigationRail(state, "Fleet", "Test", all.active.workspace, initialExpanded = true, sessions = hub.railSessions(links, all.open, all.activeId),
                    activeSession = linked?.fleet?.pdm?.id ?: all.activeId) {}
                Column(Modifier.weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinkPrompts(hub, links, "Fleet")
                    InventoryScreen(state, all.active.workspace, null, "", {}, "All", {}, {}, {}, lens = linked?.memory?.lens ?: FleetLens(), linked = linked)
                }
            }
        }
    }

    private fun bench(servers: Servers = Servers(), text: Float = 1f, block: suspend (Bench) -> Unit) = runSceneTest {
        val directory = Files.createTempDirectory("linked-fleet")
        val home = System.getProperty("user.home")
        System.setProperty("user.home", directory.toString())
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        // A minute behind, so a failed reading counts as a lost server at once.
        val sessions = Sessions(scope) { Workspace(scope, servers, pdmGateway = servers, clock = { Instant.now().minusSeconds(60) }) }
        val realClock = rowClickClock
        var clicks = 0L
        rowClickClock = { clicks += 60_000; clicks }
        fun open(origin: String, kind: String) {
            val connection = Connection(origin, "root@pam", "test-secret-value", pins.getValue(origin), kind)
            sessions.route(connection, null)
            sessions.state.value.active.workspace.connect(connection)
            sessions.state.value.active.workspace.setLive(false)
        }
        open(east, DIRECT_PVE_KIND); open(west, DIRECT_PVE_KIND); open(pdm, PDM_KIND)
        val hub = LinkHub(LinkStore(directory.resolve("linked-servers.json")))
        val scene = ImageComposeScene(1440, 940, Density(1f, text), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { Window(sessions, hub) }
                }
            }
        }
        try {
            block(Bench(sessions, hub, scene, System.getenv("RINGMASTER_VIEW_SHOTS")?.let(::File)?.apply { mkdirs() }).also { it.settle() })
        } finally {
            rowClickClock = realClock; scene.close(); sessions.close(); scope.cancel()
            System.setProperty("user.home", home); directory.toFile().deleteRecursively()
        }
    }

    @Test fun linkingGivesOneFleetAndEveryGuestActsThroughItsOwnServer() = bench { b ->
        b.settle("question")
        assertTrue("SAME SERVERS FOUND" in b.texts() && "address and certificate match" in b.texts(), "${b.texts()}")
        assertEquals(3, b.hub.railSessions(emptyList(), b.sessions.state.value.open, 1).size)
        b.click("LINK THEM"); b.settle("fleet")
        val words = b.texts()
        assertFalse("SAME SERVERS FOUND" in words)
        names.values.flatten().forEach { name -> assertEquals(1, b.rows(name).size, "$name is listed once") }
        assertEquals(2, words.count { it == "SIGNED IN" }); assertEquals(1, words.count { it == "VIEW ONLY" })
        assertTrue("SIGN IN TO USE THIS SERVER" in words && VIA_DATACENTER in words, "$words")
        b.click("gateway")
        assertEquals(west, b.active.address); assertEquals("gateway", b.active.selected?.name)
        b.settle("guest")
        assertTrue("SHUT DOWN" in b.texts(), "a guest of a signed-in server has its power actions: ${b.texts()}")
        b.click("media-library")
        assertEquals(PDM_KIND, b.active.kind); assertEquals("pve-archive", b.active.selected?.scope)
        assertEquals(3, b.sessions.state.value.open.size, "nothing is disconnected by moving through the fleet")
    }

    @Test fun aLostServerKeepsItsGuestsAndTheSelectionComesBack() {
        val servers = Servers()
        bench(servers) { b ->
            b.click("LINK THEM"); b.click("database-primary")
            assertEquals(west, b.active.address)
            val direct = b.sessions.state.value.active.workspace
            servers.westDown = true; direct.refresh(force = true)
            b.settle(); b.settle("lost")
            assertTrue("CONNECTION LOST" in b.texts() && LINK_LOST in b.texts(), "${b.texts()}")
            assertEquals(PDM_KIND, b.active.kind); assertEquals("database-primary", b.active.selected?.name)
            servers.westDown = false; direct.refresh(force = true)
            b.settle(); b.settle()
            assertEquals(west, b.active.address); assertEquals("database-primary", b.active.selected?.name)
            assertFalse("CONNECTION LOST" in b.texts())
        }
    }

    @Test fun keepingSeparateChangesNothingAndTheSettingsTakeItBack() = bench { b ->
        b.click("KEEP SEPARATE")
        assertEquals(LinkMode.Separate, b.hub.store.of(pdm).mode)
        assertFalse("SAME SERVERS FOUND" in b.texts() || "LINKED FLEET" in b.texts())
        b.hub.settings = pdm; b.settle("settings-separate")
        b.click("Linked"); b.settle("settings")
        assertEquals(LinkMode.Linked, b.hub.store.of(pdm).mode)
        assertTrue("PER SERVER" in b.texts(), "${b.texts()}")
        b.click("DONE"); b.settle()
        assertTrue("LINKED FLEET" in b.texts())
    }

    @Test fun theQuestionAndTheFleetFitLargeText() = bench(text = 1.5f) { b -> b.settle("question-large"); b.click("LINK THEM"); b.settle("fleet-large") }

    @Test fun choicesAreKeptAndANewerFileIsLeftAlone() {
        val directory = Files.createTempDirectory("link-store"); val file = directory.resolve("linked-servers.json")
        try {
            val choice = LinkChoice(LinkMode.Linked, setOf("lab"), setOf("lab", "pve-east"), mapOf("pve-east" to setOf(east)))
            LinkStore(file).put(pdm, choice)
            assertEquals(choice, LinkStore(file).of(pdm))
            assertNull(LinkStore(file).of(east).mode)
            Files.writeString(file, "{broken")
            val broken = LinkStore(file)
            broken.put(pdm, choice)
            assertEquals("{broken", Files.readString(file)); assertEquals(choice, broken.of(pdm))
        } finally { directory.toFile().deleteRecursively(); SaveStatus.dismiss() }
    }

    @Test fun aShortWindowClosesTheRailsRowsUp() {
        assertEquals(40, railItemHeight(1_040f, 15, 160)); assertEquals(32, railItemHeight(600f, 15, 160)); assertEquals(36, railItemHeight(708f, 15, 160))
    }
}
