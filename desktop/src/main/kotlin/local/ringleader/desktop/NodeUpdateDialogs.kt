package local.ringleader.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import local.ringleader.core.NODE_TOOLS_NODE_NOT_ONLINE
import local.ringleader.core.NodeMaintenanceAction
import local.ringleader.core.NodeMaintenanceConfirmation
import local.ringleader.core.PDM_KIND
import local.ringleader.core.RecordedMember
import local.ringleader.core.TerminalSession
import local.ringleader.core.TerminalTarget
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState

@Composable internal fun NodeUpdateConfirmationDialog(
    request: NodeMaintenanceConfirmation,
    onClose: () -> Unit,
    onConfirm: () -> Unit,
) {
    val upgrade = request.action == NodeMaintenanceAction.Upgrade
    val title = if (upgrade) "Upgrade node" else "Check for updates"
    val cancel = remember { FocusRequester() }
    StorageDialog(title, onClose, initialFocus = cancel, actions = {
        TechAction("Cancel", Modifier.focusRequester(cancel), onClick = onClose)
        TechAction(if (upgrade) "Open upgrade terminal" else "Check for updates", active = true, onClick = onConfirm)
    }) {
        Text("${request.node} · ${request.origin}", Modifier.identity(), color = Tech.Ink)
        if (upgrade) {
            Text("Upgrading this node may affect its guests. A new kernel may require a reboot.", color = Tech.Caution)
            Text("Review the package changes and answer prompts in the Proxmox terminal.", color = Tech.Ink)
        } else {
            Text("Fetch fresh package lists from this node's configured repositories.", color = Tech.Ink)
        }
    }
}

@Composable internal fun NodePackageUpdatesDialog(state: WorkspaceState, workspace: Workspace, member: RecordedMember, close: () -> Unit) {
    StorageDialog("Proxmox updates · ${member.name}", close, actions = { TechAction("Close", onClick = close) }) {
        when {
            state.kind == PDM_KIND -> Text("Open a direct Proxmox VE connection to manage node updates.", color = Tech.Muted)
            member.status != "online" -> Text(NODE_TOOLS_NODE_NOT_ONLINE, color = Tech.Muted)
            else -> NodeUpdatesPanel(state, workspace, member.name)
        }
    }
}

/**
 * The upgrade terminal, composed at the app's root: a node that briefly reads as offline, a changed layout or page, or an
 * expired session must not end it while apt is working. It keeps the state it opened with for the same reason.
 */
@Composable internal fun NodeUpgradeHost(workspace: Workspace) {
    val maintenance = workspace.nodeMaintenance
    val request = maintenance.activeUpgrade.collectAsState().value ?: return
    key(request) {
        val opened = remember { workspace.state.value }
        var session by remember { mutableStateOf<TerminalSession?>(null) }
        var closing by remember { mutableStateOf(false) }
        val end = { maintenance.endUpgrade(request) }
        NodeTerminalDialog(opened, workspace, TerminalTarget(request.node), {
            if (upgradeCloseNeedsConfirmation(session)) closing = true else end()
        }) { maintenance.openUpgrade(request).also { session = it } }
        if (closing) UpgradeCloseDialog(request.node, { closing = false }, end)
    }
}

/** A session with a reason has already ended, so closing its window interrupts nothing. */
internal fun upgradeCloseNeedsConfirmation(session: TerminalSession?) = session != null && session.reason == null

@Composable private fun UpgradeCloseDialog(node: String, keep: () -> Unit, end: () -> Unit) {
    val stay = remember { FocusRequester() }
    StorageDialog("Close the upgrade terminal?", keep, initialFocus = stay, actions = {
        TechAction("Keep open", Modifier.focusRequester(stay), active = true, onClick = keep)
        TechAction("Close terminal", onClick = end)
    }) {
        Text(node, Modifier.identity(), color = Tech.Ink)
        Text("Closing now stops an upgrade that is still running and can leave packages half installed.", color = Tech.Caution)
        Text("Close it once the upgrade has finished and the terminal shows a prompt.", color = Tech.Ink)
    }
}

@Composable internal fun NodeTerminalDialog(
    state: WorkspaceState,
    workspace: Workspace,
    target: TerminalTarget,
    close: () -> Unit,
    openUpgrade: (suspend () -> TerminalSession)? = null,
) {
    RegisterModal(ModalKind.Shell, null)
    Dialog(onDismissRequest = close, properties = DialogProperties(
        dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false,
    )) { SessionClipboardScope {
        Surface(
            Modifier.fillMaxWidth(.9f).fillMaxHeight(.88f).widthIn(max = 1400.dp), color = ringColors.surface,
            shape = Tech.Plate, border = BorderStroke(1.dp, Tech.Edge), shadowElevation = 12.dp,
        ) {
            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(14.dp, 3.dp).background(Tech.Amber))
                    Text(
                        if (openUpgrade == null) "NODE SHELL" else "PROXMOX UPGRADE", fontFamily = Tech.Mono,
                        fontSize = 12.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Bold, color = Tech.Muted,
                    )
                    Text(target.node, Modifier.weight(1f).identity(), fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Ink)
                    MiniAction("Close", onClick = close)
                }
                TerminalView(state, workspace, target, Modifier.weight(1f), openUpgrade = openUpgrade)
            }
        }
    } }
}
