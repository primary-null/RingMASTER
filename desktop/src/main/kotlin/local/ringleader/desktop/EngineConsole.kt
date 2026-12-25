package local.ringleader.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import local.ringleader.core.PDM_KIND
import local.ringleader.core.GuestRefusal
import local.ringleader.core.TerminalModel
import local.ringleader.core.TerminalSession
import local.ringleader.core.TerminalTarget
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperInstalled
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperWay
import local.ringleader.core.guesthelper.InstallerResults
import local.ringleader.core.guesthelper.findInstallerResults
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.core.guesthelper.guestHelperWays

/*
 * Installing the Engine in a console opened through Proxmox. RingMASTER writes the command at a root prompt and never sends
 * Enter: running it, and answering the installer's question, stays with the person. Afterwards it reads the installer's
 * result from the screen. What the screen says is only a claim, and pairing checks it against the certificate.
 */

/** The console of [place] that this session can open, or null: Datacenter Manager opens none, and few VMs have a text console. */
internal fun engineConsole(place: GuestHelperPlace, state: WorkspaceState): TerminalTarget? {
    if (state.kind == PDM_KIND) return null
    return when (place) {
        is GuestHelperPlace.Node -> state.overview?.members?.firstOrNull { guestHelperPlace(it) == place && it.status == "online" }
            ?.let { TerminalTarget(it.name) }
        is GuestHelperPlace.Guest -> inventoryGuest(state, place)?.takeIf { it.kind == "Container" && it.status == "running" && it.scope.isEmpty() }
            ?.let { TerminalTarget(it.node, "lxc", it.id) }
        is GuestHelperPlace.Wsl -> null
    }
}

/** The ways open for [setup], best first. A container's console comes before the ways that need a login somewhere else. */
internal fun engineWays(setup: EngineSetup, agentRefusal: GuestRefusal?, bundle: GuestHelperBundle?, console: TerminalTarget?): List<GuestHelperWay> {
    val ways = when (val place = setup.place) {
        is GuestHelperPlace.Node -> guestHelperWays(place, bundle)
        else -> guestHelperWays(checkNotNull(setup.guest), agentRefusal, bundle, setup.os)
    } - GuestHelperWay.SshCopy - GuestHelperWay.Console
    if (console == null || ways.isEmpty()) return ways
    val at = if (ways.first() == GuestHelperWay.GuestAgent) 1 else 0
    return ways.take(at) + GuestHelperWay.Console + ways.drop(at)
}

internal enum class ConsolePrompt { Root, NotRoot, SignIn, Other }

private val SIGN_IN = Regex("(?i)(?:login|password|passphrase)[^:]{0,60}:$")

/** What the line the cursor stands on waits for. Only a root prompt gets the command by itself. */
internal fun consolePrompt(line: String): ConsolePrompt {
    val text = line.trim()
    return when {
        SIGN_IN.containsMatchIn(text) -> ConsolePrompt.SignIn
        text.endsWith("#") -> ConsolePrompt.Root
        text.endsWith("$") || text.endsWith("%") -> ConsolePrompt.NotRoot
        else -> ConsolePrompt.Other
    }
}

internal fun cursorLine(model: TerminalModel): String {
    model.buffer.lock()
    try {
        val row = model.terminal.cursorY - 1
        if (row !in 0 until model.buffer.height) return ""
        return model.buffer.getLine(row).text.take((model.terminal.cursorX - 1).coerceAtLeast(0))
    } finally { model.buffer.unlock() }
}

/** The installer's results on the screen and above it. The copy read here is wiped. */
internal fun installerResults(model: TerminalModel): InstallerResults {
    val text = StringBuilder()
    model.buffer.lock()
    try { for (row in -model.buffer.historyLinesCount until model.buffer.height) text.append(model.buffer.getLine(row).text).append('\n') }
    finally { model.buffer.unlock() }
    try { return findInstallerResults(text) } finally { for (i in text.indices) text.setCharAt(i, ' ') }
}

/**
 * Takes only a result that came after the command was filled in: one from an earlier run, or already on the screen when the
 * console opened, is not this run's. Results are counted, because a narrower window breaks its lines anew.
 */
internal class NewResult {
    private var before = 0

    fun commandFilledIn(now: InstallerResults) { before = now.count; now.wipe() }

    /** The new result, or null. A cleared screen shows fewer than before. */
    fun of(now: InstallerResults): GuestHelperInstalled? {
        before = minOf(before, now.count)
        if (now.count > before) return now.last
        now.wipe()
        return null
    }
}

private const val LOOK_EVERY_MS = 400L
private const val LOOKS_AFTER_OUTPUT = 4
/** The addresses are printed right after the result. */
private const val LAST_LINES_MS = 800L

@Composable internal fun EngineConsoleStep(setup: EngineSetup, step: EngineStep.Console, workspace: Workspace, state: WorkspaceState) {
    var session by remember(step) { mutableStateOf<TerminalSession?>(null) }
    var filled by remember(step) { mutableStateOf(false) }
    var prompt by remember(step) { mutableStateOf(ConsolePrompt.Other) }
    var note by remember(step) { mutableStateOf<String?>(null) }
    val result = remember(step, session) { NewResult() }
    fun fill(live: TerminalSession) {
        result.commandFilledIn(installerResults(live.model))
        note = live.paste(step.command, live.model.bracketedPaste)
        filled = note == null
    }
    LaunchedEffect(step, session) {
        val live = session ?: return@LaunchedEffect
        filled = false
        var heard = -1L
        var looks = 0
        while (live.reason == null) {
            delay(LOOK_EVERY_MS)
            if (!live.ready) continue
            // The picture is drawn a moment after its bytes arrive, so one look right after them could miss the last line.
            if (live.bytesReceived != heard) { heard = live.bytesReceived; looks = LOOKS_AFTER_OUTPUT }
            if (looks == 0) continue
            looks--
            if (!filled) {
                prompt = consolePrompt(cursorLine(live.model))
                if (prompt == ConsolePrompt.Root) fill(live)
                continue
            }
            val first = result.of(withContext(Dispatchers.Default) { installerResults(live.model) }) ?: continue
            delay(LAST_LINES_MS)
            val whole = result.of(withContext(Dispatchers.Default) { installerResults(live.model) })
            if (whole != null) first.token?.fill(Char(0))
            live.close()
            setup.pairFrom(whole ?: first)
        }
    }
    val said = when {
        filled -> "The command is filled in. Press Enter to run it. The installer asks before it changes anything."
        prompt == ConsolePrompt.SignIn -> "Sign in as root in the window below. The command is filled in when its prompt appears. " +
            "RingMASTER does not keep what you type."
        prompt == ConsolePrompt.NotRoot -> "This account is not root. Type sudo -i or su - first, and the command is filled in then."
        else -> "Waiting for its prompt. If the window stays empty, click it and press Enter."
    }
    Text(said, fontSize = 13.sp, lineHeight = 18.sp, color = if (filled) Tech.Ink else Tech.Muted)
    TerminalView(state, workspace, step.target, Modifier.fillMaxWidth().height(300.dp), onSession = { session = it })
    note?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val live = session
        MiniAction("Fill in the command", enabled = live?.ready == true && !setup.busy) { live?.let(::fill) }
        MiniAction("Pair by hand", enabled = !setup.busy) { setup.toPairing() }
    }
    EngineHint(ENGINE_FIREWALL_NOTE)
}

/** What to open so this computer reaches the Engine. Shown only after it could not be reached. */
@Composable internal fun EngineFirewallHelp(place: GuestHelperPlace, os: GuestHelperOs) {
    SectionLabel("If a firewall is in the way")
    Sentences(engineFirewallHelp(place, os), bullet = true)
}

internal fun engineFirewallHelp(place: GuestHelperPlace, os: GuestHelperOs): List<String> = buildList {
    if (place is GuestHelperPlace.Node) {
        add("Proxmox firewall on: in the node's Firewall page, allow incoming TCP port 8696 from this computer's network.")
        return@buildList
    }
    add("Proxmox firewall on for this guest: allow incoming TCP port 8696 from this computer's network there.")
    if (os == GuestHelperOs.Windows) add("The installer adds a Windows Firewall rule for local networks and tailnets. A company policy can overrule it.")
    else {
        add("ufw, as root: ufw allow from YOUR-NETWORK to any port 8696 proto tcp")
        add("firewalld, as root: firewall-cmd --permanent --add-port=8696/tcp && firewall-cmd --reload")
    }
}
