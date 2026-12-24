@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

/*
 * What rows with fixed columns become in a narrow window. A row that does not fit takes the room from its flexible cell,
 * and that cell holds the name. Here the name comes first, whole, and the rest wraps below it.
 */

/** Draws [narrow] below [limit], else [wide]. Large text needs the room sooner, so the limit grows with the text size. */
@Composable internal fun ByWidth(limit: Dp, narrow: @Composable () -> Unit, wide: @Composable () -> Unit) {
    val textScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth()) { if (maxWidth < limit * textScale) narrow() else wide() }
}

/** One entry of a narrow list: its lines under each other, with the same rule below as the wide rows. */
@Composable internal fun NarrowEntry(indent: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth()
        .drawBehind { drawLine(Tech.Edge, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
        .padding(start = indent, top = 6.dp, bottom = 8.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp), content = content)

/** The parts of a narrow entry that may share a line: as many as fit, the rest on the next line. */
@Composable internal fun WrapLine(gap: Dp = 10.dp, content: @Composable FlowRowScope.() -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
        verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically, content = content)

@Composable private fun Mono(text: String, color: Color = Tech.Ink, modifier: Modifier = Modifier) =
    Text(text, modifier, fontFamily = Tech.Mono, fontSize = 11.sp, lineHeight = 16.sp, color = color)

@Composable internal fun NarrowSnapshot(snapshot: GuestSnapshot, depth: Int, rollback: Boolean, delete: Boolean, onRollback: () -> Unit, onDelete: () -> Unit) =
    NarrowEntry((depth * 12).coerceAtMost(72).dp) {
        WrapLine {
            Text(snapshot.name, fontSize = 13.sp)
            if (snapshot.current) HealthyTag("Now")
            if (snapshot.ram) AttentionTag("RAM")
        }
        WrapLine {
            if (!snapshot.snapstate.isNullOrBlank()) Mono("Incomplete: ${snapshot.snapstate}", Tech.Caution)
            else Mono(snapshot.time?.let { dateAndAge(it) } ?: "Current state", Tech.Muted)
        }
        if (!snapshot.current) WrapLine {
            MiniAction("Rollback", enabled = rollback, onClick = onRollback)
            MiniAction("Delete", enabled = delete, onClick = onDelete)
        }
    }

@Composable internal fun NarrowDisk(key: String, volume: String, storage: String?, size: String?, pending: Boolean) = NarrowEntry {
    WrapLine {
        Mono(key, Tech.Amber)
        Mono(size ?: "—")
        Mono(storage ?: "—", Tech.Muted)
    }
    Mono(volume, if (pending) Tech.Caution else Tech.Ink)
}

/** [tags]: the state tags of the adapter, the same ones the wide row ends with. */
@Composable internal fun NarrowNic(key: String, adapter: String, bridge: String?, vlan: String?, extras: String, tags: @Composable () -> Unit) = NarrowEntry {
    WrapLine {
        Mono(key, Tech.Amber)
        Mono(bridge?.let { "bridge $it" } ?: "—", Tech.Muted)
        vlan?.let { Mono("VLAN $it", Tech.Muted) }
        tags()
    }
    Mono(adapter, modifier = Modifier.identity())
    if (extras.isNotBlank()) Mono(extras, Tech.Muted, Modifier.identity())
}

/** The search box and the status filter above the guest list; under each other in a narrow list, unless the window is too short for the extra line. */
@Composable internal fun FleetFilterBar(narrow: Boolean, search: String, onSearch: (String) -> Unit, segments: List<Pair<String, Int>>,
    filter: String, onFilter: (String) -> Unit) {
    if (narrow) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompactSearchField(search, onSearch)
        Box(Modifier.horizontalScroll(rememberScrollState())) { SegmentedFilter(segments, filter, onFilter) }
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { CompactSearchField(search, onSearch) }
        SegmentedFilter(segments, filter, onFilter)
    }
}

/** The radio mark, state marks and tags of a guest in the list; what is beyond [budget] is "+n" with the rest in its tip. */
@Composable internal fun GuestRowMarks(guest: Guest, budget: Int) {
    GuestRadioMark(guest)
    val chips = (if (guest.template) minOf(2, budget) else budget).coerceAtLeast(if (guestPriorityMarks(guest).isNotEmpty()) 1 else 0)
    GuestMarks(guest, chips) { hidden ->
        HelpTip(hidden.joinToString(", ")) { Text("+${hidden.size}", fontSize = 9.sp, color = Tech.Muted, fontFamily = Tech.Mono, maxLines = 1) }
    }
}

/** One tailnet peer without the table's columns. [tags] and [action] are the ones the table row ends with. */
@Composable internal fun NarrowPeer(peer: TailscalePeer, path: String, direct: Boolean, seen: String,
    tags: @Composable () -> Unit, action: @Composable () -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        WrapLine(8.dp) {
            Box(Modifier.size(7.dp).background(if (peer.online) Tech.Green else Tech.Edge, CircleShape))
            Text(peer.hostName, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 12.sp, color = if (peer.online) Tech.Ink else Tech.Muted)
            tags()
        }
        WrapLine(12.dp) {
            Mono(peer.addresses.firstOrNull() ?: "—", Tech.Muted, Modifier.identity())
            Mono(peer.os ?: "—", Tech.Muted)
            Mono(path, if (direct) Tech.Green else Tech.Muted)
            Mono(if (peer.online) "seen now" else if (seen == "—") seen else "seen $seen", Tech.Muted)
            action()
        }
    }
