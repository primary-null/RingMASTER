package local.ringleader.desktop.backups

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.PDM_KIND
import local.ringleader.core.WorkspaceState
import local.ringleader.core.backups.BackupAssessment
import local.ringleader.core.backups.BackupCopies
import local.ringleader.core.backups.BackupGuest
import local.ringleader.core.backups.BackupGuestKey
import local.ringleader.core.backups.BackupJob
import local.ringleader.core.backups.BackupOverview
import local.ringleader.core.backups.BackupProblem
import local.ringleader.core.backups.BackupReader
import local.ringleader.core.backups.BackupScanProgress
import local.ringleader.core.backups.BackupState
import local.ringleader.core.backups.assessBackups
import local.ringleader.desktop.HelpTip
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.SectionLabel
import local.ringleader.desktop.StatusSilenceNotice
import local.ringleader.desktop.StatusTag
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechChoice
import local.ringleader.desktop.TechField
import local.ringleader.desktop.TechPanel
import local.ringleader.desktop.TechTag
import local.ringleader.desktop.identity

/** The page owns its read and scan lifetimes so leaving this connection cancels both. */
@Composable
fun BackupsPage(state: WorkspaceState, reader: BackupReader?) {
    when {
        state.kind == PDM_KIND -> BackupsMessage("Open the Proxmox cluster directly to see its backups.")
        !state.connected || reader == null -> BackupsMessage("Connect directly to a Proxmox cluster to see its backups.")
        else -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusSilenceNotice(state.overview)
            key(state.connectionEpoch, reader) { ConnectedBackupsPage(reader) }
        }
    }
}

@Composable
private fun BackupsMessage(message: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel("Backups")
        TechPanel(Modifier.fillMaxWidth()) { BackupText(message) }
    }
}

@Composable
private fun ConnectedBackupsPage(reader: BackupReader) {
    var overview by remember { mutableStateOf<BackupOverview?>(null) }
    var copies by remember { mutableStateOf<BackupCopies?>(null) }
    var progress by remember { mutableStateOf<BackupScanProgress?>(null) }
    var scan by remember { mutableStateOf<Job?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var now by remember { mutableStateOf(Instant.now()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(refresh) {
        val loaded = withContext(Dispatchers.IO) { reader.overview() }
        overview = loaded
        now = Instant.now()
        loading = false
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = Instant.now()
        }
    }
    BackupsView(
        overview = overview, copies = copies, now = now, loading = loading, scanning = scan != null, progress = progress,
        onRefresh = { loading = true; refresh++ },
        onScan = {
            if (scan == null) scope.launch(start = CoroutineStart.LAZY) {
                try {
                    copies = null
                    copies = withContext(Dispatchers.IO) {
                        reader.scan { reading -> withContext(Dispatchers.Main.immediate) { progress = reading } }
                    }
                } catch (cancelled: CancellationException) {
                    copies = BackupCopies(Instant.now(), emptyList(), BackupProblem.Cancelled)
                    throw cancelled
                } finally {
                    progress = null
                    now = Instant.now()
                    scan = null
                }
            }.also { pending ->
                scan = pending
                pending.start()
            }
        },
        onCancel = { scan?.cancel() },
    )
}

private enum class BackupView(val label: String) {
    Guests("Guests"), Jobs("Jobs"), Templates("Templates");
    override fun toString() = label
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupsView(
    overview: BackupOverview?, copies: BackupCopies?, now: Instant, loading: Boolean, scanning: Boolean,
    progress: BackupScanProgress?, onRefresh: () -> Unit, onScan: () -> Unit, onCancel: () -> Unit,
) {
    var view by remember { mutableStateOf(BackupView.Guests) }
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All states") }
    var selected by remember { mutableStateOf<BackupGuestKey?>(null) }
    val assessments = remember(overview, copies, now) { overview?.let { assessBackups(it, copies, now) }.orEmpty() }
    val guests = overview?.guests?.value.orEmpty()
    val jobs = overview?.jobs?.value.orEmpty()
    val activeSelection = assessments.firstOrNull { it.guest.key == selected }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("Backups")
            MiniAction("Refresh", enabled = !loading && !scanning, onClick = onRefresh)
            if (scanning) MiniAction("Cancel storage check", onClick = onCancel)
            else MiniAction("Check backup storage", primary = true, enabled = overview != null && !loading, onClick = onScan)
            HelpTip("Checking backup storage asks each storage for its backup list.") {
                BackupText("?", muted = true)
            }
        }
        if (overview?.guests?.value != null) {
            val counts = BackupState.entries.associateWith { state -> assessments.count { it.state == state } }
            Text(buildAnnotatedString {
                counts.entries.forEachIndexed { index, (state, count) ->
                    if (index > 0) append("  ·  ")
                    withStyle(SpanStyle(color = if (count > 0) state.tint() else Tech.Muted, fontWeight = FontWeight.Bold)) { append("$count") }
                    append(" ${state.label.lowercase()}")
                }
            }, color = Tech.Ink, fontSize = 14.sp, lineHeight = 20.sp)
        }
        val storageMessage = when {
            progress != null -> "Checking storage ${progress.checked + 1} of ${progress.total} · ${progress.storage} on ${progress.node}"
            scanning -> "Finding backup storage…"
            copies == null -> "Backup storage has not been checked."
            else -> "Storage checked ${age(copies.readAt, now)} ago. ${copies.problem?.text.orEmpty()}".trimEnd()
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (loading) BackupText("Reading backup jobs and recent runs…", muted = true)
            else if (overview != null) {
                val problem = overview.guests.problem ?: overview.jobs.problem ?: overview.uncovered.problem ?: overview.history.problem
                BackupText("Overview read ${age(overview.readAt, now)} ago. ${problem?.text.orEmpty()}".trimEnd(), muted = true)
            }
            BackupText(storageMessage, Modifier.identity().semantics { liveRegion = LiveRegionMode.Polite }, muted = true)
        }
        TechChoice(BackupView.entries, view) { view = it }
        TechField(search, { search = it }, "Search backups", Modifier.fillMaxWidth().identity())
        if (view == BackupView.Guests) TechChoice(listOf("All states") + BackupState.entries.map { it.label }, filter) { filter = it }
        when (view) {
            BackupView.Guests -> GuestTable(
                assessments.filter { (filter == "All states" || it.state.label == filter) && it.guest.matches(search) },
                activeSelection, now, overview?.guests?.value != null, onSelect = { row -> selected = row.guest.key },
                onClose = { selected = null },
            )
            BackupView.Jobs -> JobList(jobs.filter { job -> job.matches(search, guests) }, guests, overview?.jobs?.value != null)
            BackupView.Templates -> TemplateList(guests.filter { it.template == true && it.matches(search) }, overview?.guests?.value != null)
        }
    }
}

@Composable
private fun GuestTable(
    rows: List<BackupAssessment>, selected: BackupAssessment?, now: Instant, available: Boolean,
    onSelect: (BackupAssessment) -> Unit, onClose: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tableWidth = maxOf(maxWidth, 795.dp)
        Column(Modifier.horizontalScroll(rememberScrollState()).width(tableWidth)) {
            if (rows.isNotEmpty()) Row(Modifier.background(Tech.Raised).fillMaxWidth().padding(horizontal = 15.dp, vertical = 8.dp)) {
                Heading("Guest", 1.65f); Heading("Node", 1f); Heading("State", 1.15f); Heading("Last good backup", 1.5f)
                Heading("Where", 1.15f); Heading("Size", 1.05f); Heading("Job", 1.2f); Heading("Next run", 1.3f)
            }
            LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (rows.isEmpty() && available) item { BackupText("No guests match this view.", muted = true) }
                items(rows, key = { "${it.guest.key.kind}-${it.guest.key.id}" }) { row ->
                    val open = selected?.guest?.key == row.guest.key
                    val active = row.jobs.filter { it.enabled }
                    val next = active.mapNotNull { it.nextRun?.takeIf { time -> time > now } }.minOrNull()
                    val rail = if (row.state == BackupState.Unknown) Tech.Edge else row.state.tint()
                    TechPanel(Modifier.fillMaxWidth(), selected = open, rail = rail, onClick = { if (open) onClose() else onSelect(row) }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1.65f).padding(end = 8.dp)) {
                                BackupText(row.guest.name, Modifier.identity(), strong = true)
                                BackupText("${row.guest.key.id}", Modifier.identity(), muted = true)
                            }
                            Cell(row.guest.node, 1f, identity = true)
                            Column(Modifier.weight(1.15f).padding(end = 8.dp)) {
                                TechTag(row.state.label, row.state.tint())
                            }
                            val lastGood = row.copy?.let { "${time(it.created)}\n${age(it.created, now)} ago" }
                                ?: row.runs.firstOrNull { !it.failed }?.let { "${time(it.finished)}\nRun succeeded · copy unseen" }
                            Cell(lastGood ?: "Unknown", 1.5f)
                            Cell(row.copy?.let { "${it.storage}\nvia ${it.node}" } ?: "Unknown", 1.15f, identity = true)
                            Cell(row.copy?.let { copy -> copy.bytes?.let { size(it, copy.approximateSize) } } ?: "Unknown", 1.05f)
                            Cell(active.firstOrNull()?.id?.let { if (active.size > 1) "$it +${active.size - 1}" else it }
                                ?: if (row.jobs.isEmpty()) "None seen" else "Disabled", 1.2f, identity = true)
                            Cell(next?.let(::time) ?: if (active.isEmpty()) "—" else "Unknown", 1.3f)
                        }
                    }
                    if (open) RunDetails(row, onClose)
                }
            }
        }
    }
}

@Composable
private fun RunDetails(row: BackupAssessment, onClose: () -> Unit) {
    TechPanel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Recent runs")
            MiniAction("Close details", onClick = onClose)
        }
        BackupText(row.reason)
        if (row.runs.isEmpty()) BackupText("No recent runs found.", muted = true)
        row.runs.take(12).forEach {
            val outcome = when { it.failed -> "Failed"; it.warnings -> "Succeeded with warnings"; else -> "Succeeded" }
            BackupText("${time(it.finished)}  ·  ${it.node}  ·  $outcome", Modifier.identity())
        }
        if (row.runs.size > 12) BackupText("Showing the latest 12 of ${row.runs.size} runs.", muted = true)
        if (row.jobs.isNotEmpty()) BackupText("Jobs · ${row.jobs.joinToString { it.id }}", Modifier.identity(), muted = true)
    }
}

@Composable
private fun JobList(jobs: List<BackupJob>, guests: List<BackupGuest>, available: Boolean) {
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (jobs.isEmpty() && available) item { BackupText("No jobs match this view.", muted = true) }
        items(jobs, key = { it.id }) { job ->
            val covered = guests.filter { job.covers(it) == true }
            val unknown = guests.any { job.covers(it) == null }
            TechPanel(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    BackupText(job.id, Modifier.identity(), strong = true)
                    StatusTag(if (job.enabled) "Enabled" else "Disabled", job.enabled)
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    JobFact("Schedule", job.schedule ?: "Unknown", Modifier.weight(1f))
                    JobFact("Storage", job.storage ?: "Default or unspecified", Modifier.weight(1f))
                    JobFact("Retention", job.retention ?: "No job override reported", Modifier.weight(1f))
                }
                val names = covered.joinToString { "${it.name} (${it.key.id})" }.ifBlank { "None seen" }
                JobFact("Guests covered", if (unknown) "Unknown" else names)
            }
        }
    }
}

@Composable
private fun TemplateList(guests: List<BackupGuest>, available: Boolean) {
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (guests.isEmpty() && available) item { BackupText("No templates match this view.", muted = true) }
        items(guests, key = { "${it.key.kind}-${it.key.id}" }) {
            TechPanel(Modifier.fillMaxWidth()) { BackupText("${it.name} (${it.key.id})  ·  ${it.node}", Modifier.identity()) }
        }
    }
}

@Composable
private fun RowScope.Cell(text: String, weight: Float, identity: Boolean = false) {
    val modifier = Modifier.weight(weight).padding(end = 8.dp)
    BackupText(text, if (identity) modifier.identity() else modifier)
}

@Composable
private fun RowScope.Heading(text: String, weight: Float) =
    Text(text.uppercase(), Modifier.weight(weight).padding(end = 8.dp), color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 10.sp,
        lineHeight = 14.sp, letterSpacing = .8.sp)

@Composable
private fun JobFact(label: String, value: String, modifier: Modifier = Modifier) = Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(label.uppercase(), color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = .8.sp)
    BackupText(value, Modifier.identity())
}

@Composable
private fun BackupText(text: String, modifier: Modifier = Modifier, muted: Boolean = false, strong: Boolean = false) {
    Text(text, modifier, color = if (muted) Tech.Muted else Tech.Ink, fontSize = if (strong) 14.sp else 12.sp,
        lineHeight = if (strong) 20.sp else 17.sp, fontWeight = if (strong) FontWeight.Bold else null)
}

private fun BackupState.tint(): Color = when (this) {
    BackupState.Protected -> Tech.Green
    BackupState.AtRisk -> Tech.Caution
    BackupState.NotCovered -> Tech.Red
    BackupState.Unknown -> Tech.Muted
}

private fun BackupGuest.matches(search: String) =
    name.contains(search, true) || node.contains(search, true) || key.id.toString().contains(search)

private fun BackupJob.matches(search: String, guests: List<BackupGuest>) =
    listOfNotNull(id, storage, node, schedule).any { it.contains(search, true) } || guests.any { covers(it) == true && it.matches(search) }

private val backupTime = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault())
private fun time(instant: Instant) = backupTime.format(instant)
private fun age(instant: Instant, now: Instant): String {
    val minutes = Duration.between(instant, now).toMinutes().coerceAtLeast(0)
    return when {
        minutes >= 1440 -> "${minutes / 1440}d ${minutes / 60 % 24}h"
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
        else -> "${minutes}m"
    }
}

private fun size(bytes: Long, approximate: Boolean): String {
    val display = when {
        bytes >= (1L shl 30) -> "%.1f GiB".format(bytes.toDouble() / (1L shl 30))
        bytes >= (1L shl 20) -> "%.1f MiB".format(bytes.toDouble() / (1L shl 20))
        bytes >= (1L shl 10) -> "%.1f KiB".format(bytes.toDouble() / (1L shl 10))
        else -> "$bytes B"
    }
    return if (approximate) "≈ $display" else display
}
