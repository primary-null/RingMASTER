package local.ringleader.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.*

private const val PACKAGES_SHOWN = 12
internal enum class PackageFilter { All, Proxmox, Security, Debian }

internal fun filterPackages(updates: List<PackageUpdate>, security: Set<String>, filter: PackageFilter): List<PackageUpdate> {
    fun proxmox(update: PackageUpdate) = update.origin.equals("Proxmox", ignoreCase = true)
    val shown = when (filter) {
        PackageFilter.All -> updates
        PackageFilter.Proxmox -> updates.filter(::proxmox)
        PackageFilter.Security -> updates.filter { it.name in security }
        PackageFilter.Debian -> updates.filterNot(::proxmox)
    }
    // What matters most comes first; the rest keeps its order.
    return shown.sortedBy { if (isKernelUpdate(it)) 0 else if (it.name in security) 1 else if (it.name == "pve-manager") 2 else 3 }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun NodeUpdateReview(
    state: WorkspaceState, workspace: Workspace, overview: NodeUpdateOverview, member: RecordedMember, onBack: () -> Unit, onRestart: () -> Unit,
) {
    val maintenance = workspace.nodeMaintenance
    val status by maintenance.result.collectAsState()
    val active by maintenance.activeUpgrade.collectAsState()
    val row = overview.nodes[member.name] ?: NodeUpdateRow()
    val updates = row.updates.value.orEmpty()
    val versions = row.versions.value
    val security = row.security
    var filter by remember(member.name) { mutableStateOf(PackageFilter.All) }
    var showAll by remember(member.name) { mutableStateOf(false) }
    var signIn by remember(member.name) { mutableStateOf(false) }
    var starting by remember(member.name) { mutableStateOf<NodeMaintenanceConfirmation?>(null) }
    var checking by remember(member.name) { mutableStateOf<NodeMaintenanceConfirmation?>(null) }
    val free = status?.running != true && active == null
    LaunchedEffect(member.name, row.updates.updatedAt, row.updates.loading) { if (!row.updates.loading) maintenance.updates.review(member.name) }
    LaunchedEffect(member.name) { workspace.refreshTasks(force = true) }
    starting?.let { NodeUpdateConfirmationDialog(it, { starting = null }) { maintenance.startUpgrade(it); starting = null } }
    checking?.let { NodeUpdateConfirmationDialog(it, { checking = null }) { maintenance.check(it); checking = null } }
    if (signIn) RootSignInDialog(member.name, { signIn = false }) { password, otp ->
        signIn = false
        try { maintenance.captureAsRoot(member.name, password, otp)?.let(maintenance::startUpgrade) } finally { password.close() }
    }

    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        MiniAction("← All nodes", onClick = onBack)
        Text(member.name, Modifier.identity(), color = Tech.Ink, fontSize = Tech.Section, fontWeight = FontWeight.SemiBold)
        val target = updates.firstOrNull { it.name == "pve-manager" }?.newVersion
        versions?.manager?.let { Text(if (target != null) "$it → $target" else it, color = Tech.Muted, fontFamily = Tech.Mono, fontSize = 12.sp) }
        Spacer(Modifier.weight(1f))
        MiniAction("Check for updates", enabled = free) { checking = maintenance.capture(member.name, NodeMaintenanceAction.Check) }
    }
    MaintenanceStatusLine(status?.takeIf { it.node == member.name }, maintenance::stopMoves)
    ReadNotices(row.updates)
    if (row.restarting) Text("This node is restarting. It is read again when it is back.", color = Tech.Ink, fontSize = 14.sp)
    if (versions?.restartNeeded == true && !row.restarting) TechPanel(Modifier.fillMaxWidth(), rail = Tech.Caution) {
        Text("Restart to use the new kernel", color = Tech.Ink, fontWeight = FontWeight.SemiBold)
        Text("Running ${versions.runningKernel}, installed ${versions.newestKernel}. If you pinned the older kernel, this is expected.",
            color = Tech.Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        MiniAction("Restart node…", primary = updates.isEmpty(), enabled = free, onClick = onRestart)
    }
    if (row.updates.value != null && updates.isEmpty()) {
        Text("No updates are listed. Check for updates to fetch a fresh list.", color = Tech.Ink, fontSize = 14.sp)
        return
    }
    if (updates.isEmpty()) return

    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TechPanel(Modifier.widthIn(min = 300.dp).weight(1f)) {
            SectionLabel("Before you start")
            Spacer(Modifier.height(6.dp))
            preUpdateChecks(state, overview, member).forEach { CheckRow(it) }
        }
        TechPanel(Modifier.widthIn(min = 300.dp).weight(1f)) {
            SectionLabel("What to expect")
            Spacer(Modifier.height(6.dp))
            if (updates.any(::isKernelUpdate)) CheckRow(PreUpdateCheck(CheckMark.Caution,
                "A new kernel is included. The node needs a restart afterwards, at a time you choose."))
            val running = nodeGuests(state, member).count { it.status == "running" }
            CheckRow(PreUpdateCheck(CheckMark.Unknown, if (running == 0) "No guests are running on this node."
                else "Running guests ($running) keep running during the update. They stop when the node restarts."))
            if (overview.cluster.value?.local == member.name)
                CheckRow(PreUpdateCheck(CheckMark.Unknown,
                    "You are connected through this node. The connection may drop for a moment while its services restart."))
        }
    }

    TechPanel(Modifier.fillMaxWidth()) {
        val fixes = security?.packages.orEmpty()
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Packages", suffix = updates.size.toString())
            Spacer(Modifier.weight(1f))
            PackageFilter.entries.forEach { one ->
                val n = filterPackages(updates, fixes, one).size
                MiniAction("${one.name} $n", primary = filter == one) { filter = one }
            }
        }
        security?.let { Text(securityWords(it), color = Tech.Muted, fontSize = 12.sp) }
        Spacer(Modifier.height(4.dp))
        val rows = filterPackages(updates, fixes, filter)
        rows.take(if (showAll) Int.MAX_VALUE else PACKAGES_SHOWN).forEachIndexed { i, update ->
            if (i > 0) HorizontalDivider(color = Tech.Edge.copy(alpha = .6f))
            PackageRow(update, update.name in fixes)
        }
        if (!showAll && rows.size > PACKAGES_SHOWN) MiniAction("Show all ${rows.size}") { showAll = true }
        Text("Read ${readClock(row.updates.updatedAt)}", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted)
    }

    val root = maintenance.upgradeAvailable()
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        Text(if (root) "Signed in as root@pam"
            else "Proxmox lets only root@pam install updates. You can sign in for this update without changing your connection.",
            Modifier.weight(1f).widthIn(min = 240.dp), color = Tech.Muted, fontSize = 13.sp)
        if (root) TechAction("Update this node", active = true, enabled = free) { starting = maintenance.capture(member.name, NodeMaintenanceAction.Upgrade) }
        else TechAction("Sign in as root and update", active = true, enabled = free) { signIn = true }
    }
}

private fun fixesWords(n: Int) = if (n == 1) "1 package fixes a Debian security issue." else "$n packages fix Debian security issues."

internal fun securityWords(scan: SecurityScan): String = when {
    !scan.done -> "Looking for security fixes in the changelogs: ${scan.checked} of ${scan.total}"
    scan.failed == 0 -> if (scan.packages.isEmpty()) "No Debian security fixes in this list." else fixesWords(scan.packages.size)
    else -> "${fixesWords(scan.packages.size)} ${scan.failed} ${if (scan.failed == 1) "changelog" else "changelogs"} could not be read, so there may be more."
}

@Composable private fun CheckRow(check: PreUpdateCheck) = Row(Modifier.padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
    val (mark, color) = when (check.mark) {
        CheckMark.Good -> "✓" to Tech.Green
        CheckMark.Caution -> "!" to Tech.Caution
        CheckMark.Unknown -> "–" to Tech.Muted
    }
    Text(mark, Modifier.width(12.dp), color = color, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    Text(check.text, color = Tech.Ink, fontSize = 13.sp)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PackageRow(update: PackageUpdate, security: Boolean) = Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Text(update.name, color = Tech.Ink, fontFamily = Tech.Mono, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (isKernelUpdate(update)) AttentionTag("Restart")
        if (security) TechTag("Security", Tech.Red)
        update.origin?.let { NeutralTag(it) }
        Spacer(Modifier.weight(1f))
        Text(updateVersionText(update), color = Tech.Ink, fontFamily = Tech.Mono, fontSize = 11.sp)
    }
    update.title?.let { Text(it, color = Tech.Muted, fontSize = 12.sp) }
}

/** The password goes to this one sign-in and nowhere else: it is not saved, and the open connection keeps its own identity. */
@Composable internal fun RootSignInDialog(node: String, close: () -> Unit, confirm: (SecretChars, String?) -> Unit) {
    val password = remember { TextFieldState() }
    var otp by remember { mutableStateOf("") }
    DisposableEffect(Unit) { onDispose { wipeSecretInput(password) } }
    fun submit() {
        if (password.text.isBlank()) return
        val secret = captureSecretInput(password) ?: return
        wipeSecretInput(password)
        confirm(secret, otp.ifBlank { null })
    }
    StorageDialog("Sign in as root@pam", close, actions = {
        TechAction("Cancel", onClick = close)
        TechAction("Sign in and update", active = true, enabled = password.text.isNotBlank(), onClick = ::submit)
    }) {
        Text("Used once to update $node. The password is not saved, and your connection stays as it is.", color = Tech.Ink)
        SecretInput(password, "Password for root@pam", onSubmit = ::submit)
        TechField(otp, { otp = it.filter { c -> !c.isWhitespace() }.take(64) }, "One-time code, if you use one")
        Text("Updating may affect this node's guests. You confirm the package changes in the next window.", color = Tech.Caution, fontSize = 13.sp)
    }
}
