@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.Guest
import local.ringleader.desktop.ApartOrWrapped
import local.ringleader.desktop.Dismiss
import local.ringleader.desktop.HelpTip
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechAction
import local.ringleader.desktop.TechCheck
import local.ringleader.desktop.TechDialog
import local.ringleader.desktop.TechField
import local.ringleader.desktop.focusRing
import local.ringleader.desktop.identity
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.formatMetricDateTime

/** Compact toolbar controls for saved metric sets (Save, quick open chips, Manage). */
@Composable
internal fun FleetSavedSetsBar(
    sets: List<SavedMetricSet>,
    activeSetId: String?,
    canSave: Boolean,
    onOpen: (SavedMetricSet) -> Unit,
    onRequestSave: () -> Unit,
    onRequestManage: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        sets.take(3).forEach { set ->
            val active = set.id == activeSetId
            HelpTip("Open saved set: ${set.name}") {
                MiniAction(set.name, primary = active) { onOpen(set) }
            }
        }
        if (sets.isNotEmpty()) {
            HelpTip("Open, rename or delete saved sets") {
                MiniAction("Sets (${sets.size})", onClick = onRequestManage)
            }
        }
        HelpTip("Save current metric, range and compared targets") {
            MiniAction("Save set", enabled = canSave, onClick = onRequestSave)
        }
    }
}

/** Dialog for saving the current metric, range and comparison targets as a named set. */
@Composable
internal fun FleetSaveSetDialog(
    metric: FleetMetric,
    targetsCount: Int,
    timeView: MetricTimeView,
    onSave: (name: String) -> String?,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var submitError by remember { mutableStateOf<String?>(null) }
    val fieldFocus = remember { FocusRequester() }
    val liveError = if (name.isEmpty()) submitError else (savedSetNameError(name) ?: submitError)
    val rangeText = timeView.preset?.label
        ?: "${formatMetricDateTime(timeView.from)} to ${formatMetricDateTime(timeView.to)}"

    TechDialog(
        title = "Save metric set",
        subtitle = "Saved per server connection (up to $MAX_SAVED_SETS sets).",
        onDismiss = onDismiss,
        width = 440.dp,
        dismiss = Dismiss.Soft,
        initialFocus = fieldFocus,
        actions = {
            TechAction("Save", active = true, enabled = savedSetNameError(name) == null) {
                val err = onSave(name)
                if (err == null) onDismiss() else submitError = err
            }
            TechAction("Cancel", onClick = onDismiss)
        },
    ) {
        TechField(
            value = name,
            onValue = {
                name = it.take(MAX_SET_NAME_LENGTH + 4)
                submitError = null
            },
            label = "Set name",
            placeholder = "Database servers",
            error = liveError,
            hint = "${name.trim().length} / $MAX_SET_NAME_LENGTH characters",
            modifier = Modifier.focusRequester(fieldFocus),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .background(Tech.Raised, Tech.Control)
                .border(1.dp, Tech.Edge, Tech.Control)
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("INCLUDES", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted)
            Text(
                "Metric: ${metric.label} · Range: $rangeText · Compared: $targetsCount",
                fontSize = 12.sp,
                color = Tech.Ink,
            )
        }
    }
}

/** Dialog to open, rename, or delete saved metric sets for the active server connection. */
@Composable
internal fun FleetManageSetsDialog(
    sets: List<SavedMetricSet>,
    activeSetId: String?,
    onOpen: (SavedMetricSet) -> Unit,
    onRename: (id: String, newName: String) -> String?,
    onDelete: (id: String) -> String?,
    onDismiss: () -> Unit,
) {
    var editingId by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }

    TechDialog(
        title = "Saved metric sets",
        subtitle = "${sets.size} of $MAX_SAVED_SETS saved for this server.",
        onDismiss = onDismiss,
        width = 520.dp,
        dismiss = Dismiss.Light,
        actions = { TechAction("Close", onClick = onDismiss) },
    ) {
        if (errorText != null) {
            Text(errorText!!, fontSize = 11.sp, color = Tech.Red)
        }
        if (sets.isEmpty()) {
            Text("No saved sets for this server yet.", fontSize = 12.sp, color = Tech.Muted)
        } else {
            sets.forEach { set ->
                val isEditing = editingId == set.id
                val rangeLabel = set.range?.label ?: "Custom range"
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (set.id == activeSetId) Tech.Raised else Tech.Panel, Tech.Control)
                        .border(1.dp, if (set.id == activeSetId) Tech.Amber else Tech.Edge, Tech.Control)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isEditing) {
                        TechField(
                            value = editingName,
                            onValue = { editingName = it.take(MAX_SET_NAME_LENGTH + 4); errorText = null },
                            label = "New name",
                            error = savedSetNameError(editingName),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MiniAction("Save name", primary = true, enabled = savedSetNameError(editingName) == null) {
                                val err = onRename(set.id, editingName)
                                if (err == null) {
                                    editingId = null
                                    errorText = null
                                } else {
                                    errorText = err
                                }
                            }
                            MiniAction("Cancel") { editingId = null; errorText = null }
                        }
                    } else {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = ApartOrWrapped,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f, fill = false)) {
                                Text(
                                    set.name,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Tech.Ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${set.metric.label} · $rangeLabel · ${set.targets.size} target(s)",
                                    fontFamily = Tech.Mono,
                                    fontSize = 10.sp,
                                    color = Tech.Muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                MiniAction("Open", primary = true) { onOpen(set); onDismiss() }
                                MiniAction("Rename") {
                                    editingId = set.id
                                    editingName = set.name
                                    errorText = null
                                }
                                MiniAction("Delete") {
                                    errorText = onDelete(set.id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Keyboard-navigable dialog to choose up to 6 running guests or nodes for the comparison chart. */
@Composable
internal fun FleetComparePickerDialog(
    guests: List<Guest>,
    nodes: List<FleetNodeInfo>,
    selected: Map<FleetTarget, Int>,
    showCluster: Boolean,
    onToggle: (FleetTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    var filter by remember { mutableStateOf("") }
    val searchFocus = remember { FocusRequester() }
    val matchingGuests = remember(guests, filter) {
        guests.filter { matchesGuestFilter(it, filter, null) }
    }
    val matchingNodes = remember(nodes, filter) {
        val q = filter.trim().lowercase()
        if (q.isEmpty()) nodes
        else nodes.filter { q in it.name.lowercase() || q in it.scope.lowercase() }
    }
    val full = selected.size >= MAX_COMPARISON_TARGETS

    TechDialog(
        title = "Choose guests or nodes to compare",
        subtitle = "${selected.size} of $MAX_COMPARISON_TARGETS chosen.",
        onDismiss = onDismiss,
        width = 480.dp,
        dismiss = Dismiss.Light,
        initialFocus = searchFocus,
        actions = { TechAction("Done", active = true, onClick = onDismiss) },
    ) {
        TechField(
            value = filter,
            onValue = { filter = it },
            label = "Filter",
            placeholder = "Name, VM ID, node, or tag",
            modifier = Modifier.focusRequester(searchFocus),
        )
        LazyColumn(
            Modifier.fillMaxWidth().height(320.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (matchingNodes.isNotEmpty()) {
                item(key = "header-nodes") {
                    Text("NODES", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted, modifier = Modifier.padding(top = 4.dp))
                }
                items(matchingNodes, key = { it.target.stableId }) { node ->
                    val checked = node.target in selected
                    val label = node.displayName(showCluster)
                    TechCheck(
                        checked = checked,
                        onChange = { onToggle(node.target) },
                        label = label,
                        enabled = checked || !full,
                        modifier = Modifier.fillMaxWidth().identity().semantics {
                            contentDescription = if (checked) "Remove node $label from comparison" else "Add node $label to comparison"
                        },
                    )
                }
            }
            if (matchingGuests.isNotEmpty()) {
                item(key = "header-guests") {
                    Text("RUNNING GUESTS", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted, modifier = Modifier.padding(top = 6.dp))
                }
                items(matchingGuests, key = { it.resource.toString() }) { guest ->
                    val target = FleetTarget.GuestTarget(guest.resource)
                    val checked = target in selected
                    val label = "${guestDisplayName(guest, showCluster)} (${guest.id} · ${guest.node})"
                    TechCheck(
                        checked = checked,
                        onChange = { onToggle(target) },
                        label = label,
                        enabled = checked || !full,
                        modifier = Modifier.fillMaxWidth().identity().semantics {
                            contentDescription = if (checked) "Remove $label from comparison" else "Add $label to comparison"
                        },
                    )
                }
            }
            if (matchingNodes.isEmpty() && matchingGuests.isEmpty()) {
                item(key = "empty") {
                    Text("No matching guests or nodes.", fontSize = 12.sp, color = Tech.Muted, modifier = Modifier.padding(vertical = 8.dp))
                }
            }
        }
    }
}

/** Compact keyboard-accessible toggle pill used across sections. */
@Composable
internal fun FilterPill(
    label: String,
    active: Boolean,
    description: String = label,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        Modifier
            .heightIn(min = 26.dp)
            .focusRing(focused, Tech.Control, gap = 2.dp)
            .background(if (active) Tech.AmberWash else Tech.Panel, Tech.Control)
            .border(1.dp, if (active) Tech.Amber else Tech.Edge, Tech.Control)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontFamily = Tech.Mono,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) Tech.Amber else Tech.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
