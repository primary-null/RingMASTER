package local.ringleader.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import local.ringleader.core.*
import local.ringleader.core.linked.LinkChoice
import local.ringleader.core.linked.LinkMode
import local.ringleader.core.linked.LinkedTrend
import local.ringleader.core.linked.RemoteEndpoint

private const val MANAGER = "https://pdm.example.test:8443"
private const val GIB = 1_073_741_824L

/** The README's linked fleet: an invented Datacenter Manager and three servers, two of them signed in directly. Nothing is asked of a network. */
internal class ReadmeLinkedScene(private val now: Instant) : InventoryGateway, PdmReadGateway {
    private class Row(val name: String, val vm: Boolean, val cpu: Double, val memory: Double, val limit: Int, val tag: String)
    private class Server(val name: String, val origin: String, val pin: String, val first: Int, val rows: List<Row>)
    private val servers = listOf(
        Server("pve-east", "https://192.0.2.10:8006", "aa".repeat(32), 120, listOf(Row("debian-workbench", true, .22, 2.6, 8, "dev"),
            Row("build-runner", true, .61, 9.8, 16, "ci"), Row("dns-service", false, .03, .3, 1, "infra"))),
        Server("pve-west", "https://192.0.2.20:8006", "bb".repeat(32), 210, listOf(Row("database", true, .34, 11.2, 16, "data"),
            Row("web", false, .18, .8, 2, "edge"), Row("gateway", true, .07, .9, 2, "edge"))),
        Server("pve-archive", "https://192.0.2.30:8006", "cc".repeat(32), 300, listOf(Row("media-library", true, .09, 3.1, 8, "media"),
            Row("archive", false, .02, .6, 4, "data"))))
    private var tick = 0
    private var linked: LinkedView? = null

    private fun wave(seed: Int) = sin(tick * (.21 + seed * .037) + seed) * .35 + sin(tick * (.83 + seed * .05) + seed * 2.1) * .18
    /** A counter that only grows, at a rate that rises and falls. */
    private fun carried(seed: Int, rate: Double) = (rate * (tick + 1.6 * sin(tick * .42 + seed) + 2)).toLong()
    private fun guests(origin: String, server: Server, scope: String = "") = server.rows.mapIndexed { n, row ->
        val seed = server.first % 7 + n + 1
        Guest(origin, server.first + n, row.name, server.name, if (row.vm) "VM" else "Container", "running", scope = scope, tags = listOf(row.tag),
            metrics = GuestListMetrics((row.cpu * (1 + wave(seed))).coerceIn(.004, .98), if (row.limit >= 8) 4.0 else 2.0,
                (row.memory * GIB).toLong() + tick, row.limit * GIB, uptimeSeconds = 86_400L * (3 + seed) + tick * 10,
                netIn = carried(seed, 400_000.0 + seed * 90_000), netOut = carried(seed + 3, 120_000.0 + seed * 40_000)))
    }

    override suspend fun overview(connection: Connection): Overview {
        val server = servers.single { it.origin == connection.address }
        return Overview(1, guests(server.origin, server), members = listOf(RecordedMember(server.origin, server.name, "online", null,
            .2 * (1 + wave(server.first % 5)), 16.0, 18 * GIB + tick, 64 * GIB, null, null, 900_000L + tick * 10)))
    }
    override suspend fun details(connection: Connection, guest: Guest) = sampleDetails(guest)
    override suspend fun read(connection: Connection) = PdmFleetDocument("1.1", "1", "", servers.map {
        PdmRemoteRecord(it.name, "pve", endpoints = listOf(RemoteEndpoint(it.origin, it.pin)))
    }, servers.map { PdmResourceGroup(it.name, null, guests(MANAGER, it, it.name), listOf(it.name)) })

    @Composable private fun Window(sessions: Sessions, hub: LinkHub) {
        val all by sessions.state.collectAsState()
        val links = rememberLinkSituations(all.open, hub.store)
        key(all.activeId) {
            val state by all.active.workspace.state.collectAsState()
            val linked = hub.view(links, all.activeId, sessions, {}, {})
            SideEffect { this@ReadmeLinkedScene.linked = linked }
            Column {
                Row(Modifier.fillMaxWidth().background(Tech.Raised).height(32.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Image(AppIcon.small, contentDescription = null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    WordmarkView(Wordmark.HatTip); Spacer(Modifier.weight(1f))
                    WindowControl(WindowGlyph.Minimize) {}; WindowControl(WindowGlyph.Maximize) {}; WindowControl(WindowGlyph.Close) {}
                }
                Row(Modifier.weight(1f)) {
                    NavigationRail(state, "Fleet", "Windows 11", all.active.workspace, initialExpanded = true,
                        sessions = hub.railSessions(links, all.open, all.activeId), activeSession = linked?.fleet?.pdm?.id ?: all.activeId) {}
                    Column(Modifier.weight(1f).fillMaxHeight().padding(16.dp), verticalArrangement = Arrangement.spacedBy(Tech.Space8)) {
                        WorkspaceHeading("Fleet", state, null)
                        HorizontalDivider(color = Tech.Edge)
                        InventoryScreen(state, all.active.workspace, null, "", {}, "All", {}, {}, {},
                            lens = linked?.memory?.lens ?: FleetLens(), linked = linked)
                    }
                }
            }
        }
    }

    suspend fun save(file: File, directory: Path, context: CoroutineContext) {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val sessions = Sessions(scope) { Workspace(scope, this, pdmGateway = this, clock = { now.minusSeconds((SAMPLES - tick) * 10L) }) }
        fun open(origin: String, pin: String, kind: String) {
            val connection = Connection(origin, "demo@pam", "invented-secret", pin, kind)
            sessions.route(connection, null)
            sessions.state.value.active.workspace.connect(connection)
            sessions.state.value.active.workspace.setLive(false)
        }
        open(MANAGER, "dd".repeat(32), PDM_KIND)
        for (server in servers.take(2)) open(server.origin, server.pin, DIRECT_PVE_KIND)
        val hub = LinkHub(LinkStore(directory.resolve("linked-servers.json")))
        hub.store.put(MANAGER, LinkChoice(LinkMode.Linked, asked = servers.map { it.name }.toSet()))
        val scene = ImageComposeScene(1600, 1000, coroutineContext = context) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true, LocalNow provides now) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { Window(sessions, hub) }
                }
            }
        }
        try {
            val trend = LinkedTrend()
            while (tick < SAMPLES) {
                tick++
                sessions.state.value.open.forEach { it.workspace.refresh(force = true) }
                repeat(3) { scene.render(tick * 300_000_000L + it * 50_000_000L).close(); yield() }
                linked?.let { trend.record(it.fleet, now.minusSeconds((SAMPLES - tick) * 10L)) }
            }
            val shown = sessions.state.value.active.workspace
            shown.select(checkNotNull(shown.state.value.overview).guests.first())
            repeat(14) { scene.render(20_000_000_000L + it * 200_000_000L).close(); yield() }
            // The page takes a combined reading every five seconds of real time; these are the same readings on this scene's clock.
            combined(checkNotNull(linked).memory).value = trend.series
            repeat(3) { scene.render(23_000_000_000L + it * 200_000_000L).close(); yield() }
            scene.render(24_000_000_000L).use { file.writeBytes(it.encodeToData()!!.bytes) }
        } finally { scene.close(); sessions.close(); scope.cancel() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun combined(memory: LinkedMemory) =
        LinkedMemory::class.java.getDeclaredField("series\$delegate").apply { isAccessible = true }.get(memory) as MutableState<Series>

    private companion object { const val SAMPLES = 60 }
}
