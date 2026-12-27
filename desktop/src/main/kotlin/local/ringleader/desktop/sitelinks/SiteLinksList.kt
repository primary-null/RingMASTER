package local.ringleader.desktop.sitelinks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import local.ringleader.core.sitelinks.Health
import local.ringleader.core.sitelinks.Signal
import local.ringleader.desktop.*

/** Longer lists than this fold into one line, and get a search field once opened. */
internal const val FOLD_OVER = 10

/** Where a link stands on the page. Everything is in exactly one group. */
internal enum class LinkGroup(val label: String, val title: String) {
    Attention("Attention", "Needs attention"), Active("Active", "Active now"),
    Unconfirmed("Not confirmed", "Not confirmed"), Offline("Offline", "Offline"), Idle("Idle", "Online and idle"),
}

internal val Reading.group get() = when (state) {
    Health.Down, Health.Poor, Health.Stale -> LinkGroup.Attention
    Health.Good -> LinkGroup.Active
    Health.OnlineIdle -> LinkGroup.Idle
    // A device is often just switched off, so offline alone is no alarm.
    Health.Unknown -> if (link.signal == Signal.PeerOffline) LinkGroup.Offline else LinkGroup.Unconfirmed
}

/** What the person has opened, chosen and typed on this page. */
internal class LinkListState {
    var filter by mutableStateOf<LinkGroup?>(null)
    var selection by mutableStateOf<List<String>?>(null)
    private val open = mutableStateMapOf<String, Boolean>()
    private val search = mutableStateMapOf<String, String>()
    fun isOpen(fold: String) = open[fold] == true
    fun toggle(fold: String) { open[fold] = !isOpen(fold); search.remove(fold) }
    fun query(list: String) = search[list].orEmpty()
    fun query(list: String, value: String) { search[list] = value }
    fun select(item: Reading) { selection = if (selection == item.id) null else item.id }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun LinkFilters(groups: Map<LinkGroup, List<Reading>>, total: Int, list: LinkListState) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MiniAction("All $total", primary = list.filter == null) { list.filter = null }
        for (group in LinkGroup.entries) {
            val count = groups[group].orEmpty().size
            // A chosen filter stays in place when its last link leaves it.
            if (count > 0 || list.filter == group) MiniAction("${group.label} $count", primary = list.filter == group) { list.filter = group }
        }
    }

internal fun LazyListScope.linkGroups(groups: Map<LinkGroup, List<Reading>>, list: LinkListState, now: Instant) {
    val only = list.filter
    if (only != null) {
        val rows = groups[only].orEmpty()
        heading(only.title, rows.size)
        if (rows.isEmpty()) item { Label("None right now.") }
        else entries("only-$only", rows, list, now, full = only == LinkGroup.Attention)
        return
    }
    attention(groups[LinkGroup.Attention].orEmpty(), list, now)
    for (group in listOf(LinkGroup.Active, LinkGroup.Unconfirmed, LinkGroup.Idle)) {
        val rows = groups[group].orEmpty()
        if (rows.isEmpty() || rows.size > FOLD_OVER) continue
        heading(group.title, rows.size)
        entries(group.name, rows, list, now)
    }
    val folded = listOf(LinkGroup.Active, LinkGroup.Unconfirmed, LinkGroup.Offline, LinkGroup.Idle).filter {
        val size = groups[it].orEmpty().size
        size > FOLD_OVER || it == LinkGroup.Offline && size > 0
    }
    if (folded.isEmpty()) return
    heading("Everything else", null)
    for (group in folded) {
        val rows = groups.getValue(group)
        val (title, note) = when (group) {
            LinkGroup.Active -> "${rows.size} active now" to "working links"
            LinkGroup.Offline -> "${rows.size} offline" to "their paths can't be confirmed"
            LinkGroup.Idle -> "${rows.size} online and idle" to "no traffic with this computer"
            else -> "${rows.size} not confirmed" to "the source doesn't say if they work"
        }
        fold(group.name, rows.first().state, title, note, rows, list, now)
    }
}

/** Down first, then poor, then out of date. A source that stopped answering is one line, not one per link. */
private fun LazyListScope.attention(rows: List<Reading>, list: LinkListState, now: Instant) {
    if (rows.isEmpty()) return
    heading(LinkGroup.Attention.title, rows.size)
    val silent = rows.filter { it.state == Health.Stale }.groupBy { it.source }.filterValues { it.size > FOLD_OVER }
    entries("attention", rows.filter { it.state != Health.Stale || it.source !in silent }, list, now, full = true, search = false)
    for ((source, stale) in silent) {
        fold("stale-$source", Health.Stale, "${stale.size} ${source.title} links are out of date", "showing the last report", stale, list, now)
    }
}

private fun LazyListScope.heading(title: String, count: Int?) =
    item(key = "heading-$title") { SectionLabel(title, Modifier.padding(top = 6.dp), suffix = count?.toString()) }

private fun LazyListScope.fold(
    key: String, state: Health, title: String, note: String, rows: List<Reading>, list: LinkListState, now: Instant,
) {
    val open = list.isOpen(key)
    item(key = "fold-$key") {
        TechPanel(
            Modifier.fillMaxWidth().semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
            rail = if (open) Tech.Amber else state.color(), onClick = { list.toggle(key) },
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(state.mark, color = state.color())
                Text(title, color = Tech.Ink, fontWeight = FontWeight.Bold, fontSize = Tech.Body)
                Label(note, Modifier.weight(1f))
                Label(if (open) "▾" else "▸", color = if (open) Tech.Amber else Tech.Muted)
            }
        }
    }
    if (open) entries(key, rows, list, now)
}

/** One short row per link; the chosen one opens into its full card. [full] shows every link as a card. */
private fun LazyListScope.entries(
    key: String, rows: List<Reading>, list: LinkListState, now: Instant, full: Boolean = false, search: Boolean = rows.size > FOLD_OVER,
) {
    val query = if (search) list.query(key).trim() else ""
    if (search) item(key = "search-$key") {
        TechField(list.query(key), { list.query(key, it) }, "Search these ${rows.size}", Modifier.fillMaxWidth().identity())
    }
    val shown = if (query.isEmpty()) rows else rows.filter { it.link.name.contains(query, true) || it.link.path.contains(query, true) }
    if (shown.isEmpty()) {
        if (search) item(key = "none-$key") { Label("No link matches this search.") }
        return
    }
    items(shown, key = { "$key-${it.id}" }) { item ->
        val open = item.id == list.selection
        if (full || open) LinkRow(item, now, open) { list.select(item) } else ShortLinkRow(item, now) { list.select(item) }
    }
}

@Composable private fun ShortLinkRow(item: Reading, now: Instant, select: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = select).semantics { stateDescription = item.state.label }
        .padding(horizontal = 12.dp, vertical = 3.dp),
    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Label(item.state.mark, color = item.state.color())
    OneLine(item.link.name, Modifier.weight(1.2f), Tech.Ink)
    val facts = listOfNotNull(item.source.title, item.link.path.substringAfter("→ "), item.link.values(now))
    OneLine(facts.joinToString(" · "), Modifier.weight(1.5f), Tech.Muted)
    Label(age(item.report.at, now))
}

@Composable private fun OneLine(text: String, modifier: Modifier, color: Color) =
    Text(text, modifier.identity(), color = color, fontSize = Tech.Body, fontFamily = Tech.Sans, maxLines = 1, overflow = TextOverflow.Ellipsis)
