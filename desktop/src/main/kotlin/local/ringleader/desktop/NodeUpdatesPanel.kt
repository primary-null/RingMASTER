package local.ringleader.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.NODE_UPDATES_NOTE
import local.ringleader.core.NODE_UPGRADE_LOGIN
import local.ringleader.core.NodeMaintenanceAction
import local.ringleader.core.NodeMaintenanceConfirmation
import local.ringleader.core.TerminalTarget
import local.ringleader.core.PackageUpdate
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState

private const val UPDATE_ROWS_SHOWN = 100

/**
 * Shows the cached package list with confirmed check and upgrade actions for this node.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun NodeUpdatesPanel(state: WorkspaceState, workspace: Workspace, node: String, modifier: Modifier = Modifier) {
    val maintenance = workspace.nodeMaintenance
    val status by maintenance.result.collectAsState()
    var confirmation by remember(node, state.connectionEpoch) { mutableStateOf<NodeMaintenanceConfirmation?>(null) }
    var shell by remember(node, state.connectionEpoch) { mutableStateOf(false) }
    confirmation?.let { request ->
        NodeUpdateConfirmationDialog(request, onClose = { confirmation = null }) {
            confirmation = null
            when (request.action) {
                NodeMaintenanceAction.Check -> maintenance.check(request)
                NodeMaintenanceAction.Upgrade -> maintenance.startUpgrade(request)
                NodeMaintenanceAction.Restart -> maintenance.restart(request, emptySet())
            }
        }
    }
    if (shell) NodeTerminalDialog(state, workspace, TerminalTarget(node), { shell = false })
    val section = state.nodeUpdates
    val view = section.value?.takeIf { it.node == node }
    LaunchedEffect(node, state.connectionEpoch) {
        if (state.nodeUpdates.value?.node != node) workspace.loadNodeUpdates(node)
    }
    var showAll by remember(node) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Proxmox updates", suffix = view?.let { "${it.updates.size} available" })
            Spacer(Modifier.weight(1f))
            MiniAction("Reload list", enabled = !section.loading && status?.running != true) { workspace.loadNodeUpdates(node) }
        }
        val canUpgrade = maintenance.upgradeAvailable()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MiniAction("Check for updates", primary = true, enabled = status?.running != true) {
                confirmation = maintenance.capture(node, NodeMaintenanceAction.Check)
            }
            MiniAction("Upgrade node", enabled = canUpgrade && status?.running != true) {
                confirmation = maintenance.capture(node, NodeMaintenanceAction.Upgrade)
            }
            if (!canUpgrade) MiniAction("Open node shell") { shell = true }
        }
        if (!canUpgrade) Text(NODE_UPGRADE_LOGIN, fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Muted)
        status?.takeIf { it.node == node }?.let {
            if (it.running) TechProgress()
            Text(it.message, fontSize = 11.sp, color = if (it.error) Tech.Caution else Tech.Ink)
        }
        Text(NODE_UPDATES_NOTE, fontSize = 10.sp, lineHeight = 13.sp, color = Tech.Muted)
        ReadNotices(section)
        when {
            view == null -> if (!section.loading && section.error == null) Text("—", color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 11.sp)
            view.updates.isEmpty() -> Text("No package updates are listed for this node.", color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 11.sp)
            else -> {
                view.updates.take(if (showAll) Int.MAX_VALUE else UPDATE_ROWS_SHOWN).forEach { UpdateRow(it) }
                if (!showAll && view.updates.size > UPDATE_ROWS_SHOWN) MiniAction("Show all ${view.updates.size}") { showAll = true }
                Text("Read ${readClock(section.updatedAt)}", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted)
            }
        }
    }
}

internal fun updateVersionText(update: PackageUpdate): String = when {
    update.newVersion == null -> update.oldVersion ?: "—"
    update.oldVersion == null -> "new ${update.newVersion}"
    else -> "${update.oldVersion} → ${update.newVersion}"
}

@Composable private fun UpdateRow(update: PackageUpdate) {
    Column(
        Modifier.fillMaxWidth().drawBehind { drawLine(Tech.Edge.copy(alpha = .6f), Offset(0f, size.height), Offset(size.width, size.height), 1f) }.padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(update.name, Modifier.weight(1f, fill = false), fontFamily = Tech.Mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                update.origin?.let { if (it.equals("Proxmox", ignoreCase = true)) AttentionTag(it) else NeutralTag(it) }
            }
            Text(updateVersionText(update), fontFamily = Tech.Mono, fontSize = 10.5.sp, color = Tech.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        update.title?.let { Text(it, fontSize = 10.sp, color = Tech.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}
