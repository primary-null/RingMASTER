package local.ringleader.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

internal data class AiHideChoice(val item: AiHiddenItem, val label: String)

internal class AiHideDraft(inventory: List<AiHideChoice>, hidden: Set<AiHiddenItem>) {
    var selected by mutableStateOf(hidden)
        private set
    private val known = inventory.associateBy { it.item }
    private val missing = hidden.filterNot { it in known }.map { item ->
        AiHideChoice(item, "${aiHideIdentity(item)} (no longer listed)")
    }

    fun choices(search: String): List<AiHideChoice> = (known.values + missing)
        .filter { it.label.contains(search.trim(), ignoreCase = true) }
        .sortedWith(compareBy({ it.item is AiHiddenItem.Guest }, { it.label }))

    fun select(item: AiHiddenItem, on: Boolean) {
        if (on && selected.size < AI_HIDDEN_LIMIT) selected = selected + item
        if (!on) selected = selected - item
    }

    val hasChoices get() = known.isNotEmpty() || missing.isNotEmpty()
}

private fun aiHideIdentity(item: AiHiddenItem): String {
    val identity = when (item) {
        is AiHiddenItem.Node -> "Node ${item.name}"
        is AiHiddenItem.Guest -> "${if (item.kind == AiGuestKind.Qemu) "VM" else "Container"} ${item.vmid}"
    }
    return item.remote?.let { "$identity · $it" } ?: identity
}

internal fun ResidentRuntime.sharingController(sessions: Sessions): AiSharingController? = aiSharing?.let { service ->
    AiSharingController(service, ::disconnectMcp, activity = aiActivity, inventory = { aiHideInventory(sessions.state.value, it) })
}

/** Uses only the saved profile's open workspace and its last inventory. */
internal fun aiHideInventory(sessions: SessionsState, profile: ConnectionProfile): List<AiHideChoice> {
    val overview = sessions.open.asSequence().filter { it.profileId == profile.id }.map { it.workspace.state.value }
        .firstOrNull { it.address == profile.origin && it.kind == profile.kind && it.overview != null }?.overview ?: return emptyList()
    return buildList {
        fun addNode(remote: String?, name: String) {
            val node = aiValidNodeNameOrNull(name)?.let { AiHiddenItem.Node(remote, it) } ?: return
            add(AiHideChoice(node, aiHideIdentity(node)))
        }
        overview.members.forEach { addNode(null, it.name) }
        overview.remotes.forEach { remote -> remote.nodes.forEach { addNode(remote.scope, it) } }
        for (guest in overview.guests) {
            val remote = guest.scope.ifEmpty { null }
            addNode(remote, guest.node)
            val kind = when (guest.kind) {
                "VM", "qemu" -> AiGuestKind.Qemu
                "Container", "lxc" -> AiGuestKind.Lxc
                else -> continue
            }
            if (guest.id !in AI_VMID_MIN..AI_VMID_MAX) continue
            val item = AiHiddenItem.Guest(remote, kind, guest.id)
            val name = sanitizeAiServerText(guest.name)
            val label = if (name == null) aiHideIdentity(item) else "$name · ${aiHideIdentity(item)}"
            add(AiHideChoice(item, label))
        }
    }.distinctBy { it.item }
}

@Composable
internal fun AiHideEditor(
    draft: AiHideDraft,
    saving: Boolean,
    error: String?,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val choices = remember(draft, search) { draft.choices(search) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Hidden nodes also hide their guests and storage.", color = Tech.Muted, fontSize = 12.sp)
        TechField(search, { search = it }, "Search nodes and guests", Modifier.fillMaxWidth().focusRequester(focus))
        LaunchedEffect(focus) { focus.requestFocus() }
        if (choices.isEmpty()) {
            val message = if (draft.hasChoices) "No matches." else "Open this connection to load its inventory."
            Text(message, color = Tech.Muted, fontSize = 12.sp)
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                items(choices, key = { it.item }) { choice ->
                    val checked = choice.item in draft.selected
                    TechCheck(
                        checked, { draft.select(choice.item, it) }, choice.label, Modifier.fillMaxWidth(),
                        enabled = !saving && (checked || draft.selected.size < AI_HIDDEN_LIMIT),
                    )
                }
            }
        }
        if (draft.selected.size == AI_HIDDEN_LIMIT) Text("Up to $AI_HIDDEN_LIMIT items.", color = Tech.Muted, fontSize = 12.sp)
        if (error != null) Text(error, color = Tech.Caution, fontSize = 12.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MiniAction(if (saving) "Saving…" else "Save hidden items", primary = true, enabled = !saving, onClick = onSave)
            MiniAction("Cancel", enabled = !saving, onClick = onCancel)
        }
    }
}
