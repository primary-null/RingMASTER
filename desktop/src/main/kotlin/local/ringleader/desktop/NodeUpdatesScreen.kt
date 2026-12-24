package local.ringleader.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

/** The one thing a node needs next, worst first. */
internal enum class NodeUpdateNeed { Updates, Restart, Restarting, Current, Unknown, Offline }

internal fun nodeUpdateNeed(member: RecordedMember, row: NodeUpdateRow?): NodeUpdateNeed = when {
    member.status != "online" -> NodeUpdateNeed.Offline
    row?.restarting == true -> NodeUpdateNeed.Restarting
    row?.updates?.value?.isNotEmpty() == true -> NodeUpdateNeed.Updates
    row?.versions?.value?.restartNeeded == true -> NodeUpdateNeed.Restart
    row?.updates?.value != null -> NodeUpdateNeed.Current
    else -> NodeUpdateNeed.Unknown
}

private fun count(n: Int, one: String, many: String = one + "s") = "$n ${if (n == 1) one else many}"

/** One sentence for the whole cluster. Nodes that could not be read are named as such, never counted as up to date. */
internal fun nodeUpdatesSummary(needs: List<NodeUpdateNeed>): String {
    val updates = needs.count { it == NodeUpdateNeed.Updates }
    val restarts = needs.count { it == NodeUpdateNeed.Restart }
    val unknown = needs.count { it == NodeUpdateNeed.Unknown || it == NodeUpdateNeed.Offline }
    val parts = buildList {
        if (updates > 0) add("$updates of ${count(needs.size, "node")} ${if (updates == 1) "has" else "have"} updates.")
        if (restarts > 0) add("${count(restarts, "node")} ${if (restarts == 1) "needs" else "need"} a restart.")
        val restarting = needs.count { it == NodeUpdateNeed.Restarting }
        if (restarting > 0) add("${count(restarting, "node")} ${if (restarting == 1) "is" else "are"} restarting.")
        if (unknown > 0) add("${count(unknown, "node")} could not be read.")
    }
    return if (parts.isEmpty()) "No updates are listed for any node." else parts.joinToString(" ")
}

internal enum class CheckMark { Good, Caution, Unknown }
internal data class PreUpdateCheck(val mark: CheckMark, val text: String)

private val BUSY_TASKS = setOf("vzdump", "qmigrate", "vzmigrate", "hamigrate", "migrateall", "aptupdate")
private const val LOW_ROOT_BYTES = 5L shl 30

/** Backups, moves and package checks that run on this node now. Null when the tasks have not been read. */
private fun busyTasks(state: WorkspaceState, member: RecordedMember): Int? =
    state.tasks?.count { it.node == member.name && it.outcome == TaskOutcome.Running && it.type in BUSY_TASKS }

/** What to look at before an update. A read that failed or was not allowed says so instead of passing. */
internal fun preUpdateChecks(state: WorkspaceState, overview: NodeUpdateOverview, member: RecordedMember): List<PreUpdateCheck> = buildList {
    val cluster = overview.cluster.value
    add(when {
        cluster == null -> PreUpdateCheck(CheckMark.Unknown, overview.cluster.error ?: "Reading the cluster state…")
        !cluster.clustered -> PreUpdateCheck(CheckMark.Good, "This node is not in a cluster")
        !cluster.quorate -> PreUpdateCheck(CheckMark.Caution, "The cluster has no quorum: ${cluster.online} of ${count(cluster.total, "node")} online")
        cluster.online < cluster.total ->
            PreUpdateCheck(CheckMark.Caution, "The cluster has quorum, but only ${cluster.online} of ${count(cluster.total, "node")} are online")
        else -> PreUpdateCheck(CheckMark.Good, "The cluster has quorum: ${cluster.online} of ${count(cluster.total, "node")} online")
    })
    val busy = busyTasks(state, member)
    add(when (busy) {
        null -> PreUpdateCheck(CheckMark.Unknown, state.tasksError?.let { "Running tasks could not be read: $it" } ?: "Reading running tasks…")
        0 -> PreUpdateCheck(CheckMark.Good, "No backup or migration is running on this node")
        else -> PreUpdateCheck(CheckMark.Caution, "${count(busy, "backup or migration", "backups or migrations")} running on this node. Wait for it to finish.")
    })
    val free = member.maxRootBytes?.let { max -> member.rootBytes?.let { max - it } }
    add(when {
        free == null -> PreUpdateCheck(CheckMark.Unknown, "Free space on the root disk is not known")
        free < LOW_ROOT_BYTES -> PreUpdateCheck(CheckMark.Caution, "The root disk has only ${storageSize(free)} free")
        else -> PreUpdateCheck(CheckMark.Good, "The root disk has ${storageSize(free)} free")
    })
    val guests = nodeGuests(state, member).filter { it.status == "running" }
    val uncovered = overview.notBackedUp.value?.let { ids -> guests.filter { it.id in ids } }
    add(when {
        uncovered == null -> PreUpdateCheck(CheckMark.Unknown, "Backup coverage: ${overview.notBackedUp.error ?: "reading…"}")
        uncovered.isEmpty() -> PreUpdateCheck(CheckMark.Good, if (guests.isEmpty()) "No guests are running here" else "Every running guest is in a backup job")
        else -> PreUpdateCheck(CheckMark.Caution, "Not in any backup job: " + uncovered.take(4).joinToString { it.name.ifBlank { it.id.toString() } } +
            if (uncovered.size > 4) " and ${uncovered.size - 4} more" else "")
    })
}

internal fun nodeGuests(state: WorkspaceState, member: RecordedMember): List<Guest> =
    state.overview?.guests.orEmpty().filter { it.remote == member.remote && it.node == member.name && !it.template }

/** Every node's updates, and one node's review when it is open. */
@Composable internal fun NodeUpdatesScreen(state: WorkspaceState, workspace: Workspace, onConnect: () -> Unit, initialReview: String? = null) {
    val maintenance = workspace.nodeMaintenance
    val overview by maintenance.updates.overview.collectAsState()
    val status by maintenance.result.collectAsState()
    var reviewing by remember(state.connectionEpoch) { mutableStateOf(initialReview) }
    var restarting by remember(state.connectionEpoch) { mutableStateOf<NodeMaintenanceConfirmation?>(null) }
    val members = state.overview?.members.orEmpty().sortedBy { it.name }
    LaunchedEffect(state.connectionEpoch, members.map { it.name to it.status }) { if (state.connected) maintenance.updates.loadAll() }
    LaunchedEffect(state.connectionEpoch, members) { if (state.connected) maintenance.updates.noticeRestarts() }
    val restart = { member: RecordedMember -> restarting = maintenance.capture(member.name, NodeMaintenanceAction.Restart) }
    restarting?.let { request ->
        members.firstOrNull { it.name == request.node }?.let { member ->
            LaunchedEffect(request) {
                maintenance.updates.review(request.node); maintenance.moves.load(request.node); workspace.refreshTasks(force = true)
            }
            val plan by maintenance.moves.plan.collectAsState()
            NodeRestartDialog(state, overview, member, plan, { restarting = null }) { shown, moves ->
                restarting = null; maintenance.restart(request, shown, moves)
            }
        }
    }
    val review = members.firstOrNull { it.name == reviewing }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            !state.connected -> {
                Text("Connect to a Proxmox VE server to see its updates.", color = Tech.Muted, fontSize = 13.sp)
                MiniAction("Open the Desk", primary = true, onClick = onConnect)
            }
            state.kind == PDM_KIND -> Text("Open a direct Proxmox VE connection to manage node updates.", color = Tech.Muted, fontSize = 13.sp)
            review != null -> NodeUpdateReview(state, workspace, overview, review, { reviewing = null }) { restart(review) }
            else -> NodeUpdateList(state, workspace, overview, status, members, { reviewing = it.name }, restart)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun NodeUpdateList(
    state: WorkspaceState, workspace: Workspace, overview: NodeUpdateOverview, status: NodeMaintenanceStatus?,
    members: List<RecordedMember>, onReview: (RecordedMember) -> Unit, onRestart: (RecordedMember) -> Unit,
) {
    val maintenance = workspace.nodeMaintenance
    val busy = status?.running == true
    val needs = members.map { nodeUpdateNeed(it, overview.nodes[it.name]) }
    val reading = overview.nodes.values.any { it.updates.loading }
    var confirming by remember(state.connectionEpoch) { mutableStateOf(false) }
    if (confirming) CheckAllDialog(members.filter { it.status == "online" }, { confirming = false }) {
        confirming = false
        maintenance.checkAll(it.mapNotNull { member -> maintenance.capture(member.name, NodeMaintenanceAction.Check) })
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val firstRead = reading && needs.all { it == NodeUpdateNeed.Unknown || it == NodeUpdateNeed.Offline }
        Text(if (firstRead) "Reading package lists…" else nodeUpdatesSummary(needs),
            Modifier.weight(1f).align(Alignment.CenterVertically), color = Tech.Ink, fontSize = 14.sp)
        MiniAction("Reload lists", enabled = !busy && !reading) { maintenance.updates.loadAll(again = true) }
        MiniAction("Check all nodes", primary = true, enabled = !busy && members.any { it.status == "online" }) { confirming = true }
    }
    MaintenanceStatusLine(status, maintenance::stopMoves)
    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel("Nodes", suffix = members.size.toString())
        members.forEachIndexed { i, member ->
            if (i > 0) HorizontalDivider(color = Tech.Edge.copy(alpha = .6f)) else Spacer(Modifier.height(6.dp))
            NodeUpdateItem(state, member, overview.nodes[member.name], needs[i], busy, { onReview(member) }, { onRestart(member) })
        }
        if (members.isEmpty()) Text("No nodes are in the last inventory.", color = Tech.Muted, fontSize = 13.sp)
    }
    Text("Update one node at a time, so the rest of the cluster keeps running.", color = Tech.Muted, fontSize = 12.sp)
}

@Composable internal fun MaintenanceStatusLine(status: NodeMaintenanceStatus?, stopMoves: () -> Unit = {}) {
    if (status == null) return
    if (status.running) TechProgress()
    Text(if (status.node.isEmpty()) status.message else "${status.node}: ${status.message}", fontSize = 13.sp, color = if (status.error) Tech.Caution
        else Tech.Ink)
    if (status.running && status.canStop) MiniAction("Stop after this guest", onClick = stopMoves)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun NodeUpdateItem(
    state: WorkspaceState, member: RecordedMember, row: NodeUpdateRow?, need: NodeUpdateNeed, busy: Boolean, onReview: () -> Unit, onRestart: () -> Unit,
) {
    val versions = row?.versions?.value
    val updates = row?.updates?.value.orEmpty()
    val running = nodeGuests(state, member).count { it.status == "running" }
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(min = 150.dp).weight(1f)) {
            Text(member.name, Modifier.identity(), color = Tech.Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(versions?.manager?.let { "Proxmox VE $it" } ?: if (row?.versions?.loading == true) "Reading version…" else "Version not known",
                color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 11.sp)
        }
        Column(Modifier.widthIn(min = 220.dp).weight(1.6f)) {
            Text(when (need) {
                NodeUpdateNeed.Updates -> count(updates.size, "update")
                NodeUpdateNeed.Restart -> "Restart to finish"
                NodeUpdateNeed.Restarting -> "Restarting…"
                NodeUpdateNeed.Current -> "No updates listed"
                NodeUpdateNeed.Offline -> "Not online"
                NodeUpdateNeed.Unknown -> if (row?.updates?.loading == true) "Reading…" else "Could not be read"
            }, color = when (need) {
                NodeUpdateNeed.Updates, NodeUpdateNeed.Restart -> Tech.Amber
                NodeUpdateNeed.Current -> Tech.Green
                else -> Tech.Muted
            }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            val detail = when {
                need == NodeUpdateNeed.Restarting -> "It is read again when it is back."
                versions?.restartNeeded == true -> "Running kernel ${versions.runningKernel}, installed ${versions.newestKernel}"
                need == NodeUpdateNeed.Unknown -> row?.updates?.error
                else -> null
            }
            detail?.let { Text(it, color = Tech.Muted, fontSize = 12.sp) }
            Text("${count(running, "guest")} running", color = Tech.Muted, fontSize = 12.sp)
            val fixes = row?.security?.packages.orEmpty().size
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (fixes > 0) TechTag("$fixes security", Tech.Red)
                if (updates.any(::isKernelUpdate)) AttentionTag("New kernel", help = "The node needs a restart after this update.")
                if (need == NodeUpdateNeed.Updates && versions?.restartNeeded == true) AttentionTag("Restart pending")
            }
        }
        when (need) {
            NodeUpdateNeed.Restart -> { MiniAction("Details", onClick = onReview); MiniAction("Restart…", primary = true, enabled = !busy,
                onClick = onRestart) }
            NodeUpdateNeed.Updates -> MiniAction("Review", primary = true, onClick = onReview)
            NodeUpdateNeed.Offline, NodeUpdateNeed.Restarting -> Unit
            else -> MiniAction("Details", onClick = onReview)
        }
    }
}

@Composable private fun CheckAllDialog(members: List<RecordedMember>, close: () -> Unit, confirm: (List<RecordedMember>) -> Unit) {
    val cancel = remember { FocusRequester() }
    StorageDialog("Check all nodes", close, initialFocus = cancel, actions = {
        TechAction("Cancel", Modifier.focusRequester(cancel), onClick = close)
        TechAction("Check for updates", active = true) { confirm(members) }
    }) {
        Text("Fetch fresh package lists on ${count(members.size, "node")}, one after the other. Nothing is installed.", color = Tech.Ink)
        Text(members.joinToString { it.name }, Modifier.identity(), color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 12.sp)
    }
}

private fun guestLabel(guest: Guest) = "${guest.name.ifBlank { "Guest" }} (${guest.id})" + if (guest.status == "running") "" else ", state not known"

/** What the rest of the cluster does while [member] is away. Null when it keeps its quorum, or while that is still being read. */
internal fun quorumWarning(cluster: ReadSection<ClusterHealth>, member: RecordedMember): String? {
    val health = cluster.value?.takeIf { cluster.error == null }
        ?: return "The cluster state could not be read. Check that the other nodes keep their quorum before you restart this one."
            .takeIf { cluster.error != null && !cluster.loading }
    val votes = health.votes
    return when (health.keepsQuorumWithout(member.name)) {
        true -> null
        false -> "The cluster loses its quorum while this node is away" + (votes?.let { ": only ${it.without(member.name)} of ${it.total} votes stay." } ?: ".")
        null -> "The cluster may lose its quorum while this node is away: ${health.online - 1} of ${health.total} nodes stay online, " +
            "and the votes could not be read."
    }
}

/** The guests on the node and what happens to each. They are named before anything is sent, and [confirm] gets the ones named here. */
@Composable internal fun NodeRestartDialog(state: WorkspaceState, overview: NodeUpdateOverview, member: RecordedMember, plan: ReadSection<NodeMovePlan>,
    close: () -> Unit, confirm: (Set<Int>, NodeMovePlan?) -> Unit) {
    val cancel = remember { FocusRequester() }
    val known = plan.value?.takeIf { it.node == member.name }
    val running = known?.guests?.map { it.guest } ?: nodeGuests(state, member).filter { it.mayBeRunning() }
    val shown = running.mapTo(mutableSetOf()) { it.id }
    val looking = known == null && plan.loading
    val moving = known?.moving.orEmpty()
    val cluster = overview.cluster.value
    StorageDialog("Restart ${member.name}?", close, width = 680.dp, initialFocus = cancel, actions = {
        TechAction("Cancel", Modifier.focusRequester(cancel), onClick = close)
        when {
            running.isEmpty() -> TechAction("Restart node", active = true, enabled = !looking) { confirm(shown, null) }
            looking -> TechAction("Restart without moving") { confirm(shown, null) }
            moving.isEmpty() -> TechAction("Stop guests and restart", active = true) { confirm(shown, null) }
            else -> {
                TechAction("Restart without moving") { confirm(shown, null) }
                TechAction("Move guests, then restart", active = true) { confirm(shown, known) }
            }
        }
    }) {
        when {
            running.isEmpty() && looking -> { TechProgress(); Text("Checking which guests run on this node…", color = Tech.Muted, fontSize = 13.sp) }
            running.isEmpty() -> {
                Text("No guests are running on this node.", color = Tech.Ink)
                plan.error?.let { Text("The node's own list could not be read: $it", color = Tech.Caution, fontSize = 13.sp) }
            }
            known != null -> {
                SectionLabel("Guests on this node", suffix = running.size.toString())
                Column(Modifier.fillMaxWidth()) {
                    known.guests.forEachIndexed { i, move ->
                        if (i > 0) HorizontalDivider(color = Tech.Edge.copy(alpha = .6f))
                        GuestMoveRow(move)
                    }
                }
            }
            else -> {
                Text("${count(running.size, "guest")} running on this node:", color = Tech.Ink)
                Text(running.joinToString { guestLabel(it) }, Modifier.identity(), color = Tech.Ink,
                    fontFamily = Tech.Mono, fontSize = 12.sp)
                if (plan.loading) { TechProgress(); Text("Checking which guests can move to another node…", color = Tech.Muted, fontSize = 13.sp) }
                plan.error?.let { Text("Moving guests is not available: $it", color = Tech.Caution, fontSize = 13.sp) }
            }
        }
        if (known == null && running.isNotEmpty() || known?.staying?.isNotEmpty() == true)
            Text("Guests that shut down start again with the node only if Start at boot is on. " +
                "Guests managed by high availability follow its shutdown policy.", color = Tech.Muted, fontSize = 13.sp)
        if (moving.isNotEmpty()) Text("If a guest cannot be moved, the node is not restarted. Moved guests stay where they are afterwards.",
            color = Tech.Muted, fontSize = 13.sp)
        val own = overview.nodes[member.name]?.versions?.value?.manager
        val older = moving.mapNotNull { it.target }.distinct().filter { target ->
            val other = overview.nodes[target]?.versions?.value?.manager
            own != null && other != null && isOlderVersion(other, own)
        }
        if (older.isNotEmpty()) Text("${older.joinToString()} ${if (older.size == 1) "runs" else "run"} an older Proxmox version, so a move there can fail.",
            color = Tech.Caution, fontSize = 13.sp)
        if (cluster?.local == member.name) Text("You are connected through this node. RingMASTER loses its connection until the node is back.",
            color = Tech.Caution, fontSize = 13.sp)
        quorumWarning(overview.cluster, member)?.let { Text(it, color = Tech.Caution, fontSize = 13.sp) }
        busyTasks(state, member)?.takeIf { it > 0 }?.let {
            Text("${count(it, "backup, move or package check", "backups, moves or package checks")} running on this node. A restart interrupts " +
                "${if (it == 1) "it" else "them"}.", color = Tech.Caution, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun GuestMoveRow(move: GuestMove) {
    val guest = move.guest
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(min = 140.dp).weight(1f)) {
            Text(guest.name.ifBlank { "Guest ${guest.id}" }, Modifier.identity(), color = Tech.Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text("${if (guest.kind == "VM") "VM" else "CT"} ${guest.id}", color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 11.sp)
        }
        Column(Modifier.widthIn(min = 200.dp).weight(1.4f)) {
            val target = move.target
            if (target != null) {
                Text("Moves to $target", color = Tech.Green, fontSize = 13.sp)
                Text(if (move.restarts) "Restarts during the move" else "Keeps running", color = Tech.Muted, fontSize = 12.sp)
            } else {
                Text("Shuts down", color = Tech.Caution, fontSize = 13.sp)
                move.reason?.let { Text("Cannot move: $it", color = Tech.Muted, fontSize = 12.sp) }
            }
        }
    }
}
