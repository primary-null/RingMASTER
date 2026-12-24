package local.ringleader.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import local.ringleader.core.*

internal object DesktopUpdates {
    val checker by lazy {
        UpdateChecker(AppVersion.value, UpdatePreferences(AppData.configDir.resolve("updates.properties"), SaveStatus::notice))
    }
    val installer by lazy { desktopUpdatePlatform()?.let { installedUpdatePackage(it, runningHere = true) }?.let(::DesktopUpdateRun) }
}

internal val LocalUpdateInterruptions = staticCompositionLocalOf<() -> List<String>> { { emptyList() } }
/**
 * What a check contacts and what it sends, with no count of requests: redirects change how many there are, and the hosts do not
 * (UPDATE_HOSTS in core, which UpdatesCopyTest checks this text against). Same claims as the README: this User-Agent, nothing about you
 * or your servers.
 */
internal const val UPDATE_CONSENT =
    "A check contacts github.com for the signed update feed and its signature. It follows GitHub’s redirect to its release file server " +
        "(release-assets.githubusercontent.com), nowhere else. It sends only an ordinary HTTPS request with User-Agent RingMASTER/<version> " +
        "and nothing about you or your servers. GitHub sees normal web request details, including your IP address. " +
        "The package downloads from those same hosts when you choose to update."
private val updateWhen = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm").withZone(java.time.ZoneId.systemDefault())
private val updateDay = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy").withZone(java.time.ZoneId.systemDefault())
internal fun updateStateWords(state: UpdateState, consent: String? = null): String = when(state) {
    UpdateState.Disabled -> "Update checks are disabled by your packager."
    UpdateState.NotConfigured -> "Update checks are not set up in this build."
    UpdateState.NeedsConsent -> "Choose whether RingMASTER may check for updates."
    is UpdateState.Idle -> if (consent == "no") "Update checks are off." else "Ready to check for updates."
    UpdateState.Checking -> "Checking the signed update feed..."
    is UpdateState.UpToDate -> state.message
    is UpdateState.Available -> "RingMASTER ${state.update.manifest.version} is available."
    is UpdateState.Skipped -> "Version ${state.version} is skipped."
    is UpdateState.Failed -> state.reason
}
/** File name, exact declared size and SHA-256 of the offered package. */
internal fun offeredAssetLines(asset: UpdateAsset): List<String> = listOf(updateAssetName(asset), "${asset.size} bytes", asset.sha256)
@Composable internal fun UpdatesSettings(checker: UpdateChecker = DesktopUpdates.checker, preview: UpdateState? = null,
    installPreview: Pair<OfferedUpdate, UpdateInstallState>? = null) {
    if (LocalAppHost.current.web) return
    val actual by checker.state.collectAsState()
    val state = preview ?: actual
    val resident = LocalResident.current
    val interruptions = LocalUpdateInterruptions.current
    val scope = rememberCoroutineScope()
    var automatic by remember { mutableStateOf(checker.preferences.automatic) }
    var commandLine by remember { mutableStateOf(checker.preferences.updateFromCommandLine) }
    var install by remember { mutableStateOf<DesktopUpdateRun?>(null) }
    var showProgress by remember { mutableStateOf(true) }
    var browserNote by remember { mutableStateOf<String?>(null) }
    var consent by remember(preview) { mutableStateOf(if (preview == UpdateState.NeedsConsent) null else if (preview != null) "yes" else checker.preferences.consent) }
    val enabled = state !in listOf(UpdateState.Disabled, UpdateState.NotConfigured)
    LaunchedEffect(enabled, resident) {
        if (enabled && resident != null && preview == null) install = withContext(Dispatchers.IO) { DesktopUpdates.installer }
    }
    Text("Running ${AppVersion.value}",fontSize=18.sp,color=Tech.Ink)
    Text(updateStateWords(state, consent), fontSize = 13.sp, color = if (state is UpdateState.Available) Tech.Amber else Tech.Muted)
    fun open(url: String) {
        scope.launch {
            when (withContext(Dispatchers.IO) { openInBrowser(url) }) {
                BrowserLaunch.Failed -> { browserNote = null; SaveStatus.notice("The release page could not be opened: $url") }
                BrowserLaunch.Pending -> browserNote = "Browser launch still running."
                BrowserLaunch.Accepted -> browserNote = null
            }
        }
    }
    val updater = install
    val active = updater?.visible
    if (installPreview != null) {
        // For pictures: the same card, with nothing downloading behind it.
        UpdateProgressView(checker.version, installPreview.first, installPreview.second) {
            if (installPreview.second is UpdateInstallState.Downloading) MiniAction("Cancel download") {}
            if (installPreview.second == UpdateInstallState.ReadyToRestart) {
                MiniAction("Restart and update", primary = true) {}
                MiniAction("Later") {}
            }
        }
    } else if (enabled && resident != null && updater != null && active != null) {
        val progress by active.installation.state.collectAsState()
        if (showProgress) UpdateProgressView(
            checker.version, active.offer, progress, updater.handingOff,
            interruption = if (progress == UpdateInstallState.ReadyToRestart) interruptions() else emptyList(),
        ) {
            when (progress) {
                is UpdateInstallState.Downloading -> MiniAction("Cancel download") { active.installation.cancel() }
                UpdateInstallState.ReadyToRestart -> {
                    MiniAction("Restart and update", primary = true, enabled = !updater.handingOff) { updater.restart(resident) }
                    MiniAction("Later", enabled = !updater.handingOff) { showProgress = false }
                }
                is UpdateInstallState.Failed, UpdateInstallState.Cancelled -> {
                    MiniAction("Retry", primary = true) { updater.retry(resident) }
                    MiniAction("Open download page") { open(RELEASE_PAGE) }
                }
                else -> Unit
            }
        } else MiniAction("View update", primary = true) { showProgress = true }
    } else if (state is UpdateState.Available) {
        val m = state.update.manifest
        Column(Modifier.fillMaxWidth().border(1.dp,Tech.Amber,Tech.Control).background(Tech.Panel).padding(14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("RingMASTER ${m.version}",fontSize=18.sp,color=Tech.Amber)
            Text("Published ${updateDay.format(m.published)}",fontFamily=Tech.Mono,fontSize=11.sp,color=Tech.Muted)
            SelectionContainer { Text(m.notes,Modifier.fillMaxWidth().heightIn(max=170.dp).verticalScroll(rememberScrollState()),fontSize=12.sp,color=Tech.Ink) }
            SelectionContainer {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    offeredAssetLines(state.update.asset).forEach { line -> Text(line, Modifier.fillMaxWidth(), fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Muted) }
                }
            }
            if (enabled && commandLine && updater != null) UpdateCommand(state.update.asset.platform)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (enabled && !commandLine && updater != null) {
                    MiniAction("Update now", primary = true) { showProgress = true; updater.download(state.update) }
                }
                MiniAction("Skip this version") { checker.skip(m.version) }
                MiniAction("Open download page") { open(RELEASE_PAGE) }
            }
        }
    }
    Text("Last checked: ${checker.preferences.lastChecked?.let(updateWhen::format) ?: "Never"}",fontSize=11.sp,fontFamily=Tech.Mono,color=Tech.Muted)
    if (enabled && consent != "yes") {
        Text(UPDATE_CONSENT,fontSize=12.sp,color=Tech.Muted)
        MiniAction("Enable update checks") { checker.consent(true); consent="yes" }
    }
    MiniAction("Check now",enabled=enabled && consent == "yes" && state != UpdateState.Checking) { scope.launch { checker.check() } }
    Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        TechSwitch(automatic && consent == "yes", { automatic=it; checker.automatic(it) }, enabled=enabled && consent == "yes")
        Text("Check automatically",fontSize=13.sp,color=Tech.Ink)
    }
    if (enabled) {
        Text("How to update", fontSize = 13.sp, color = Tech.Ink)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniAction("In the app", primary = !commandLine) { commandLine = false; checker.preferences.setUpdateFromCommandLine(false) }
            MiniAction("Command line", primary = commandLine) { commandLine = true; checker.preferences.setUpdateFromCommandLine(true) }
        }
    }
    if (state is UpdateState.Skipped) MiniAction("Stop skipping ${state.version}") { checker.unskip(); scope.launch { checker.check() } }
    if (state is UpdateState.Failed && state.releasePage != null) MiniAction("Open release page") { state.releasePage?.let(::open) }
    browserNote?.let { Text(it, fontSize=12.sp, color=Tech.Muted) }
}

@Composable private fun UpdateCommand(platform: String) {
    val command = updateTerminalCommand(platform, updateLauncher())
    val clipboard = LocalClipboardManager.current
    SelectionContainer { Text(command, fontFamily = Tech.Mono, color = Tech.Ink, fontSize = 12.sp) }
    MiniAction("Copy") { clipboard.setText(AnnotatedString(command)) }
}

@Composable internal fun UpdateLifecycle() {
    if(LocalAppHost.current.web) return
    val checker = remember { DesktopUpdates.checker }
    val state by checker.state.collectAsState()
    val scope = rememberCoroutineScope()
    DisposableEffect(checker) { val job=checker.schedule(scope); onDispose { job.cancel() } }
    var prompt by remember { mutableStateOf(false) }
    var installed by remember { mutableStateOf<UpdateManifest?>(null) }
    LaunchedEffect(Unit) {
        if (!updatesDisabled()) {
            val platform = desktopUpdatePlatform() ?: return@LaunchedEffect
            if (withContext(Dispatchers.IO) { installedUpdatePackage(platform, runningHere = true) } == null) return@LaunchedEffect
            val packages = UpdatePackages(AppData.cacheDir, AppVersion.value, platform)
            installed = withContext(Dispatchers.IO) { runCatching { packages.takeReceipt() }.getOrNull() }
            delay(4_000)
            withContext(Dispatchers.IO) { runCatching { packages.prune() } }
        }
    }
    LaunchedEffect(state == UpdateState.NeedsConsent) { if(state == UpdateState.NeedsConsent) { delay(5000); prompt=true } }
    if(prompt && state == UpdateState.NeedsConsent) UpdateConsentDialog({ yes ->
        checker.consent(yes); prompt=false
        if (yes) scope.launch { checker.check() }
    }) { prompt=false }
    installed?.let { release ->
        TechDialog("Updated to ${release.version}", { installed = null }, actions = {
            TechAction("Done", active = true) { installed = null }
        }) {
            SelectionContainer { Text(release.notes.ifBlank { "No release notes." }, fontSize = 13.sp, color = Tech.Ink) }
        }
    }
}

/**
 * The first-run question. Only the two buttons call [onAnswer]. Escape calls [onClose], which puts the question away
 * with no answer saved, so it is asked again on a later start; a click outside does nothing (a confirmation).
 */
@Composable internal fun UpdateConsentDialog(onAnswer: (Boolean) -> Unit, onClose: () -> Unit) {
    TechDialog("Check for updates?", onClose, subtitle="Your choice can be changed in Settings.",actions={
        TechAction("Check automatically",active=true) { onAnswer(true) }
        TechAction("Not now") { onAnswer(false) }
    }) {
        Text(UPDATE_CONSENT,fontSize=13.sp,color=Tech.Ink)
    }
}
