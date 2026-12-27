package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.FleetHistory
import local.ringleader.core.Guest
import local.ringleader.core.PDM_KIND
import local.ringleader.core.WorkspaceState
import local.ringleader.core.linked.LinkHealth
import local.ringleader.core.linked.LinkMode
import local.ringleader.core.linked.LinkProof
import local.ringleader.core.linked.LinkSituation
import local.ringleader.core.linked.LinkedServer
import local.ringleader.core.linked.ServerMatch

internal const val VIA_DATACENTER = "via Datacenter Mgr"
internal const val LINK_LOST = "Showing Datacenter Manager's readings. Buttons are back when the server is."
private const val LINK_OLD = "Datacenter Manager's readings are out of date."

/** Above the linked fleet: what it is made of, and its settings. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun LinkedBar(view: LinkedView) = FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
    val servers = view.fleet.servers.filter { it.remote.product != "pbs" }
    val signedIn = servers.count { it.health == LinkHealth.SignedIn }
    SectionLabel("Linked fleet", suffix = "$signedIn of ${servers.size} signed in")
    val down = view.fleet.pdm.state.stale
    if (down) AttentionTag("Datacenter Manager not answering") else TechTag("Datacenter Manager also connected", Tech.Chart)
    MiniAction("Linked servers…", onClick = view.onSettings)
}

/** Every server once. Signed-in servers show their own nodes and readings; the others show Datacenter Manager's. */
internal fun LazyListScope.linkedGroups(
    view: LinkedView, guests: List<Guest>, narrowed: Boolean, selectedNode: String?, order: (String, List<Guest>) -> List<Guest>,
    row: @Composable LazyItemScope.(guest: Guest, server: LinkedServer) -> Unit,
) = view.fleet.servers.forEach { server ->
    val members = guests.filter { view.fleet.serverOf(it.resource)?.scope == server.scope }
    if (members.isEmpty() && narrowed && server.health == LinkHealth.SignedIn) return@forEach
    item(key = "server:${server.scope}") { ServerHeader(view, server, members.size, narrowed) }
    if (server.remote.product == "pbs") return@forEach
    if (server.health == LinkHealth.SignedIn) members.groupBy { it.node }.entries.sortedBy { it.key }.forEach { (node, own) ->
        item(key = "node:${server.scope}:$node") {
            NodeHeaderRow(node, own.size, server.members.firstOrNull { it.name == node }, server.owner.state.history.nodes[node],
                server.owner.id == view.inView && selectedNode == node) { view.selectNode(server, node) }
        }
        items(order("server:${server.scope}:$node", own), key = { it.resource }) { row(it, server) }
    } else nodeGroups(server.scope, members, order) { row(it, server) }
}

/** The rows of a linked fleet appear at once: the list is rebuilt whenever another server comes into view. */
@Composable internal fun LazyItemScope.LinkedGuestRow(
    guest: Guest, server: LinkedServer, selected: Guest?, onSelect: (Guest) -> Unit, history: FleetHistory,
) = GuestRow(guest, selected, server.old, onSelect, history.guests[guest.resource], modifier = rowPlacement(),
    via = server.health != LinkHealth.SignedIn)

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ServerHeader(view: LinkedView, server: LinkedServer, count: Int, narrowed: Boolean) = Column(
    Modifier.fillMaxWidth().background(Tech.Raised.copy(alpha = .55f)).padding(horizontal = 10.dp, vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp)) {
    val backup = server.remote.product == "pbs"
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        Text(server.scope, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Tech.Ink, maxLines = 1)
        when {
            backup -> NeutralTag("Backup server")
            server.health == LinkHealth.SignedIn -> HealthyTag("Signed in")
            server.health == LinkHealth.Lost -> AttentionTag("Connection lost")
            else -> TechTag("View only", Tech.Chart)
        }
        if (!backup) Text(if (count == 1) "1 guest" else "$count guests", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted, maxLines = 1)
        if (!backup && server.health == LinkHealth.ViewOnly && server.remote.endpoints.isNotEmpty()) {
            MiniAction("Sign in to use this server") { view.onSignIn(server) }
        }
    }
    val note = when {
        server.old && server.health != LinkHealth.SignedIn -> listOfNotNull(LINK_OLD, server.remote.error).joinToString(" ")
        server.remote.error != null -> server.remote.error
        server.health == LinkHealth.Lost -> LINK_LOST
        else -> null
    }
    if (note != null) Text(note, color = Tech.Caution, fontSize = Tech.Label, maxLines = 3, overflow = TextOverflow.Ellipsis)
    if (backup) Text("Listed only. RingMASTER does not connect to this remote.", color = Tech.Muted, fontSize = Tech.Label)
    else if (count == 0 && !server.old) NoGuests(narrowed)
}

/** The question for new matches on the pages where it matters, and the settings dialog when it is open. */
@Composable internal fun LinkPrompts(hub: LinkHub, links: List<LinkSituation>, page: String) {
    if (page == "Fleet" || page == "Desk") links.filter { it.question.isNotEmpty() }.forEach { link ->
        val origin = link.pdm.state.address
        LinkQuestion(link, onLink = { hub.store.put(origin, hub.store.of(origin).link(link.question)) },
            onSeparate = { hub.store.put(origin, hub.store.of(origin).keepSeparate(link.question)) })
    }
    val open = hub.settings ?: return
    val link = links.firstOrNull { it.pdm.state.address == open }
    if (link != null) LinkSettings(hub.store, link) { hub.settings = null }
}

@Composable internal fun LinkQuestion(link: LinkSituation, onLink: () -> Unit, onSeparate: () -> Unit) = TechPanel(Modifier.fillMaxWidth(), rail = Tech.Amber) {
    SectionLabel("Same servers found")
    val known = link.question.map { it.scope }.distinct()
    val count = if (known.size == 1) "a server" else "${known.size} servers"
    Text("Datacenter Manager also manages $count you're already signed in to. Link them and each guest is listed once.",
        Modifier.padding(top = 6.dp, bottom = 4.dp), fontSize = 13.sp, color = Tech.Ink)
    link.question.forEach { ServerLine(it.scope, it.proof.label, if (it.proof == LinkProof.Address) Tech.Caution else Tech.Green) }
    val matched = link.matches.map(ServerMatch::scope).toSet()
    link.pdm.state.overview?.remotes.orEmpty().filter { it.product == "pve" && it.scope !in matched }
        .forEach { ServerLine(it.scope, "no sign-in yet, will be view-only", Tech.Muted) }
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        MiniAction("Link them", primary = true, onClick = onLink)
        MiniAction("Keep separate", onClick = onSeparate)
        Text("You can change this later in the connection's settings.", Modifier.weight(1f), fontSize = 11.sp, color = Tech.Muted)
    }
}

@Composable private fun ServerLine(name: String, note: String, tint: androidx.compose.ui.graphics.Color) =
    Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Tech.Ink, maxLines = 1)
        Text(note, Modifier.weight(1f), fontSize = 12.sp, color = tint, maxLines = 2)
    }

/** On the Desk, beside an open Datacenter Manager connection. */
@Composable internal fun LinkSettingsAction(state: WorkspaceState) {
    val hub = LocalLinkHub.current ?: return
    if (state.kind == PDM_KIND && state.overview != null) MiniAction("Use with my servers…") { hub.settings = state.address }
}

/** "Use with my servers": one choice for the connection, and when linked, one per server. */
@Composable internal fun LinkSettings(store: LinkStore, link: LinkSituation, onClose: () -> Unit) {
    val origin = link.pdm.state.address
    val choice = store.of(origin)
    val matched = link.matches.map(ServerMatch::scope).toSet()
    TechDialog("Use with my servers", onClose, width = 560.dp, subtitle = "How this Datacenter Manager works together with the servers you sign in to",
        dismiss = Dismiss.Light, actions = { TechAction("Done", active = true, onClick = onClose) }) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LinkMode.entries.forEach { mode ->
                ModeRow(mode, (choice.mode ?: LinkMode.Separate) == mode) { store.put(origin, choice.copy(mode = mode, asked = choice.asked + matched)) }
            }
            if (choice.mode == LinkMode.Linked) {
                SectionLabel("Per server", Modifier.padding(top = 8.dp))
                link.pdm.state.overview?.remotes.orEmpty().filter { it.product == "pve" }.forEach { remote ->
                    val proof = link.matches.firstOrNull { it.scope == remote.scope }?.proof
                    PerServer(remote.scope, proof?.label ?: "no sign-in open", remote.scope !in choice.separate) { on ->
                        store.put(origin, choice.copy(separate = if (on) choice.separate - remote.scope else choice.separate + remote.scope))
                    }
                }
            }
        }
    }
}

@Composable private fun ModeRow(mode: LinkMode, active: Boolean, onClick: () -> Unit) = Column(
    Modifier.fillMaxWidth().border(1.dp, if (active) Tech.Amber else Tech.Edge, Tech.Control)
        .background(if (active) Tech.AmberWash else Tech.Panel, Tech.Control)
        .semantics { selected = active }.clickable(role = Role.RadioButton, onClick = onClick).padding(10.dp)) {
    Text(mode.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (active) Tech.Amber else Tech.Ink)
    Text(mode.help, fontSize = 12.sp, color = Tech.Muted)
}

@Composable private fun PerServer(name: String, note: String, linked: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Tech.Ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(note, fontSize = 11.sp, color = Tech.Muted)
        }
        MiniAction("Linked", primary = linked) { onChange(true) }
        MiniAction("Keep separate", primary = !linked) { onChange(false) }
    }
