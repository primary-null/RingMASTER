package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CancellationException
import local.ringleader.core.Guest
import local.ringleader.core.HardwareSummary
import local.ringleader.core.NodeInterface
import local.ringleader.core.PDM_KIND
import local.ringleader.core.RecordedMember
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.guestHelperOs
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget

/*
 * The guided setup of the Engine: where it goes, what it puts there, the install, and the first readings. The install step is
 * the same [EngineSetup] the Radios tab opens.
 */

internal enum class WalkStep(val label: String) { Where("Where"), About("Before you start"), Install("Install"), Connect("Connect") }

/** A node or a guest the Engine can go on. */
internal class EngineTarget(val place: GuestHelperPlace, val title: String, val system: String, val metrics: MetricTarget, val guest: Guest?)

internal const val ENGINE_NOT_IN_PDM =
    "This session is a Datacenter Manager, which cannot reach into a node or guest. Open the Proxmox VE server itself in RingMASTER, " +
        "then set up the Engine from there."
internal const val ENGINE_NOTHING_ONLINE = "Connect to a Proxmox VE server first. Its nodes and running guests are listed here."
internal const val ENGINE_MADE_FOR =
    "Made for Proxmox nodes, Linux with systemd, and 64-bit Windows 10 (1809 or later), 11 and Server 2019 or later. " +
        "It does not run on BSD, macOS, NixOS, or closed systems such as TrueNAS, OPNsense and Home Assistant OS."
private const val MOST_ROWS = 40

/** The online nodes, then the running guests, that match every word of [query]. */
internal fun engineTargets(state: WorkspaceState, query: String = ""): List<EngineTarget> {
    if (state.kind == PDM_KIND) return emptyList()
    val overview = state.overview ?: return emptyList()
    val nodes = overview.members.filter { it.status == "online" }.sortedBy { it.name }.map(::engineTarget)
    val guests = overview.guests.filter { it.status == "running" && !it.template && it.scope.isEmpty() }.sortedBy { it.id }.map(::engineTarget)
    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    return (nodes + guests).filter { target -> words.all { it in "${target.title} ${target.system}".lowercase() } }
}

internal fun engineTarget(node: RecordedMember) =
    EngineTarget(guestHelperPlace(node), node.name, "Node · Proxmox VE", MetricTarget.Node(node.name), null)

internal fun engineTarget(guest: Guest) = EngineTarget(guestHelperPlace(guest), guest.name.ifBlank { "${guest.kind} ${guest.id}" },
    "${guest.kind} ${guest.id} on ${guest.node}", MetricTarget.Guest(guest.resource), guest)

/** The address of the interface the node's own traffic leaves through. */
internal fun nodeAddress(interfaces: List<NodeInterface>): String? {
    val out = interfaces.firstOrNull { it.active && it.gateway != null && it.cidr != null }
    if (out != null) return out.cidr?.substringBefore('/')
    return interfaces.firstOrNull { it.active && it.gateway6 != null && it.cidr6 != null }?.cidr6?.substringBefore('/')
}

/** The host name or address RingMASTER reaches the server of [place] at. */
internal fun serverHost(place: GuestHelperPlace): String? {
    val remote = when (place) {
        is GuestHelperPlace.Guest -> place.remote
        is GuestHelperPlace.Node -> place.remote
        is GuestHelperPlace.Wsl -> return null
    }
    return try { URI(remote).host?.removeSurrounding("[", "]") } catch (_: URISyntaxException) { null }
}

/** "8 cores, 3 disks, 2 network ports, 6 temperatures, 2 fans": what the first answers held. */
internal fun engineFinds(keys: Set<MetricKey>, cores: Int?): String {
    fun count(vararg metrics: Metric) = keys.filter { it.metric in metrics && it.instance != null }.map { it.instance }.distinct().size
    fun words(n: Int, one: String, many: String) = if (n == 0) null else "$n ${if (n == 1) one else many}"
    return listOfNotNull(
        words(cores ?: count(Metric.CoreBusy), "CPU thread", "CPU threads"),
        words(count(Metric.DiskRead, Metric.DiskBusy), "disk", "disks"),
        words(count(Metric.NetIn), "network port", "network ports"),
        words(count(Metric.Temperature), "temperature sensor", "temperature sensors"),
        words(count(Metric.FanSpeed), "fan", "fans"),
    ).joinToString(", ")
}

/**
 * [start] is the place already chosen by where this was opened. The Where page is then the way back, not the first page.
 */
@Composable internal fun EngineWalkthrough(
    hub: EngineHub, workspace: Workspace, state: WorkspaceState, start: GuestHelperPlace? = null, onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var place by remember { mutableStateOf(start) }
    var step by remember { mutableStateOf(if (start == null) WalkStep.Where else WalkStep.About) }
    var attempt by remember { mutableIntStateOf(0) }
    val all = remember(state.overview, state.kind) { engineTargets(state) }
    val target = all.firstOrNull { it.place == place }
    // The place went away, or the session changed: nothing may be installed on a guess.
    LaunchedEffect(target == null, all.isEmpty()) { if (target == null && step != WalkStep.Where) step = WalkStep.Where }
    val guest = target?.guest
    var hardware by remember(target?.place, state.connectionEpoch) { mutableStateOf<HardwareSummary?>(null) }
    var hardwareRead by remember(target?.place, state.connectionEpoch) { mutableStateOf(false) }
    var unread by remember(target?.place, state.connectionEpoch) { mutableStateOf<String?>(null) }
    var said by remember(target?.place, state.connectionEpoch) { mutableStateOf<GuestHelperOs?>(null) }
    LaunchedEffect(target?.place, state.connectionEpoch) {
        if (guest != null) {
            try { hardware = workspace.guestAgentAvailability.hardware(workspace, guest) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { unread = "Its settings could not be read. " + setupFailure(e) }
        }
        hardwareRead = true
    }
    val known = hardware?.fields?.get("ostype")
    val os = when {
        guest?.kind != "VM" -> GuestHelperOs.Linux
        known != null && known != "other" -> guestHelperOs(hardware)
        else -> said
    }
    val address = rememberEngineAddress(workspace, state, target, hub)
    val setup = if (target == null || os == null || !hardwareRead) null else
        remember(target.place, os, hardware, state.connectionEpoch, attempt) {
            // Proxmox VE itself is x86-64 only, and a container has its node's processor.
            val machine = hardware?.fields?.get("arch") ?: "x86_64"
            EngineSetup(hub, workspace, scope, guest, hardware, null, place = target.place, machine = machine, os = os).apply {
                hub.forPlace(target.place)?.let { port = it.port.toString() }
            }
        }
    DisposableEffect(setup) { onDispose { setup?.close() } }
    LaunchedEffect(setup, address) { if (setup != null && setup.host.isBlank()) setup.host = address.orEmpty() }
    LaunchedEffect(setup, setup?.step) { if (setup?.step is EngineStep.Done && step == WalkStep.Install) step = WalkStep.Connect }

    fun choose(next: GuestHelperPlace) { place = next; attempt++; step = WalkStep.About }
    fun back() {
        when {
            step == WalkStep.Install && setup != null && setup.step != EngineStep.Choose -> setup.back()
            step == WalkStep.Install -> step = WalkStep.About
            else -> step = WalkStep.Where
        }
    }
    TechDialog("Set up the RingMASTER Engine", onClose, width = 760.dp, subtitle = target?.let { "${it.title} · ${it.system}" },
        dismiss = Dismiss.Confirm, actions = {
            val held = setup?.busy == true || (step == WalkStep.Install && setup?.step is EngineStep.Installing)
            if (step == WalkStep.About || step == WalkStep.Install) TechAction("Back", enabled = !held) { back() }
            if (step == WalkStep.About) TechAction("Continue", active = true, enabled = setup != null) { step = WalkStep.Install }
            TechAction(if (step == WalkStep.Connect) "Done" else "Close", active = step == WalkStep.Connect, onClick = onClose)
        }) {
        WalkSteps(step)
        if (step == WalkStep.About) unread?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution) }
        when (step) {
            WalkStep.Where -> WherePage(hub, state, ::choose)
            WalkStep.About -> AboutPage(os, asks = hardwareRead && guest?.kind == "VM" && (known == null || known == "other"), said) { said = it }
            WalkStep.Install -> if (setup != null) EngineSetupSteps(setup, hub, workspace, state, hardware, introduced = true)
            WalkStep.Connect -> if (target != null) ConnectPage(hub, workspace, target, os ?: GuestHelperOs.Linux, all, ::choose)
        }
    }
}

/** The address to offer: the pairing's, else what Proxmox knows, else for a server of one node the one RingMASTER uses. */
@Composable private fun rememberEngineAddress(workspace: Workspace, state: WorkspaceState, target: EngineTarget?, hub: EngineHub): String? {
    val node = (target?.place as? GuestHelperPlace.Node)?.node
    // The node page below shows the network of its own node, so that is read again when this closes.
    val before = remember { state.nodeNetworkNode }
    DisposableEffect(node) {
        if (node != null && state.nodeNetworkNode != node) workspace.loadNodeNetwork(node)
        onDispose { if (node != null && before != null && before != node) workspace.loadNodeNetwork(before) }
    }
    if (target == null) return null
    hub.forPlace(target.place)?.let { return it.host }
    val guest = target.guest
    if (guest != null) return guestAddress(state, guest)
    if (state.nodeNetworkNode == node) state.nodeNetwork.value?.let(::nodeAddress)?.let { return it }
    return serverHost(target.place).takeIf { state.overview?.members?.size == 1 }
}

@Composable private fun WalkSteps(at: WalkStep) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        WalkStep.entries.forEach { step ->
            val color = when { step == at -> Tech.Amber; step < at -> Tech.Ink; else -> Tech.Muted }
            Text("${step.ordinal + 1}  ${step.label}", fontSize = 12.sp, color = color,
                fontWeight = if (step == at) FontWeight.Bold else FontWeight.Normal)
        }
    }
}

@Composable private fun WherePage(hub: EngineHub, state: WorkspaceState, onChoose: (GuestHelperPlace) -> Unit) {
    if (state.kind == PDM_KIND) { Text(ENGINE_NOT_IN_PDM, fontSize = 13.sp, lineHeight = 18.sp); return }
    if (state.overview == null) { Text(ENGINE_NOTHING_ONLINE, fontSize = 13.sp, lineHeight = 18.sp); return }
    var query by remember { mutableStateOf("") }
    val changed by hub.version.collectAsState()
    val found = remember(state.overview, query) { engineTargets(state, query) }
    val paired = remember(found, changed) { found.associate { it.place to hub.forPlace(it.place) } }
    Text("Start with a node: it adds the most, with temperatures, fans and every core and disk of the machine itself. " +
        "In a guest it shows what happens inside that guest.", fontSize = 13.sp, lineHeight = 18.sp, color = Tech.Ink)
    TechField(query, { query = it }, "Find a node or guest", Modifier.fillMaxWidth())
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        found.take(MOST_ROWS).forEach { TargetRow(it, paired[it.place]) { onChoose(it.place) } }
    }
    if (found.isEmpty()) EngineHint("Nothing that is running matches.")
    if (found.size > MOST_ROWS) EngineHint("${found.size - MOST_ROWS} more. Type part of a name to find them.")
    EngineHint(ENGINE_MADE_FOR)
    EngineHint("For WSL on this computer, use Settings, RingMASTER Engine.")
}

@Composable private fun TargetRow(target: EngineTarget, paired: GuestHelperLink?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .3f))
        .selectable(selected = false, role = Role.Button, onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(target.title, Modifier.weight(1f).identity(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(target.system, fontSize = 12.sp, color = Tech.Muted, maxLines = 1)
        if (paired != null) Text("Paired · ${paired.version}", fontSize = 12.sp, color = Tech.Green, maxLines = 1)
    }
}

@Composable private fun AboutPage(os: GuestHelperOs?, asks: Boolean, said: GuestHelperOs?, onSay: (GuestHelperOs) -> Unit) {
    if (asks) {
        SectionLabel("What does it run?")
        EngineHint("Its settings in Proxmox do not tell.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GuestHelperOs.entries.forEach { MiniAction(it.label, primary = said == it) { onSay(it) } }
        }
    }
    if (os != null) EngineIntroduction(os) else if (!asks) EngineHint("Reading its settings…")
}

/** What the Engine is doing, for a person waiting for its first readings. */
internal fun engineConnectText(engine: EngineMetricState?, found: String): String = when (engine?.status) {
    EngineMetricStatus.Reading -> "It works. RingMASTER is reading: " + found.ifEmpty { "the first values" } + "."
    null, EngineMetricStatus.Waiting -> "Paired. Waiting for the first readings, which takes a few seconds."
    else -> engine.note ?: "The Engine did not answer as expected."
}

@Composable private fun ConnectPage(
    hub: EngineHub, workspace: Workspace, target: EngineTarget, os: GuestHelperOs, all: List<EngineTarget>, onNext: (GuestHelperPlace) -> Unit,
) {
    val data = workspace.metrics
    val owner = remember(target.place) { Any() }
    DisposableEffect(owner) {
        data.focus(owner, target.metrics)
        onDispose { data.release(owner) }
    }
    val engines by data.engines.collectAsState()
    val feed by data.feed.collectAsState()
    val engine = engines[target.metrics]
    val found = remember(feed.version, engine) { engineFinds(data.keys(MetricTarget.Inside(target.metrics)), engine?.cores) }
    val waiting = engine == null || engine.status == EngineMetricStatus.Waiting
    val works = engine?.status == EngineMetricStatus.Reading
    Text(engineConnectText(engine, found), fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
        color = when { works -> Tech.Green; waiting -> Tech.Ink; else -> Tech.Caution })
    if (works) Text("You will find it on the page of ${target.title}, under " + (if (target.guest == null) "Hardware." else "Inside the guest."),
        fontSize = 13.sp, lineHeight = 18.sp, color = Tech.Ink)
    if (engine?.status == EngineMetricStatus.Unreachable) EngineFirewallHelp(target.place, os)
    hub.forPlace(target.place)?.let { link -> engineTokenNote(hub.pairings, link)?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) } }
    val changed by hub.version.collectAsState()
    val next = remember(all, changed) { all.firstOrNull { it.guest == null && it.place != target.place && hub.forPlace(it.place) == null } }
    if (next != null) {
        SectionLabel("Next")
        Row { MiniAction("Set up ${next.title} too") { onNext(next.place) } }
    }
}

/** Opens the walkthrough for [place] from a page, or null where this app has no Engine (scenes, tests) or the session cannot. */
@Composable internal fun rememberEngineWalkthrough(workspace: Workspace, state: WorkspaceState, place: GuestHelperPlace): (() -> Unit)? {
    val hub = LocalEngineHub.current ?: return null
    if (state.kind == PDM_KIND) return null
    var open by remember(place) { mutableStateOf(false) }
    if (open) EngineWalkthrough(hub, workspace, state, place) { open = false }
    return { open = true }
}
