package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

private fun ofGib(used: Long?, limit: Long?): String? = limit?.takeIf { it > 0L }?.let { "${gib(used)} / ${gib(it)} GiB" }

/** A guest's CPU, memory and network as live tiles, or what it is allocated while it is off. */
@Composable internal fun GuestLive(state: WorkspaceState, guest: Guest) {
    val live = state.history.guests[guest.resource]
    val limit = live?.samples?.lastOrNull()?.memMax ?: guest.metrics?.memoryLimitBytes
    val cpus = guest.metrics?.maxCpu?.toInt() ?: state.details?.cpus
    if (guest.status != "running" || guest.template) return AllocatedBox(guest, cpus, limit)
    val used = latestMemory(live, guest.metrics?.memoryBytes)
    LiveTile(latestCpu(live, guest.metrics?.cpuFraction), "CPU", cpus?.let { "$it vCPU" }, live,
        Modifier.opensLens { guestLens(guest, LiveMetric.Cpu) }, stale = state.stale)
    MemoryTile(used, limit, ofGib(used, limit), live, Modifier.opensLens { guestLens(guest, LiveMetric.Memory) }, state.stale)
    if (live != null && live.samples.size > 1)
        LiveNetwork("NETWORK", live, Modifier.opensLens { guestLens(guest, LiveMetric.Network) }, state.stale)
}

@Composable internal fun MemoryTile(used: Long?, limit: Long?, detail: String?, series: Series?, modifier: Modifier, stale: Boolean) =
    LiveTile(memoryFraction(used, limit), "Memory", detail, series, modifier, MetricThresholds.Capacity, SparkReadout.Memory, stale) {
        memoryFraction(it.mem, it.memMax)
    }

/** Off or template: an empty tile says nothing, so show what the guest is allocated instead. */
@Composable private fun AllocatedBox(guest: Guest, cpus: Int?, limit: Long?) = Row(
    Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Plate).background(Tech.Black.copy(alpha = .35f), Tech.Plate)
        .padding(horizontal = 12.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(if (guest.template) "TEMPLATE" else "POWERED OFF", fontSize = 9.sp, letterSpacing = 1.sp, color = Tech.Muted, fontFamily = Tech.Mono)
        Text("Allocated", fontSize = 11.sp, color = Tech.Muted, fontFamily = Tech.Mono)
    }
    val memory = limit?.takeIf { it > 0L }?.let { "${gib(it)} GiB" }
    listOf("CPU" to cpus?.let { "$it vCPU" }, "MEMORY" to memory).forEach { (label, value) ->
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 9.sp, letterSpacing = 1.sp, color = Tech.Muted, fontFamily = Tech.Mono)
            Text(value ?: "—", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, fontFamily = Tech.Mono, color = Tech.Ink.dimmed(.8f))
        }
    }
}

/** The whole connection as live tiles: CPU, memory and the guests' network. */
@Composable internal fun ClusterLive(state: WorkspaceState, total: FleetTotals) {
    val cluster = state.history.cluster
    LiveTile(total.cpuFraction, "CPU", "${total.nodes} ${if (total.nodes == 1) "node" else "nodes"}", cluster,
        Modifier.opensLens { clusterLens(LiveMetric.Cpu) }, stale = state.stale)
    MemoryTile(total.memoryBytes, total.memoryLimitBytes, ofGib(total.memoryBytes, total.memoryLimitBytes), cluster,
        Modifier.opensLens { clusterLens(LiveMetric.Memory) }, state.stale)
    LiveNetwork("GUEST NETWORK", cluster, Modifier.opensLens { clusterLens(LiveMetric.Network) }, state.stale)
}

@Composable internal fun NodeLive(state: WorkspaceState, member: RecordedMember) {
    val series = state.history.nodes[member.name]
    val used = latestMemory(series, member.memoryBytes)
    val limit = series?.samples?.lastOrNull()?.memMax ?: member.maxMemoryBytes
    LiveTile(cpuShare(latestCpu(series, member.cpuFraction)), "CPU", member.maxCpu?.let { "${it.toInt()} cores" }, series,
        Modifier.opensLens { nodeLens(member.name, LiveMetric.Cpu) }, stale = state.stale)
    MemoryTile(used, limit, ofGib(used, limit), series, Modifier.opensLens { nodeLens(member.name, LiveMetric.Memory) }, state.stale)
}

private val inspectorPower = listOf(PowerAction.Start, PowerAction.Shutdown, PowerAction.Reboot, PowerAction.HardStop)

@Composable internal fun PowerControls(state: WorkspaceState, guest: Guest, onPower: (PowerAction) -> Unit) {
    if (!guestHasPage(state, guest)) {
        Text("Power actions are not available for a PDM guest.", color = Tech.Muted, fontSize = Tech.Label)
        return
    }
    val open = unresolvedSubmission(state)
    val offered = inspectorPower.filter { actionMatches(guest, it) }
    when {
        guest.template -> Text("Templates have no power action.", color = Tech.Muted, fontSize = Tech.Label)
        state.stale -> Text("Inventory is stale. Sync before sending an action.", color = Tech.Caution, fontSize = Tech.Label)
        open != null -> Text(unresolvedActionText(open), color = Tech.Caution, fontSize = Tech.Label)
        state.loading -> Text("Inventory is still loading. Power actions are unavailable.", color = Tech.Muted, fontSize = Tech.Label)
        !liveActionsAvailable(state) -> Text("Power actions are unavailable for this session.", color = Tech.Muted, fontSize = Tech.Label)
        offered.isEmpty() -> Text("This state has no start, shutdown, or hard stop action.", color = Tech.Muted, fontSize = Tech.Label)
        else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            offered.forEach { action ->
                MiniAction(powerActionTitle(action), primary = action == PowerAction.Start, enabled = !state.powerBusy,
                    danger = action == PowerAction.HardStop) { onPower(action) }
            }
        }
    }
    state.powerNotice?.let { Text(it, color = Tech.Caution, fontSize = Tech.Label) }
    state.submissions.firstOrNull { it.remote == guest.remote && it.vmid == guest.id && it.kind == guest.kind }?.let {
        Text("${powerActionTitle(it.action)} · ${powerPhaseLabel(it)}", fontFamily = Tech.Mono, fontSize = Tech.Label, color = Tech.Ink)
        if (it.detail != powerPhaseLabel(it)) Text(it.detail, color = Tech.Muted, fontSize = Tech.Label)
        Text("The outcome stays in Activity if you select another guest.", color = Tech.Muted, fontSize = 11.sp)
    }
}
