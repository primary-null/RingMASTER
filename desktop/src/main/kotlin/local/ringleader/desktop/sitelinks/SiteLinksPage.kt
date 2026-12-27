package local.ringleader.desktop.sitelinks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import local.ringleader.core.ProfileDesk
import local.ringleader.core.sitelinks.*
import local.ringleader.desktop.*

/** Remember above the navigation switch. Page disposal cancels polling, session disposal also wipes the password. */
class SiteLinksSession internal constructor(internal val desk: ProfileDesk, internal val web: Boolean) : AutoCloseable {
    internal val local = LinkMonitor(TailscaleLinks())
    private var router: MikroTik? = null
    internal var monitor by mutableStateOf<LinkMonitor?>(null)
        private set
    internal var address by mutableStateOf("")
    internal var user by mutableStateOf("")

    internal fun replace(next: MikroTik?) {
        router?.close()
        router = next
        monitor = next?.let(::LinkMonitor)
    }

    override fun close() = replace(null)
}

@Composable fun rememberSiteLinksSession(desk: ProfileDesk, web: Boolean): SiteLinksSession {
    val session = remember(desk, web) { SiteLinksSession(desk, web) }
    DisposableEffect(session) { onDispose { session.close() } }
    return session
}

@Composable private fun watch(monitor: LinkMonitor?): Snapshot? = key(monitor) {
    if (monitor == null) null else {
        LaunchedEffect(monitor) { monitor.watch() }
        monitor.state.collectAsState().value
    }
}

@Composable fun SiteLinksPage(session: SiteLinksSession, sdn: SiteAdapter?, modifier: Modifier = Modifier, visible: Boolean = true) {
    if (!visible) return
    val sdnMonitor = remember(sdn) { sdn?.let(::LinkMonitor) }
    val data = mapOf(
        Source.Tailnet to watch(if (session.web) null else session.local),
        Source.Router to watch(session.monitor),
        Source.Sdn to watch(sdnMonitor),
    )
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = Instant.now() } }
    SiteLinksContent(data, maxOf(now, Instant.now()), modifier, session.web) { RouterSetup(session) }
}

private val stamp = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss").withZone(ZoneId.systemDefault())

private fun age(instant: Instant?, now: Instant): String {
    if (instant == null || instant > now) return "not reported"
    val seconds = Duration.between(instant, now).seconds
    return when {
        seconds < 60 -> "$seconds s ago"
        seconds < 3600 -> "${seconds / 60} min ago"
        seconds < 86400 -> "${seconds / 3600} h ago"
        else -> "${seconds / 86400} d ago"
    }
}

private fun Health.color(): Color = when (this) {
    Health.Good -> Tech.Green
    Health.Poor, Health.Stale -> Tech.Caution
    Health.Down -> Tech.Red
    Health.Unknown, Health.OnlineIdle -> Tech.Muted
}

private val Health.mark get() = when (this) {
    Health.Good -> "●"
    Health.Poor -> "▲"
    Health.Down -> "×"
    Health.Unknown -> "?"
    Health.OnlineIdle -> "○"
    Health.Stale -> "◷"
}

private val Health.label get() = if (this == Health.OnlineIdle) "Online and idle" else name

private data class Reading(val source: Source, val report: Report, val link: Link, val assessment: Assessment) {
    val id get() = listOf(source.title, report.topic, link.name, link.route?.group.orEmpty())
    val state get() = assessment.state
}

@Composable private fun Label(text: String, modifier: Modifier = Modifier, color: Color = Tech.Muted) {
    Text(text, modifier, color = color, fontSize = Tech.Body, fontFamily = Tech.Sans)
}

@Composable private fun Path(start: String, through: String, end: String, state: Health?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Label(start, Modifier.weight(1.1f), Tech.Ink)
        Label("→")
        Label(through, Modifier.weight(1.3f).identity(), Tech.Ink)
        Label("→")
        Label(end, Modifier.weight(1.4f).identity(), Tech.Ink)
        if (state != null) Label("${state.mark} ${state.label}", Modifier.weight(1f), state.color())
        else Label("No reading", Modifier.weight(1f))
    }
}

@Composable private fun Paths(rows: List<Reading>, router: Snapshot?, selected: Reading?, now: Instant) {
    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel("Paths")
        val peer = selected?.takeIf { it.source == Source.Tailnet } ?: rows.firstOrNull { it.link.signal == Signal.PeerActive }
            ?: rows.firstOrNull { it.source == Source.Tailnet }
        Path("This computer", peer?.link?.path?.substringAfter("→ ") ?: "Tailscale", peer?.link?.name ?: "Peers", peer?.state)
        val defaults = rows.filter { it.link.route != null }
        val active = defaults.filter { it.link.route?.active == true }
        val uplinks = active.ifEmpty { rows.filter { it.link.wan && it.report.topic != "WAN list" } }
        if (uplinks.isEmpty()) Path("Router", "Uplinks", "Default path unknown", null)
        for (item in uplinks.take(6)) {
            val route = item.link.route
            val prefix = if (item.state == Health.Stale) "Last seen" else if (route == null) "WAN" else "Active"
            Path("Router", item.link.name, "$prefix ${route?.group.orEmpty()}", item.state)
            val election = route?.group?.let { router?.elections?.get(it) }
            if (election != null && item.link.name in election.paths) {
                val before = election.previous
                val info = if (before == null) "First observed" else "Change observed from ${before.joinToString().ifEmpty { "no active route" }}"
                Label("$info · ${stamp.format(election.observed)}", Modifier.identity())
            }
        }
        if (uplinks.size > 6) Label("${uplinks.size - 6} more uplinks below")
        for (change in router?.elections?.values.orEmpty().filter { it.paths.isEmpty() && it.previous != null }.take(6)) {
            val report = router?.reports?.firstOrNull { it.topic == change.group.substringBefore(" ·") + " defaults" }
            if (report != null && report.problem == null && Duration.between(report.at, now).seconds < 60) {
                Label("${change.group} · Last active path disappeared at ${stamp.format(change.observed)}", Modifier.identity(), Tech.Caution)
            }
        }
        val site = selected?.takeIf { it.report.topic.endsWith("· peers") || it.report.topic == "WireGuard" }
            ?: rows.firstOrNull { it.report.topic.endsWith("· peers") || it.report.topic == "WireGuard" }
        Path(if (site?.source == Source.Router) "Router" else "Proxmox VE", site?.link?.path ?: "WireGuard",
            site?.link?.name ?: "Site peers", site?.state)
        Label("Select a link below to inspect its path. Changes are observed only while this page is open.")
        if (defaults.any { it.link.signal == Signal.Selected }) Label("An active route alone does not confirm internet access.")
    }
}

private fun Link.values(now: Instant): String? {
    fun number(n: Double) = String.format(Locale.ROOT, "%.3f", n).trimEnd('0').trimEnd('.')
    return listOfNotNull(
        delayMs?.let { "Delay ${number(it)} ms" },
        lossPercent?.let { "Loss ${number(it)}%" },
        handshake?.let { "Handshake ${age(it, now)}" },
    ).joinToString(" · ").ifEmpty { null }
}

@Composable private fun LinkRow(item: Reading, now: Instant, open: Boolean, select: () -> Unit) {
    val link = item.link
    TechPanel(Modifier.fillMaxWidth().semantics { selected = open }, rail = item.state.color(), selected = open, onClick = select) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${item.state.mark} ${item.state.label}", color = item.state.color(), fontWeight = FontWeight.Bold, fontSize = Tech.Body)
            Text(link.name, Modifier.weight(1f).identity(), color = Tech.Ink, fontWeight = FontWeight.Bold, fontSize = Tech.Body)
            Label(age(item.report.at, now))
        }
        Label("${item.source.title} · ${item.report.topic} · ${link.path}", Modifier.identity(), Tech.Ink)
        link.values(now)?.let { Label(it) }
        Label(item.assessment.reason)
        if (open) {
            Spacer(Modifier.height(8.dp))
            SectionLabel("Details")
            link.detail?.let { Label(it, Modifier.identity(), Tech.Ink) }
            Label("Read ${stamp.format(item.report.at)} · Last handshake ${link.handshake?.let(stamp::format) ?: "not reported"}")
            if (link.delayMs == null || link.lossPercent == null) {
                Label(when {
                    link.delayMs != null -> "Loss not reported"
                    link.lossPercent != null -> "Delay not reported"
                    else -> "Delay and loss not reported"
                })
            }
            if (item.source == Source.Tailnet) Label("This computer’s view only. It cannot measure a path between remote sites.")
            if (item.report.topic == "Netwatch") Label("This target has no confirmed association with a particular uplink.")
        }
    }
}

/** Ordinary router ports are not site links: an unplugged one is not a fault, so only the uplinks are listed. */
internal fun uplinkNote(report: Report): String? {
    val others = report.links.count { !it.wan }
    return when {
        others == 0 -> null
        others == report.links.size -> "MikroTik · No uplinks. Add them to the router’s WAN interface list to see them here."
        else -> "MikroTik · $others other router ${if (others == 1) "interface" else "interfaces"} not shown"
    }
}

@Composable internal fun SiteLinksContent(
    data: Map<Source, Snapshot?>, now: Instant, modifier: Modifier = Modifier, web: Boolean = false, setup: @Composable () -> Unit,
) {
    var showSetup by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<List<String>?>(null) }
    val notes = mutableListOf<String>()
    val rows = buildList<Reading> {
        for ((source, snapshot) in data) {
            when {
                snapshot == null -> notes += when (source) {
                    Source.Sdn -> "Open a direct Proxmox VE connection for site networks."
                    Source.Router -> "MikroTik is not connected."
                    Source.Tailnet -> "Local Tailscale is unavailable in browser mode."
                }
                snapshot.reports.isEmpty() -> notes += "${source.title} · Reading…"
                else -> for (report in snapshot.reports) {
                    if (report.problem != null) notes += "${source.title} · ${report.topic} · ${report.problem?.message}"
                    else if (report.links.isEmpty()) notes += "${source.title} · ${report.topic} · No visible entries · ${age(report.at, now)}"
                    val ports = source == Source.Router && report.topic == "Interfaces"
                    if (ports) uplinkNote(report)?.let { notes += it }
                    for (link in report.links) {
                        if (ports && !link.wan) continue
                        if (report.topic == "WAN list" && snapshot.reports.any { ports ->
                                ports.topic == "Interfaces" && ports.links.any { it.name == link.name }
                            }) continue
                        add(Reading(source, report, link, health(link, report.at, now, report.problem != null)))
                    }
                }
            }
        }
    }.sortedBy { if (it.link.route != null) 0 else if (it.link.wan) 1 else if (it.report.topic == "Interfaces") 3 else 2 }
    val selected = rows.firstOrNull { it.id == selection }
    LazyColumn(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(10.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("Site links", Modifier.weight(1f))
                if (!web) MiniAction(if (showSetup) "Close setup" else "MikroTik setup") { showSetup = !showSetup }
            }
        }
        item { Paths(rows, data[Source.Router], selected, now) }
        if (showSetup && !web) item { setup() }
        if (notes.isNotEmpty()) item {
            TechPanel(Modifier.fillMaxWidth()) {
                for (note in notes.distinct()) Label(note, Modifier.identity())
            }
        }
        item {
            HelpTip("Select a link for details. Unknown means the source cannot confirm health. Stale means a read failed or is a minute old.") {
                SectionLabel("Links", suffix = rows.size.toString())
            }
        }
        itemsIndexed(rows) { _, item -> LinkRow(item, now, item === selected) { selection = if (item === selected) null else item.id } }
    }
}
