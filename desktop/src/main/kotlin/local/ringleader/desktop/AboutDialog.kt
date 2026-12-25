package local.ringleader.desktop

import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.input.pointer.pointerHoverIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.platformLabel
import java.nio.file.Path

/** Version, where things live, licences, and the deliberate wipe. [onWiped] runs after Clear everything (the app quits). */
@Composable internal fun AboutSettingsSection(onWiped: () -> Unit) {
    val host = LocalAppHost.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var diagStatus by remember { mutableStateOf<String?>(null) }
    val diagnosticSessions = LocalDiagnosticSessions.current
    var legal by remember { mutableStateOf<Legal?>(null) }
    val notices = remember(legal) {
        when (legal) {
            Legal.Licence -> AppData.licence()
            Legal.Notices -> AppData.notices() ?: "The notices ship with the installed app (THIRD-PARTY-NOTICES.txt in its resources folder)."
            null -> null
        }
    }
    var wiping by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("RingMASTER ${AppVersion.value}", fontSize = 20.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Tech.Ink)
        Text("Desktop client for Proxmox VE and Proxmox Datacenter Manager", color = Tech.Muted, fontSize = 12.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            androidx.compose.foundation.Image(AppIcon.tipped, contentDescription = null, modifier = Modifier.size(56.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Fact("VERSION", AppVersion.value)
                Fact("PLATFORM", remember { platformLabel() })
                Fact("RUNTIME", "Java ${System.getProperty("java.version")} · ${System.getProperty("os.arch")}")
                Appearance.display?.let { Fact("DISPLAY", it.summary) }
                ProjectLinkRow()
            }
        }
        HorizontalDivider(color = Tech.Edge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Diagnostics and support", Modifier.weight(1f))
            if (!host.web) MiniAction("Export diagnostics…") {
                exportDiagnosticsBundle(scope, host, clipboard, diagnosticSessions()) {
                    diagStatus = it
                }
            }
        }
        diagStatus?.let { Text(it, color = Tech.Caution, fontSize = 11.sp, fontFamily = Tech.Mono) }
        if (host.web) Text(DIAGNOSTICS_DESKTOP_ONLY, fontSize = 11.sp, color = Tech.Muted)
        else Text("One file for a bug report: app, system and display facts, each open server's address, sign-in type, route and a fresh reachability and certificate check, and the redacted trace. It names your servers. It never holds a user name, password, token or ticket.", fontSize = 11.sp, color = Tech.Muted)
        HorizontalDivider(color = Tech.Edge)
        SectionLabel("Stored on this computer")
        Place("Settings and connections", AppData.configDir, host.web)
        Place("Configuration backups", AppData.configDir.resolve("backups"), host.web)
        Place("Caches", AppData.cacheDir, host.web)
        Text("RingMASTER never writes a secret to disk. A connection asks for its secret when it opens, unless you chose Remember for it: then your password vault keeps it.", fontSize = 11.sp, color = Tech.Muted)
        HorizontalDivider(color = Tech.Edge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Licences", Modifier.weight(1f))
            MiniAction(if (legal == Legal.Licence) "Hide licence" else "Show licence") { legal = if (legal == Legal.Licence) null else Legal.Licence }
            MiniAction(if (legal == Legal.Notices) "Hide notices" else "Show notices") { legal = if (legal == Legal.Notices) null else Legal.Notices }
        }
        SelectionContainer { Text(LICENCE_SUMMARY, fontSize = 11.sp, color = Tech.Muted) }
        Text("Built with Kotlin, Compose Multiplatform, Skiko, Ktor, JCEF and JediTerm (LGPL; replaceable, see the notices).", fontSize = 11.sp, color = Tech.Muted)
        notices?.let {
            SelectionContainer {
                Text(it, Modifier.fillMaxWidth().heightIn(max = 260.dp).border(1.dp, Tech.Edge, Tech.Control).verticalScroll(rememberScrollState()).padding(10.dp),
                    fontFamily = Tech.Mono, fontSize = 10.sp, lineHeight = 14.sp, color = Tech.Ink)
            }
        }
    }
    if (!host.web) MiniAction("Clear everything…") { wiping = true }
    if (wiping) ClearEverythingDialog({ wiping = false }, onWiped)
}

/** Which legal text About is showing: RingMASTER's own licence or the third-party notices. */
private enum class Legal { Licence, Notices }

/** The legal notice shown in About: copyright, licence, no warranty, and where the source is. */
internal const val LICENCE_SUMMARY = "RingMASTER is free software. Copyright 2026 primary-null. It is licensed under the GNU Affero General Public License, " +
    "version 3 only (AGPL-3.0-only), and comes with no warranty. You may use, change and share it. If you share a changed version, " +
    "or let people use one over a network, you must offer them its source under the same licence. Source: $SOURCE_URL"

/** The project's home on GitHub: opens in the system browser; in browser mode it is plain selectable text. */
@Composable private fun ProjectLinkRow() {
    val web = LocalAppHost.current.web
    val scope = rememberCoroutineScope()
    var browserNote by remember { mutableStateOf<String?>(null) }
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("PROJECT", Modifier.width(100.dp), fontFamily = Tech.Mono, fontSize = 10.sp, letterSpacing = .8.sp, color = Tech.Muted)
        if (web) SelectionContainer { Text(PROJECT_URL, fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Amber) }
        else HelpTip(browserNote ?: "Open $PROJECT_URL in your browser") {
            Text(PROJECT_URL.removePrefix("https://") + "  ↗",
                Modifier.hoverable(interaction).pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                        scope.launch {
                            browserNote = when (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { openInBrowser(PROJECT_URL) }) {
                                BrowserLaunch.Failed -> {
                                    runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(PROJECT_URL), null) }
                                    "No browser opened, so the link was copied."
                                }
                                BrowserLaunch.Pending -> "Browser launch still running."
                                BrowserLaunch.Accepted -> null
                            }
                        }
                    },
                fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Amber,
                textDecoration = if (hovered) androidx.compose.ui.text.style.TextDecoration.Underline else null)
        }
    }
}

@Composable private fun Fact(label: String, value: String) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    Text(label, Modifier.width(100.dp), fontFamily = Tech.Mono, fontSize = 10.sp, letterSpacing = .8.sp, color = Tech.Muted)
    Text(value, Modifier.weight(1f), fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Ink)
}

@Composable private fun Place(label: String, path: Path, web: Boolean) {
    var failed by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 12.sp, color = Tech.Ink)
            SelectionContainer { Text(if (failed) "Could not open $path" else path.toString(), Modifier.identity(), fontFamily = Tech.Mono, fontSize = 11.sp, color = if (failed) Tech.Caution else Tech.Muted, maxLines = 2) }
        }
        if (!web) MiniAction("Open") { failed = !AppData.open(path) }
    }
}

/** The held-back wipe: lists what goes, keeps plugins, and only runs after CLEAR is typed. */
@Composable private fun ClearEverythingDialog(onCancel: () -> Unit, onWiped: () -> Unit) {
    val resident = LocalResident.current
    var typed by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf<List<String>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val lines = remember {
        val name = runCatching { SystemVault.instance.name }.getOrNull()
        AppData.removes.map { if (it == AppData.REMEMBERED) AppData.rememberedLine(name) else it }
    }
    val cancel = remember { androidx.compose.ui.focus.FocusRequester() }
    // A confirmation over Settings: a click outside does nothing, and the first Escape closes only this dialog.
    TechDialog("Clear everything?", onCancel, width = 520.dp, subtitle = "RingMASTER quits afterwards and starts fresh next time.", initialFocus = cancel, actions = {
        TechAction("Clear and quit", active = true, enabled = typed == "CLEAR" && failed == null && !clearing) {
            clearing = true
            // Off the UI thread: forgetting remembered secrets can wait on the password safe.
            scope.launch {
                val left = withContext(Dispatchers.IO) {
                    // A browser session could write settings back while they are being removed.
                    DesktopBrowserServer.stop()
                    local.ringleader.desktop.metrics.MetricHistory.prepareForWipe()
                    resident?.clearData({ AppData.clearAll() }) ?: AppData.clearAll()
                }
                if (left.isEmpty()) onWiped() else {
                    failed = left
                    clearing = false
                }
            }
        }
        TechAction("Cancel", Modifier.focusRequester(cancel), onClick = onCancel)
    }, footer = {
        // Beside the action it unlocks: in a short window the list scrolls, and Clear and quit never looks disabled for no visible reason.
        TechField(typed, { typed = it.uppercase().take(5) }, "Type CLEAR to confirm", placeholder = "CLEAR")
        if (clearing) Text("Clearing…", color = Tech.Muted, fontSize = 12.sp)
        if (failed != null) Text("Some items could not be removed. Close other RingMASTER windows and try again, or delete them by hand (listed above).", color = Tech.Red, fontSize = 12.sp)
    }) {
        lines.forEach { Text("·  $it", fontSize = 13.sp, color = Tech.Ink) }
        Text(AppData.KEPT_NOTE, fontSize = 12.sp, color = Tech.Muted)
        failed?.let { left ->
            left.forEach { Text(it, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Red) }
        }
    }
}
