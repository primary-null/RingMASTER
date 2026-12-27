package local.ringleader.desktop.firewall

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import kotlinx.coroutines.*
import local.ringleader.core.Guest
import local.ringleader.core.PDM_KIND
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.firewall.*
import local.ringleader.core.pveNodeNameOrNull
import local.ringleader.desktop.*

private const val guestBatch = 6

/** Use one [FirewallSession] for each open direct connection, including when the page is left and reopened. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FirewallPage(kind: String, session: FirewallSource?, guests: List<Guest>, nodes: List<String>, modifier: Modifier = Modifier) {
    if (kind == PDM_KIND) {
        TechPanel(modifier.fillMaxWidth()) {
            SectionLabel("Firewall")
            FirewallText("Open the cluster directly in RingMASTER to read its Proxmox VE firewall configuration.")
        }
        return
    }
    if (session == null) {
        TechPanel(modifier.fillMaxWidth()) { FirewallText("Connect directly to a Proxmox VE cluster to read its firewall configuration.") }
        return
    }
    key(session) {
        val fleet = guests.filter { it.scope.isEmpty() && !it.template && it.kind in setOf("VM", "Container") }
            .map { it.copy(status = "", metrics = null, tags = emptyList(), haState = null, lock = null) }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
        val memberNames = (nodes + fleet.map { it.node }).distinct().filter { pveNodeNameOrNull(it) != null }.sorted()
        var refresh by remember { mutableIntStateOf(0) }
        val guestRevisions = remember { mutableStateMapOf<Guest, Int>() }
        var datacenter by remember { mutableStateOf<DatacenterFirewall?>(null) }
        val host = remember { mutableStateMapOf<String, NodeFirewall>() }
        val loaded = remember { mutableStateMapOf<Guest, GuestFirewall>() }
        val objects = remember { mutableStateMapOf<Guest, FirewallObjects>() }
        var limit by remember { mutableIntStateOf(guestBatch) }
        var search by remember { mutableStateOf("") }
        var filter by remember { mutableStateOf<FirewallState?>(null) }
        var selected by remember { mutableStateOf<Int?>(null) }
        var selectedNode by remember { mutableStateOf<String?>(null) }
        var tab by remember { mutableStateOf("Guests") }
        var now by remember { mutableStateOf(Instant.now()) }
        var signedOut by remember { mutableStateOf(false) }
        var pending by remember { mutableIntStateOf(0) }

        LaunchedEffect(session) {
            while (true) { now = Instant.now(); delay(15_000) }
        }
        LaunchedEffect(session, refresh) {
            try { datacenter = session.datacenter(); now = Instant.now() }
            catch (e: SessionExpiredException) { signedOut = true }
        }
        LaunchedEffect(session, memberNames, refresh) {
            try {
                for (batch in memberNames.chunked(4)) coroutineScope {
                    batch.map { node -> async { host[node] = session.node(node) } }.awaitAll()
                }
                now = Instant.now()
            } catch (e: SessionExpiredException) { signedOut = true }
        }

        val matches = fleet.filter {
            search.isBlank() || it.name.contains(search, true) || it.node.contains(search, true) || it.id.toString().contains(search)
        }
        val chosen = fleet.find { it.id == selected }
        var showOutgoing by remember(chosen?.id) { mutableStateOf(false) }
        val chosenRead = chosen?.let { loaded[it] }
        val batchTargets = (listOfNotNull(chosen) + matches.take(limit)).distinct()
        LaunchedEffect(session, batchTargets, refresh) {
            val work = batchTargets.filter { guestRevisions[it] != refresh }
            try {
                for (batch in work.chunked(2)) coroutineScope {
                    batch.map { guest -> async {
                        loaded[guest] = session.guest(guest)
                        guestRevisions[guest] = refresh
                        now = Instant.now()
                    } }.awaitAll()
                }
            } catch (e: SessionExpiredException) { signedOut = true }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { pending = work.count { it !in loaded } }
            catch (e: IllegalStateException) { pending = work.count { it !in loaded } }
        }
        LaunchedEffect(session, chosen, refresh) {
            if (chosen != null) {
                try { objects[chosen] = session.guestObjects(chosen); now = Instant.now() }
                catch (e: SessionExpiredException) { signedOut = true }
                catch (e: CancellationException) { throw e }
                catch (e: IllegalArgumentException) { objects[chosen] = failedObjects() }
                catch (e: IllegalStateException) { objects[chosen] = failedObjects() }
            }
        }

        val dc = datacenter?.atTime(now)
        val dcSwitch = dc?.options?.current?.enabled
        val chosenObjects = chosen?.let { objects[it] }?.atTime(now)
        val currentHost = selectedNode?.let { host[it] }
        val knownMatches = matches.count { it in loaded }
        val scrolling = rememberLazyListState()
        LaunchedEffect(chosen?.id, tab) { scrolling.scrollToItem(0) }
        LazyColumn(
            modifier.fillMaxSize(), state = scrolling, verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        SectionLabel("Firewall")
                        MiniAction("Refresh readings", enabled = !signedOut) {
                            session.refresh()
                            datacenter = datacenter?.let {
                                it.copy(options = it.options.stale(), rules = it.rules.stale(), macros = it.macros.stale(),
                                    groups = it.groups.stale(), objects = it.objects.stale())
                            }
                            for ((name, value) in host.toMap()) host[name] = value.copy(options = value.options.stale(), rules = value.rules.stale())
                            for ((guest, value) in loaded.toMap()) {
                                loaded[guest] = value.copy(options = value.options.stale(), rules = value.rules.stale(), cards = value.cards.stale())
                            }
                            for ((guest, value) in objects.toMap()) objects[guest] = value.stale()
                            pending = 0
                            refresh++
                        }
                    }
                    if (signedOut) Text("This session expired. Connect again to refresh the firewall readings.", color = Tech.Caution, fontSize = 12.sp)
                    FirewallText("This is what Proxmox is set to do. It can't show whether a port is reachable from the internet, " +
                        "or whether the firewall service is running.", muted = true)
                }
            }
            item {
                TechPanel(Modifier.fillMaxWidth(), rail = if (dcSwitch == false) Tech.Amber else Tech.Edge) {
                    SectionLabel("Datacenter and nodes")
                    SwitchLine("Datacenter firewall", dc?.options, now)
                    if (dcSwitch == false) FirewallText("The datacenter switch turns off configured Proxmox guest filtering.")
                    FirewallText("Node switches control filtering for the hosts themselves.", muted = true)
                    if (memberNames.isEmpty()) FirewallText("No node names are available from the inventory.")
                    for (node in memberNames) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { SwitchLine(node, host[node]?.options, now, identity = true) }
                            MiniAction(if (selectedNode == node) "Hide rules" else "Host rules") {
                                selectedNode = if (selectedNode == node) null else node
                            }
                        }
                    }
                }
            }
            if (selectedNode != null) {
                item { HostFirewallPanel(selectedNode.orEmpty(), currentHost, dc, now) }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (view in listOf("Guests", "Security groups", "IP sets", "Aliases")) {
                        MiniAction(view, primary = view == tab) { tab = view }
                    }
                }
            }
            if (tab != "Guests") {
                item { ReferencePanel(tab, dc, chosen, chosenObjects, loaded.toMap(), host.toMap(), objects.toMap(), now) }
            } else if (chosen != null) {
                item {
                    MiniAction("Back to guests") { selected = null }
                    GuestFirewallPanel(chosen, chosenRead, chosenObjects, dc, host[chosen.node], now)
                    MiniAction(if (showOutgoing) "Hide outgoing rules" else "Show outgoing rules", primary = showOutgoing) {
                        showOutgoing = !showOutgoing
                    }
                }
                val rules = chosenRead?.rules?.at(now)?.value
                val backend = host[chosen.node]?.options?.at(now)?.current?.let { it.nftables ?: false }
                val explained = explainFirewallRules(
                    rules.orEmpty(), dc, chosenObjects ?: FirewallObjects(),
                    inboundOnly = !showOutgoing,
                    ipfilter = chosenRead?.options?.at(now)?.current?.let { it.ipfilter ?: false }, nftables = backend,
                )
                items(explained) { RulePanel(it) }
            } else {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TechField(search, { search = it; limit = guestBatch }, "Search guests", Modifier.fillMaxWidth().identity())
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            MiniAction("All states", primary = filter == null) { filter = null }
                            for (state in FirewallState.entries) MiniAction(state.label, primary = state == filter) { filter = state }
                        }
                        FirewallText("$knownMatches of ${matches.size} matching guests read.", muted = true)
                        if (pending > 0) FirewallText("$pending guest readings failed.")
                        if (matches.isEmpty()) FirewallText("No guests match this search.")
                    }
                }
                val visible = matches.filter { guest ->
                    filter == null || guest in loaded && guestFinding(dcSwitch, loaded[guest], now).guest.state == filter
                }
                items(visible, key = { it.resource }) { guest ->
                    val reading = loaded[guest]
                    val result = if (reading == null) null else guestFinding(dcSwitch, reading, now)
                    val warnings = if (result == null) emptyList() else openInbound(result.guest.state, reading, dc, now)
                    val rail = when {
                        result == null -> Tech.Edge
                        warnings.isNotEmpty() || result.guest.state == FirewallState.Partly -> Tech.Caution
                        result.guest.state == FirewallState.Filtering -> Tech.Green
                        else -> Tech.Edge
                    }
                    TechPanel(Modifier.fillMaxWidth(), rail = rail, onClick = { selected = guest.id }) {
                        GuestTitle(guest) { if (result != null) FirewallStateTag(result.guest.state, warnings.isNotEmpty()) }
                        if (result == null) FirewallText("Firewall details unread", muted = true) else {
                            warnings.forEach { Text(it, color = Tech.Caution, fontSize = 12.sp, lineHeight = 18.sp) }
                            FirewallText(result.guest.reason, identity = true)
                            val cards = reading?.cards?.at(now)?.current?.size?.let { counted(it, "card") } ?: "Card count unread"
                            val rules = reading?.rules?.at(now)?.current?.size?.let { counted(it, "rule") } ?: "Rule count unread"
                            FirewallText("$cards · $rules", muted = true)
                            if (result.guest.state == FirewallState.Off && (reading?.rules?.at(now)?.current?.size ?: 0) > 0) {
                                FirewallText("The guest has rules that are out of force.")
                            }
                        }
                    }
                }
                if (limit < matches.size) item {
                    MiniAction("Read next $guestBatch guests", enabled = !signedOut) { limit += guestBatch }
                }
            }
        }
    }
}

private fun counted(count: Int, noun: String) = if (count == 1) "1 $noun" else "$count ${noun}s"

private fun failedObjects() = FirewallObjects(FirewallRead(problem = FirewallProblem.Failed), FirewallRead(problem = FirewallProblem.Failed))

internal fun guestFinding(dcSwitch: Boolean?, guest: GuestFirewall?, now: Instant) =
    assessFirewall(dcSwitch, guest?.options?.at(now)?.current?.enabled, guest?.cards?.at(now)?.current)


private fun <T> FirewallRead<T>.stale(): FirewallRead<T> =
    if (problem == null && value != null) copy(problem = FirewallProblem.Stale) else this

private fun FirewallObjects.stale() = copy(aliases = aliases.stale(), sets = sets.stale())
