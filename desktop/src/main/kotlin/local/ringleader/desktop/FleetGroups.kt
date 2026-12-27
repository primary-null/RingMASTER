package local.ringleader.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.ringleader.core.Guest
import local.ringleader.core.Overview

/** The fleet of one Datacenter Manager: a heading per server with what is wrong with it, then its nodes and guests. */
internal fun LazyListScope.remoteGroups(
    overview: Overview, guests: List<Guest>, narrowed: Boolean, order: (String, List<Guest>) -> List<Guest>,
    row: @Composable LazyItemScope.(guest: Guest, stale: Boolean) -> Unit,
) = overview.remotes.forEach { remote ->
    val members = guests.filter { it.scope == remote.scope }
    if (members.isEmpty() && remote.error == null && !remote.stale && narrowed) return@forEach
    item(key = "remote:${remote.scope}") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionLabel(if (remote.product == "pbs") "PBS remote" else "PDM remote", suffix = remote.scope)
            val problem = remote.error
            if (remote.stale || problem != null) {
                Text(if (remote.stale) "Stale. Last good rows kept. ${problem.orEmpty()}" else problem.orEmpty(),
                    color = if (remote.stale) Tech.Caution else Tech.Red, fontSize = Tech.Label, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (remote.product == "pbs") Text("Listed only. RingMASTER does not connect to this remote.", color = Tech.Muted, fontSize = Tech.Label)
            else if (members.isEmpty() && problem == null) NoGuests(narrowed)
        }
    }
    if (remote.product != "pbs") nodeGroups(remote.scope, members, order) { row(it, remote.stale) }
}

/** Guests under a plain heading per node, for readings that say nothing about the node itself. */
internal fun LazyListScope.nodeGroups(
    scope: String, members: List<Guest>, order: (String, List<Guest>) -> List<Guest>, row: @Composable LazyItemScope.(Guest) -> Unit,
) = members.groupBy { it.node }.entries.sortedBy { it.key }.forEach { (node, guests) ->
    item(key = "node:$scope:$node") { SectionLabel("Node", suffix = "${node.ifBlank { "Unknown" }} · ${guests.size}") }
    items(order("remote:$scope:$node", guests), key = { it.resource }) { row(it) }
}

@Composable internal fun NoGuests(narrowed: Boolean) =
    Text(if (narrowed) "No guests match these filters." else "No guests.", color = Tech.Muted, fontSize = Tech.Label)
