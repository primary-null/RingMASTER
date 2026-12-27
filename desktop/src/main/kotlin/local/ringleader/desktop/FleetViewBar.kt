package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import local.ringleader.core.*

/** Colours for every tag below, and what a click on one does: null where there is no list to filter. */
internal class TagLook(val style: TagStyle, val chosen: List<String>, val onToggle: ((String) -> Unit)?)
internal val LocalTagLook = compositionLocalOf { TagLook(TagStyle.Default, emptyList(), null) }

@Composable internal fun ProvideFleetTags(state: WorkspaceState, lens: FleetLens, content: @Composable () -> Unit) {
    val style = state.overview?.tagStyle ?: TagStyle.Default
    val look = remember(style, lens.tags, lens) { TagLook(style, lens.tags, lens::toggle) }
    CompositionLocalProvider(LocalTagLook provides look) { ProvideMotionBook(state, content) }
}

/** A guest's own page has no list to filter, so its tags only show their colours. */
@Composable internal fun WithoutTagFilter(content: @Composable () -> Unit) {
    val look = LocalTagLook.current
    val plain = remember(look.style) { TagLook(look.style, emptyList(), null) }
    CompositionLocalProvider(LocalTagLook provides plain, content)
}

private const val EVERYTHING = "Everything"
private const val GROUP_HELP = "List each tag's guests together, with totals. A guest with two tags is in both groups."

/** Saved views, grouping and the fleet's tags in one line that scrolls sideways when it is longer than the list. */
@Composable internal fun FleetViewBar(
    lens: FleetLens, facets: List<Pair<String, Int>>, search: String, onSearch: (String) -> Unit, status: String, onStatus: (String) -> Unit,
) {
    val store = lens.store
    if (store == null && facets.isEmpty()) return
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    val now = lens.view(lens.saved?.name.orEmpty(), search, status)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (store != null) ViewMenu(store, now, lens.saved, onSave = { naming = true }, onDelete = { deleting = it }) { view ->
            store.choose(view.name.ifEmpty { null })
            lens.apply(view); onSearch(view.search); onStatus(view.status)
        }
        if (facets.isNotEmpty() || lens.byTag) {
            BarPill("Group by tag", lens.byTag, GROUP_HELP) { lens.byTag = !lens.byTag }
            Box(Modifier.width(1.dp).height(16.dp).background(Tech.Edge))
        }
        if (lens.tags.isNotEmpty()) {
            TagMatch.entries.forEach { mode -> BarPill(mode.label, lens.match == mode, mode.help) { lens.match = mode } }
            BarPill("Clear tags", false, "Show guests with any tags again", lens::clearTags)
        }
        facets.forEach { (tag, count) -> PveTag(tag, count = count) }
    }
    if (naming && store != null) NameView(store, { naming = false }) { name -> store.add(lens.view(name, search, status)) }
    deleting?.let { name ->
        val note = "This removes the saved filters only. No guest is changed."
        TechDialog("Delete the view “$name”?", { deleting = null }, width = 460.dp, subtitle = note, actions = {
            TechAction("Keep it", active = true) { deleting = null }
            TechAction("Delete view") { store?.delete(name); deleting = null }
        }) {}
    }
}

@Composable private fun ViewMenu(
    store: FleetViewStore, now: FleetView, saved: FleetView?, onSave: () -> Unit, onDelete: (String) -> Unit, onChoose: (FleetView) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val changed = now != (saved ?: FleetView())
    Box {
        val name = saved?.name ?: EVERYTHING
        MiniAction("View: " + (if (name.length > 24) name.take(23) + "…" else name) + (if (changed) " *" else "") + " ▾") { open = true }
        DropdownMenu(open, { open = false }, containerColor = Tech.Raised) {
            fun pick(action: () -> Unit): () -> Unit = { open = false; action() }
            ViewItem(EVERYTHING, saved == null, onClick = pick { onChoose(FleetView()) })
            store.views.forEach { view -> ViewItem(view.name, view.name == saved?.name, onClick = pick { onChoose(view) }) }
            HorizontalDivider(color = Tech.Edge)
            if (saved != null) ViewItem("Save changes to “${saved.name}”", enabled = changed, onClick = pick { store.replace(now) })
            ViewItem("Save as a new view…", onClick = pick(onSave))
            if (saved != null) ViewItem("Delete “${saved.name}”…", onClick = pick { onDelete(saved.name) })
        }
    }
}

@Composable private fun ViewItem(label: String, current: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) = DropdownMenuItem(
    text = {
        val ink = if (!enabled) Tech.Muted else if (current) Tech.Amber else Tech.Ink
        Text(label, fontSize = 13.sp, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    },
    enabled = enabled, onClick = onClick, modifier = Modifier.widthIn(max = 360.dp).semantics { selected = current })

/** [onSave] returns why the view was not saved, or null. */
@Composable private fun NameView(store: FleetViewStore, onClose: () -> Unit, onSave: (String) -> String?) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    TechDialog("Save this view", onClose, width = 460.dp, subtitle = "Keeps the search, status, tags, grouping and sorting.", initialFocus = focus, actions = {
        TechAction("Cancel", onClick = onClose)
        TechAction("Save view", active = true, enabled = store.nameError(name) == null) { error = onSave(name); if (error == null) onClose() }
    }) {
        TechField(name, { name = it; error = null }, "Name", Modifier.focusRequester(focus), placeholder = "Production",
            error = error ?: if (name.isBlank()) null else store.nameError(name))
    }
}

@Composable private fun BarPill(label: String, active: Boolean, help: String, onClick: () -> Unit) = HelpTip(help) {
    Box(Modifier.heightIn(min = 22.dp).border(1.dp, if (active) Tech.Amber else Tech.Edge, Tech.Control)
        .background(if (active) Tech.Amber.copy(alpha = .16f) else Color.Transparent, Tech.Control)
        .semantics { selected = active }.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center) {
        Text(label, fontSize = 11.sp, lineHeight = 14.sp, color = if (active) Tech.Amber else Tech.Ink, maxLines = 1, softWrap = false)
    }
}

/** The guests that carry one tag; [tag] is null for guests without any. Totals leave templates out, as the page's counts do. */
internal data class TagGroup(val tag: String?, val guests: List<Guest>) {
    private val live = guests.filter { !it.template && it.status.equals("running", true) }
    val running: Int = live.size
    /** Cores in use and cores given to the running guests, or null when the server reported neither. */
    val cores: Pair<Double, Double>? = live.mapNotNull { g ->
        val max = g.metrics?.maxCpu; val share = g.metrics?.cpuFraction
        if (max == null || share == null) null else share * max to max
    }.takeIf { it.isNotEmpty() }?.let { rows -> rows.sumOf { it.first } to rows.sumOf { it.second } }
    val memory: Pair<Long, Long>? = live.mapNotNull { g ->
        val used = g.metrics?.memoryBytes; val max = g.metrics?.memoryLimitBytes
        if (used == null || max == null) null else used to max
    }.takeIf { it.isNotEmpty() }?.let { rows -> rows.sumOf { it.first } to rows.sumOf { it.second } }
}

internal fun groupByTag(guests: List<Guest>): List<TagGroup> {
    val tagged = guests.flatMap { it.tags }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        .map { tag -> TagGroup(tag, guests.filter { tag in it.tags }) }
    val rest = guests.filter { it.tags.isEmpty() }
    return if (rest.isEmpty()) tagged else tagged + TagGroup(null, rest)
}

/** The fleet by tag. A server that could not be read is still named first, so missing guests are never silent. */
internal fun LazyListScope.tagGroups(
    guests: List<Guest>, remotes: List<FleetRemote>, order: (String?, List<Guest>) -> List<Guest>,
    row: @Composable LazyItemScope.(guest: Guest, index: Int, stale: Boolean) -> Unit,
) {
    remotes.filter { it.stale || it.error != null }.forEach { remote ->
        item(key = "remote:${remote.scope}") {
            val text = if (remote.stale) "Stale. Last good rows kept. ${remote.error.orEmpty()}" else remote.error.orEmpty()
            SectionLabel("PDM remote", suffix = remote.scope)
            Text(text, color = if (remote.stale) Tech.Caution else Tech.Red, fontSize = Tech.Label, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
    val stale = remotes.filter { it.stale }.map { it.scope }.toSet()
    var offset = 0
    groupByTag(guests).forEach { group ->
        val base = offset
        offset += group.guests.size
        val id = group.tag?.let { "tag:$it" } ?: "untagged"
        item(key = id) { TagHeaderRow(group) }
        itemsIndexed(order(group.tag, group.guests), key = { _, guest -> id to guest.resource }) { index, guest ->
            row(guest, base + index, guest.scope in stale)
        }
    }
}

@Composable private fun TagHeaderRow(group: TagGroup) = Row(
    Modifier.fillMaxWidth().heightIn(min = 30.dp).background(Tech.Black.copy(alpha = .55f)).horizontalScroll(rememberScrollState())
        .padding(horizontal = 10.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    if (group.tag != null) PveTag(group.tag)
    else Text("NO TAGS", fontFamily = Tech.Mono, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = Tech.Muted, maxLines = 1)
    HeaderFact((if (group.guests.size == 1) "1 guest" else "${group.guests.size} guests") + " · ${group.running} running")
    group.cores?.let { (used, all) -> HeaderFact(String.format(Locale.ROOT, "CPU %.1f / %.0f cores", used, all)) }
    group.memory?.let { (used, all) -> HeaderFact("MEM ${gib(used)} / ${gib(all)} GiB") }
}

@Composable private fun HeaderFact(text: String) =
    Text(text, fontFamily = Tech.Mono, fontSize = 10.sp, lineHeight = 14.sp, color = Tech.Muted, maxLines = 1, softWrap = false)
