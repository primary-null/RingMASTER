package local.ringleader.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import local.ringleader.core.Guest
import local.ringleader.core.OpenSession
import local.ringleader.core.ResourceId
import local.ringleader.core.ScanHit
import local.ringleader.core.ScanKind
import local.ringleader.core.Series
import local.ringleader.core.Sessions
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.linked.LinkSituation
import local.ringleader.core.linked.LinkedFleet
import local.ringleader.core.linked.LinkedServer
import local.ringleader.core.linked.LinkedTrend
import local.ringleader.core.linked.linkSituations
import local.ringleader.core.linked.sessionViews

/** What the Fleet page keeps for a linked fleet while the connection in view changes under it. */
@Stable internal class LinkedMemory(store: FleetViewStore? = null) {
    val lens = FleetLens(store)
    val search = mutableStateOf("")
    val filter = mutableStateOf("All")
    val list = LazyListState()
    val clicks = RowClicks()
    val order = SteadyGuestOrder()
    private val trend = LinkedTrend()
    var series by mutableStateOf(Series())
        private set

    init { lens.restart().let { search.value = it.search; filter.value = it.status } }

    fun record(fleet: LinkedFleet) { series = trend.record(fleet, Instant.now()) }
}

/** The linked fleet as the Fleet page shows it. Acting on a guest first brings its own connection into view. */
internal class LinkedView(
    val fleet: LinkedFleet, val inView: Long, val memory: LinkedMemory, private val sessions: Sessions,
    private val onOpen: (FleetRequest) -> Unit = {}, val onSettings: () -> Unit = {}, val onSignIn: (LinkedServer) -> Unit = {},
) {
    val label: String get() = "${fleet.servers.size} servers"

    fun shown(state: WorkspaceState): WorkspaceState = state.copy(overview = fleet.overview,
        history = fleet.history.copy(cluster = memory.series, nodes = state.history.nodes),
        stale = fleet.servers.isNotEmpty() && fleet.servers.all { it.old })

    fun workspaceOf(resource: ResourceId): Workspace? = fleet.serverOf(resource)?.let { server ->
        sessions.state.value.open.firstOrNull { it.id == server.owner.id }?.workspace
    }

    fun select(guest: Guest) {
        val server = fleet.serverOf(guest.resource) ?: return
        bring(server)?.select(guest)
    }

    fun selectNode(server: LinkedServer, node: String) { bring(server)?.selectMember(node) }

    /** True when [guest] belongs to a connection that was not in view: it opens once that one is. */
    fun openElsewhere(guest: Guest): Boolean {
        val owner = fleet.serverOf(guest.resource)?.owner ?: return false
        if (owner.id == inView) return false
        select(guest)
        onOpen(FleetRequest(guest.resource, guestOpenTab(guest), System.nanoTime()))
        return true
    }

    fun setLive(on: Boolean) = each { it.workspace.setLive(on) }
    fun refresh() = each { it.workspace.refresh(force = true) }
    private fun each(action: (OpenSession) -> Unit) = sessions.state.value.open.filter { it.id in fleet.sessions }.forEach(action)

    private fun bring(server: LinkedServer): Workspace? {
        val owner = sessions.state.value.open.firstOrNull { it.id == server.owner.id } ?: return null
        sessions.show(owner.id)
        return owner.workspace
    }
}

/** The saved choices, what each linked fleet remembers, and which settings dialog is open. */
@Stable internal class LinkHub(val store: LinkStore = LinkStore()) {
    private val memories = mutableMapOf<Long, LinkedMemory>()
    /** The Datacenter Manager address whose settings are open. */
    var settings by mutableStateOf<String?>(null)

    fun view(links: List<LinkSituation>, inView: Long, sessions: Sessions, onOpen: (FleetRequest) -> Unit, onSignIn: (LinkedServer) -> Unit): LinkedView? {
        memories.keys.retainAll(links.filter { it.fleet != null }.map { it.pdm.id }.toSet())
        val link = links.firstOrNull { it.fleet?.sessions?.contains(inView) == true } ?: return null
        val memory = memories.getOrPut(link.pdm.id) { LinkedMemory(FleetViewStore()) }
        return LinkedView(checkNotNull(link.fleet), inView, memory, sessions, onOpen, { settings = link.pdm.state.address }, onSignIn)
    }

    /** The rail lists a linked fleet once, as its Datacenter Manager. What is in view is always listed. */
    fun railSessions(links: List<LinkSituation>, open: List<OpenSession>, inView: Long): List<OpenSession> {
        val inFleet = links.filter { it.fleet != null }.flatMap { it.covered }.toSet()
        val overviewOnly = links.filter { it.fleet == null }.flatMap { it.covered }.toSet() - inView
        return open.filter { it.id !in inFleet && it.id !in overviewOnly }
    }
}

internal val LocalLinkHub = staticCompositionLocalOf<LinkHub?> { null }

/** Follows every open connection. Without a Datacenter Manager among them the answer stays empty and nothing recomposes. */
@Composable internal fun rememberLinkSituations(open: List<OpenSession>, store: LinkStore): List<LinkSituation> {
    val choices = store.choices
    val ids = open.map { it.id }
    val state = remember(ids, choices) { mutableStateOf(linkSituations(sessionViews(open), choiceOf = store::of)) }
    LaunchedEffect(state) {
        combine(open.map { it.workspace.state }) { }.conflate().collect { state.value = linkSituations(sessionViews(open), choiceOf = store::of) }
    }
    return state.value
}

/**
 * When a server is lost its guests are shown by Datacenter Manager, and the selection moves with them; it moves back
 * when the server is. Not while the guest's own page is open: that page says itself that its connection is gone.
 */
@Composable internal fun LinkedFollow(view: LinkedView, selected: Guest?, pageOpen: Boolean) {
    val next = if (selected == null || pageOpen) null else view.fleet.successor(view.inView, selected)
    LaunchedEffect(next?.resource) { if (next != null) view.select(next) }
    LaunchedEffect(view.fleet) { view.memory.record(view.fleet) }
}

/** Where to sign in to a server Datacenter Manager knows, with the certificate it trusts there offered for approval. */
internal fun serverSignIn(server: LinkedServer): ScanHit? {
    val endpoint = server.remote.endpoints.firstOrNull() ?: return null
    val uri = URI(endpoint.origin)
    return ScanHit(uri.host, if (uri.port == -1) 443 else uri.port, true, ScanKind.PVE, title = server.scope, fingerprint = endpoint.pin)
}
