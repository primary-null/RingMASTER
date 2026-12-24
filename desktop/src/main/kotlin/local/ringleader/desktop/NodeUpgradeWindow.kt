package local.ringleader.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import local.ringleader.core.*

internal enum class UpgradeMark { Done, Now, Next, Failed }

/** Download, Install, Finish, with where the upgrade is now. */
internal fun upgradeSteps(progress: UpgradeProgress): List<Pair<String, UpgradeMark>> {
    val at = when (progress.phase) {
        UpgradePhase.Preparing, UpgradePhase.Downloading -> 0
        UpgradePhase.Installing -> 1
        UpgradePhase.Finishing -> 2
        UpgradePhase.Done -> 3
        UpgradePhase.Failed -> if (progress.configured > 0) 1 else 0
    }
    val install = progress.total?.let { "Install · ${progress.configured.coerceAtMost(it)} of $it" } ?: "Install"
    return listOf("Download", if (at == 1) install else "Install", "Finish").mapIndexed { i, label ->
        label to when {
            i < at -> UpgradeMark.Done
            i > at -> UpgradeMark.Next
            progress.phase == UpgradePhase.Failed -> UpgradeMark.Failed
            else -> UpgradeMark.Now
        }
    }
}

/** Downloads count for the first quarter and installing for the rest. Null while apt has not said how much there is to do. */
internal fun upgradeFraction(progress: UpgradeProgress): Float? {
    val total = progress.total?.takeIf { it > 0 } ?: return if (progress.phase == UpgradePhase.Done) 1f else null
    return when (progress.phase) {
        UpgradePhase.Done -> 1f
        UpgradePhase.Finishing -> .97f
        UpgradePhase.Installing, UpgradePhase.Failed -> .25f + .7f * (progress.configured.toFloat() / total).coerceAtMost(1f)
        else -> .25f * (progress.downloaded.toFloat() / total).coerceAtMost(1f)
    }
}

internal fun upgradeHeadline(progress: UpgradeProgress, endedReason: String?): String = when {
    progress.phase == UpgradePhase.Done -> if (progress.rebootAdvised) "Updated. Restart the node to use the new kernel." else "This node is updated."
    progress.phase == UpgradePhase.Failed -> "The update did not finish. The node's messages are below."
    endedReason != null -> "The connection ended before the node said it was finished. Check the node before you try again."
    progress.shellOpen -> "A shell is open on the node, and the update waits for it. Type exit in the terminal below to go on."
    progress.needsTerminal -> "The node opened a full-screen dialog. Answer it in the terminal below."
    progress.question != null -> "The node is waiting for your answer."
    progress.current != null -> "Installing ${progress.current}"
    progress.phase == UpgradePhase.Downloading -> "Downloading packages"
    progress.phase == UpgradePhase.Finishing -> "Finishing"
    else -> "Reading the package lists"
}

/** Steps on top, the node's real terminal below. The terminal stays the only place where anything is typed or answered from. */
@Composable internal fun NodeUpgradeDialog(
    state: WorkspaceState, workspace: Workspace, node: String, session: TerminalSession?, close: () -> Unit, open: suspend () -> TerminalSession,
) {
    RegisterModal(ModalKind.Shell, null)
    val waiting = remember { UpgradeRun() }
    val run = session?.upgrade ?: waiting
    val progress by run.progress.collectAsState()
    var ended by remember(session) { mutableStateOf<String?>(null) }
    // A terminal that never opened (a refused sign-in, no permission) has no session to ask why.
    val opening: suspend () -> TerminalSession = {
        try { open() } catch (e: CancellationException) { throw e } catch (e: Exception) { ended = readableError(e); throw e }
    }
    LaunchedEffect(session) { while (session != null) { run.tick(); ended = session.reason; delay(1_000) } }
    Dialog(onDismissRequest = close, properties = DialogProperties(
        dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false,
    )) { SessionClipboardScope {
        Surface(Modifier.fillMaxWidth(.9f).fillMaxHeight(.9f).widthIn(max = 1200.dp), color = ringColors.surface,
            shape = Tech.Plate, border = BorderStroke(1.dp, Tech.Edge), shadowElevation = 12.dp) {
            Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                NodeUpgradeHeader(node, progress, ended, close, opened = session != null) { session?.input(it) }
                TerminalView(state, workspace, TerminalTarget(node), Modifier.weight(1f), openUpgrade = opening)
                if (!progress.ended && ended == null) Text("Keep RingMASTER open until this finishes. Stopping now can leave packages half installed.",
                    color = Tech.Muted, fontSize = 12.sp)
            }
        }
    } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun NodeUpgradeHeader(node: String, progress: UpgradeProgress, ended: String?, close: () -> Unit, opened: Boolean = true,
    answer: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (progress.ended) node else "Updating $node", Modifier.weight(1f).identity(), color = Tech.Ink, fontSize = Tech.Section,
            fontWeight = FontWeight.SemiBold)
        MiniAction("Close", primary = progress.ended, onClick = close)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        upgradeSteps(progress).forEach { (label, mark) ->
            val color = when (mark) {
                UpgradeMark.Done -> Tech.Green
                UpgradeMark.Now -> Tech.Amber
                UpgradeMark.Next -> Tech.Edge
                UpgradeMark.Failed -> Tech.Red
            }
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().height(3.dp).background(color))
                Text(if (mark == UpgradeMark.Done) "✓ $label" else label, Modifier.padding(top = 5.dp), fontSize = 12.sp,
                    color = if (mark == UpgradeMark.Next) Tech.Muted else if (mark == UpgradeMark.Done) Tech.Ink else color)
            }
        }
    }
    if (!progress.ended && ended == null) TechProgress(fraction = upgradeFraction(progress))
    val trouble = progress.phase == UpgradePhase.Failed || (ended != null && !progress.ended)
    val headline = if (opened) upgradeHeadline(progress, ended) else ended?.let { "The update did not start. $it" } ?: "Opening the upgrade terminal"
    Text(headline, color = if (trouble) Tech.Caution else Tech.Ink, fontSize = 14.sp)
    progress.errors.takeLast(4).forEach { Text(it, color = Tech.Red, fontFamily = Tech.Mono, fontSize = 12.sp) }
    progress.question?.takeIf { ended == null }?.let { UpgradeQuestionCard(it, progress, answer) }
}

/** The three questions with a known meaning get buttons that type the same key the terminal expects. Any other goes to the terminal. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun UpgradeQuestionCard(question: UpgradeQuestion, progress: UpgradeProgress, answer: (String) -> Unit) {
    // One answer per question: a second click must not answer the next one, however slow the connection is.
    var answered by remember(question) { mutableStateOf(false) }
    fun send(key: String) { if (!answered) { answered = true; answer("$key\r") } }
    TechPanel(Modifier.fillMaxWidth(), rail = Tech.Amber) {
        SectionLabel("The node has a question")
        Spacer(Modifier.height(6.dp))
        when (question.kind) {
            UpgradeQuestionKind.Proceed -> {
                Text(progress.total?.let { "Install $it ${if (it == 1) "package" else "packages"} now?" } ?: "Install the packages listed below now?",
                    color = Tech.Ink, fontWeight = FontWeight.SemiBold)
                if (progress.removing > 0) Text("This also removes ${progress.removing}. Read the list below first.", color = Tech.Caution, fontSize = 13.sp)
            }
            UpgradeQuestionKind.ConfigFile -> {
                Text("You changed ${question.file ?: "a configuration file"}, and the update has a newer version of it.", color = Tech.Ink,
                    fontWeight = FontWeight.SemiBold)
                Text("Keep yours if you are not sure. The new version is saved beside it.", color = Tech.Muted, fontSize = 13.sp)
            }
            UpgradeQuestionKind.Unknown -> {
                Text(question.prompt, color = Tech.Ink, fontFamily = Tech.Mono, fontSize = 13.sp)
                Text("RingMASTER does not know this question. Answer it in the terminal below.", color = Tech.Muted, fontSize = 13.sp)
            }
        }
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (question.kind) {
                UpgradeQuestionKind.Proceed -> {
                    MiniAction("Install", primary = true, enabled = !answered) { send("Y") }
                    MiniAction("Do not install", enabled = !answered) { send("n") }
                }
                UpgradeQuestionKind.ConfigFile -> {
                    MiniAction("Keep my version", primary = true, enabled = !answered) { send("N") }
                    MiniAction("Use the new version", enabled = !answered) { send("Y") }
                    MiniAction("Show the difference", enabled = !answered) { send("D") }
                }
                UpgradeQuestionKind.Unknown -> Unit
            }
        }
        if (answered) Text("Answer sent. If nothing happens, answer in the terminal below.", color = Tech.Muted, fontSize = 12.sp)
    }
}
