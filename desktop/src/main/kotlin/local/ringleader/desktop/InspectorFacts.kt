package local.ringleader.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import kotlinx.coroutines.delay
import local.ringleader.core.*
import local.ringleader.desktop.metrics.pages.ageText

/** One line of the Inspector's facts. [identity] values are hidden while Showcase is on; [warn] draws the note in amber. */
internal data class InspectorFact(
    val label: String, val value: String, val note: String? = null, val help: String? = null,
    val fraction: Double? = null, val identity: Boolean = false, val warn: Boolean = false,
)

/** How long a guest stays selected before its address, backups and snapshots are read, so walking down the list reads nothing. */
private const val REPORT_SETTLE_MS = 700L

/** Whether the selected guest still needs its report: never read, or read while it was off and it runs now. */
internal fun guestReportWanted(state: WorkspaceState): Boolean {
    val guest = state.selected ?: return false
    if (!guestHasPage(state, guest) || !state.connected || state.stale || state.loading) return false
    // A guest whose own details could not be read is not asked for more.
    if (state.detailsLoading || state.detailsError != null || state.inspectionLoading) return false
    val report = state.inspection?.takeIf { it.resource == guest.resource } ?: return true
    return guest.status == "running" && report.addresses.error == GUEST_OFF_ADDRESSES
}

@Composable internal fun ReadGuestReport(state: WorkspaceState, workspace: Workspace) {
    val wanted = guestReportWanted(state)
    LaunchedEffect(state.connectionEpoch, state.selected?.resource, wanted) {
        if (!wanted) return@LaunchedEffect
        delay(REPORT_SETTLE_MS)
        workspace.inspectGuest()
    }
}

private fun InspectionSection<*>?.unread(label: String, loading: Boolean): InspectorFact = when {
    this?.error != null -> InspectorFact(label, "Unavailable", error, error)
    loading -> InspectorFact(label, "Reading…")
    else -> InspectorFact(label, "—", help = "Not read yet")
}

internal fun addressFact(guest: Guest, section: InspectionSection<List<String>>?, loading: Boolean): InspectorFact {
    if (guest.status != "running") return InspectorFact("Address", "—", GUEST_OFF_ADDRESSES)
    val all = section?.value ?: return section.unread("Address", loading || section?.error == GUEST_OFF_ADDRESSES)
    if (all.isEmpty()) return InspectorFact("Address", "None reported")
    // The ordinary IPv4 address first: a tunnel address carries its software in brackets.
    val first = all.firstOrNull { '.' in it && '(' !in it } ?: all.firstOrNull { '(' !in it } ?: all.first()
    return InspectorFact("Address", first.replace(Regex("/\\d+"), ""), (all.size - 1).takeIf { it > 0 }?.let { "+$it more" },
        all.joinToString("\n"), identity = true)
}

internal fun backupFact(section: InspectionSection<List<GuestBackup>>?, loading: Boolean, now: Long): InspectorFact {
    val label = "Last backup"
    val rows = section?.value ?: return section.unread(label, loading)
    val newest = rows.firstOrNull { it.time != null } ?: rows.firstOrNull()
    // An empty list with an error was not read in full, so it does not mean "no backup".
    if (newest == null) return if (section.error != null) section.unread(label, false) else InspectorFact(label, "None found")
    val (verified, warn) = backupVerificationText(newest, now)
    val size = newest.size?.let { iec(it.toDouble()) }
    val help = listOfNotNull(newest.storage, size, verified, section.error).joinToString("\n")
    return InspectorFact(label, newest.time?.let { ago(it, now) } ?: "Date unknown", if (warn) verified else newest.storage, help, warn = warn)
}

internal fun snapshotFact(section: InspectionSection<List<GuestSnapshot>>?, loading: Boolean, now: Long): InspectorFact {
    val rows = section?.value ?: return section.unread("Snapshots", loading)
    val saved = rows.filterNot { it.current }
    if (saved.isEmpty()) return InspectorFact("Snapshots", "None")
    val newest = saved.filter { it.time != null }.maxByOrNull { it.time!! }
    return InspectorFact("Snapshots", "${saved.size}", newest?.let { "newest ${ago(it.time!!, now)}" }, newest?.let { "Newest: ${it.name}" })
}

private fun ago(epoch: Long, now: Long) = "${ageText((now - epoch).coerceAtLeast(0L).toDouble())} ago"

private fun diskFact(state: WorkspaceState, guest: Guest, running: Boolean): InspectorFact {
    val limit = state.details?.diskLimitBytes ?: guest.metrics?.diskLimitBytes
    // Used space comes from the details read, or from the list row when the details do not carry it. No extra request.
    val used = if (running) guestDiskUsage(state.details?.diskBytes?.takeIf { it > 0L } ?: guest.metrics?.diskBytes, limit) else null
    if (used == null) return InspectorFact("Disk size", limit?.takeIf { it > 0L }?.let { iec(it.toDouble()) } ?: "—")
    return InspectorFact("Disk", "${iec(used.first.toDouble())} / ${iec(used.second.toDouble())}", fraction = memoryFraction(used.first, used.second))
}

/** Everything the Inspector states about a guest under its live tiles. A Datacenter Manager guest has no report to show. */
internal fun guestFacts(state: WorkspaceState, guest: Guest, now: Long = Instant.now().epochSecond): List<InspectorFact> {
    val running = guest.status == "running" && !guest.template
    val report = state.inspection?.takeIf { it.resource == guest.resource }
    val loading = state.inspectionLoading
    val own = guestHasPage(state, guest)
    return listOfNotNull(
        if (own && !guest.template) addressFact(guest, report?.addresses, loading) else null,
        diskFact(state, guest, running),
        if (own) backupFact(report?.backups, loading, now) else null,
        if (own) snapshotFact(report?.snapshots, loading, now) else null,
        if (running) InspectorFact("Uptime", shortUptime(guest.metrics?.uptimeSeconds)) else null,
        InspectorFact("Node", guest.node, identity = true),
        InspectorFact("Template", if (guest.template) "Yes" else "No"),
    )
}

/** Two columns. Values wrap to a second line instead of being cut at large text. */
@Composable internal fun InspectorFacts(facts: List<InspectorFact>) =
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        facts.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                pair.forEach { fact -> Box(Modifier.weight(1f)) { FactCell(fact) } }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }

@Composable private fun FactCell(fact: InspectorFact) = Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    val masked = if (fact.identity) Modifier.identity() else Modifier
    Text(fact.label.uppercase(), fontSize = 9.sp, lineHeight = 11.sp, letterSpacing = 1.sp, color = Tech.Muted, fontFamily = Tech.Mono, maxLines = 1)
    HelpTip(fact.help ?: fact.value, identity = fact.identity) {
        Text(fact.value, masked, fontSize = 12.sp, lineHeight = 15.sp, fontFamily = Tech.Mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    fact.note?.let {
        Text(it, fontSize = 10.sp, lineHeight = 12.sp, color = if (fact.warn) Tech.Caution else Tech.Muted, fontFamily = Tech.Mono,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    fact.fraction?.let { UsageBar(it, Modifier.fillMaxWidth(), thresholds = MetricThresholds.Capacity) }
}
