@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.Guest
import local.ringleader.core.HardwareSummary
import local.ringleader.core.TerminalTarget
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GUEST_HELPER_ABOUT
import local.ringleader.core.guesthelper.GUEST_HELPER_NO_BUNDLE
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperWay
import local.ringleader.core.guesthelper.OneTimeLinkState
import local.ringleader.core.guesthelper.chosenGuestHelperBundle
import local.ringleader.core.guesthelper.guestHelperNewToken
import local.ringleader.core.guesthelper.guestHelperPlan
import local.ringleader.core.guesthelper.guestHelperRights
import local.ringleader.core.guesthelper.releaseCommand

/*
 * "Set up RingMASTER Engine" for one guest: what it is, what will be installed where, and the ways in, best first. The
 * guest agent way is one confirmed click and pairs by itself; the others end in pairing by hand: the address, the
 * fingerprint compared with the installer's, the token.
 */

internal const val ENGINE_FIREWALL_NOTE =
    "This computer's firewall may ask once whether RingMASTER may accept a connection. The link closes after one download or ten minutes."
internal const val ENGINE_FINGERPRINT_QUESTION = "Is this the fingerprint the installer showed?"

@Composable internal fun EngineSetupDialog(
    hub: EngineHub, workspace: Workspace, state: WorkspaceState, guest: Guest, hardware: HardwareSummary?,
    existing: GuestHelperLink? = null, onClose: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val setup = remember(workspace, guest.resource, state.connectionEpoch) {
        EngineSetup(hub, workspace, scope, guest, hardware, existing?.host ?: guestAddress(state, guest), onClose).apply {
            if (existing != null) port = existing.port.toString()
        }
    }
    DisposableEffect(setup) { onDispose { setup.close() } }
    TechDialog(if (existing == null) "Set up RingMASTER Engine" else "Upgrade RingMASTER Engine",
        { setup.close() }, width = 680.dp, subtitle = "${guest.kind} ${guest.id} · ${guest.name}",
        dismiss = Dismiss.Confirm, actions = { SetupActions(setup) }) { EngineSetupSteps(setup, hub, workspace, state, hardware) }
}

/**
 * The step [setup] is at. [introduced] leaves out what the Engine is and installs, for a page that has just said it.
 */
@Composable internal fun EngineSetupSteps(
    setup: EngineSetup, hub: EngineHub, workspace: Workspace, state: WorkspaceState, hardware: HardwareSummary?, introduced: Boolean = false,
) {
    val chosen by hub.chosenBundle.collectAsState()
    var selectedArchitecture by remember(setup) { mutableStateOf<String?>(null) }
    val picked = chosen?.takeIf { it.os == setup.os }
    val architectures = hub.packagedBundles.filter { it.os == setup.os }.map { it.arch }.distinct()
    val needsArchitecture = picked == null && setup.machine.isNullOrBlank() && architectures.size > 1
    val bundle = picked ?: if (needsArchitecture && selectedArchitecture == null) null
        else hub.bundleFor(selectedArchitecture ?: setup.machine, setup.os)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (val step = setup.step) {
            EngineStep.Choose -> {
                if (!introduced) EngineIntroduction(setup.os)
                ChooseWay(setup, state, hardware, bundle, hub, needsArchitecture, architectures) { selectedArchitecture = it }
            }
            is EngineStep.Installing -> Installing(step)
            EngineStep.AwaitingPairing -> AwaitingPairing(setup)
            is EngineStep.Console -> EngineConsoleStep(setup, step, workspace, state)
            is EngineStep.Link -> LinkStep(setup, step)
            is EngineStep.Command -> CommandStep(setup, step.command)
            EngineStep.Address -> AddressStep(setup)
            is EngineStep.Fingerprint -> FingerprintStep(setup, step)
            is EngineStep.Token -> TokenStep(setup, step)
            is EngineStep.Done -> DoneStep(step)
        }
        setup.error?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution) }
    }
}

/** What the Engine is, and what its installer puts where. */
@Composable internal fun EngineIntroduction(os: GuestHelperOs) {
    Sentences(GUEST_HELPER_ABOUT)
    SectionLabel("What is installed")
    Sentences(guestHelperPlan(os), bullet = true)
}

@Composable private fun RowScope.SetupActions(setup: EngineSetup) {
    val step = setup.step
    if (step !is EngineStep.Choose && step !is EngineStep.Done && step !is EngineStep.Installing && step !is EngineStep.AwaitingPairing) {
        TechAction("Back", enabled = !setup.busy) { setup.back() }
    }
    TechAction(if (step is EngineStep.Done) "Done" else "Close", active = step is EngineStep.Done) { setup.close() }
}

@Composable internal fun Sentences(lines: List<String>, bullet: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        lines.forEach { line -> Text(if (bullet) "·  $line" else line, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink) }
    }
}

@Composable private fun ChooseWay(setup: EngineSetup, state: WorkspaceState, hardware: HardwareSummary?, bundle: GuestHelperBundle?,
    hub: EngineHub, needsArchitecture: Boolean, architectures: List<String>, selectArchitecture: (String) -> Unit) {
    val guest = setup.guest
    if (needsArchitecture) {
        SectionLabel("Guest architecture")
        EngineHint("This guest did not report an architecture. Use the value shown by uname -m in the guest.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            architectures.forEach { arch ->
                MiniAction(arch, primary = bundle?.arch == arch) { selectArchitecture(arch) }
            }
        }
    }
    if (bundle != null || !needsArchitecture) BundleLine(bundle, hub)
    val availability by setup.availability.version.collectAsState()
    val agentRefusal = if (guest == null) null else remember(setup, availability, guest, hardware, state) {
        setup.availability.engineRefusal(guest, hardware)
            ?: local.ringleader.core.GuestRefusal.ConfigLoading.takeIf { hardware?.identity?.best(false) == null }
    }
    val console = engineConsole(setup.place, state)
    val ways = engineWays(setup, agentRefusal, bundle, console)
    if (ways.isNotEmpty()) SectionLabel("Ways in, best first")
    ways.forEachIndexed { index, way ->
        // Said once, before the first way that needs it.
        if (way != GuestHelperWay.GuestAgent && (index == 0 || ways[index - 1] == GuestHelperWay.GuestAgent)) {
            TechField(setup.host, { setup.host = it }, if (guest == null) "Node address" else "Guest address", Modifier.width(260.dp))
        }
        WayRow(setup, way, bundle!!, console, best = index == 0)
    }
    if (guest?.kind == "VM" && GuestHelperWay.GuestAgent !in ways && agentRefusal != null && bundle != null) {
        val reason = if (hardware?.identity?.best(false) == null && agentRefusal == local.ringleader.core.GuestRefusal.ConfigLoading) {
            "The server did not provide a guest incarnation to verify. Use one of the manual ways."
        } else agentRefusal.sentence
        EngineHint("Not through the guest agent: $reason")
    }
    SectionLabel("Already installed?")
    Row { MiniAction("Pair by hand") { setup.toPairing() } }
}

@Composable private fun BundleLine(bundle: GuestHelperBundle?, hub: EngineHub) {
    val host = LocalAppHost.current
    when {
        bundle == null -> Text(
            if (host.filePicker) GUEST_HELPER_NO_BUNDLE else
                "This build does not include the Engine. Use a release build that includes it, or pair with an Engine already installed in the guest.",
            fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution,
        )
        bundle.packaged -> EngineHint("Engine ${bundle.version} for ${bundle.os.label} ${bundle.arch}, packed with the app. SHA-256 ${bundle.sha256.take(16)}…")
        else -> Text("Engine ${bundle.version} for ${bundle.os.label} ${bundle.arch} from a file you chose: not a release file. SHA-256 ${bundle.sha256}",
            fontSize = 11.sp, lineHeight = 16.sp, color = Tech.Caution)
    }
    GuestEngineProblems.last?.let { Text(it, fontSize = 11.sp, color = Tech.Caution) }
    if ((bundle == null || !bundle.packaged) && host.filePicker) {
        Row { MiniAction("Choose a bundle file…") { chooseBundle(hub, host) } }
    }
}

/** Opens the system's file chooser for a bundle; a file that is not one is said in a sentence, never taken. */
internal fun chooseBundle(hub: EngineHub, host: AppHost) {
    if (!host.filePicker) return
    val path = host.pickFile("Choose a RingMASTER Engine bundle", setOf("gz", "zip")) ?: return
    chosenGuestHelperBundle(path)
        .onSuccess { GuestEngineProblems.clear(); hub.choose(it) }
        .onFailure { GuestEngineProblems.report(it.message ?: "That file is not an Engine bundle.") }
}

@Composable internal fun EngineHint(text: String) {
    Text(text, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = Tech.Mono, color = Tech.Muted)
}

@Composable private fun WayRow(setup: EngineSetup, way: GuestHelperWay, bundle: GuestHelperBundle, console: TerminalTarget?, best: Boolean) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (way) {
            GuestHelperWay.GuestAgent -> {
                MiniAction("Install through the guest agent", primary = best, enabled = !setup.busy) { setup.installThroughAgent(bundle) }
                EngineHint("One click sends the Engine, installs it and pairs it. The token is read back; you type nothing.")
            }
            GuestHelperWay.Console -> {
                MiniAction("Open its console here", primary = best, enabled = !setup.busy) { setup.openConsole(bundle, checkNotNull(console)) }
                EngineHint("The command is filled in for you. You press Enter, and RingMASTER reads the result and pairs.")
            }
            GuestHelperWay.OneTimeLink -> {
                MiniAction("Start a one-time link", primary = best, enabled = !setup.busy) { setup.openLink(bundle) }
                EngineHint("Then paste one command there, ${guestHelperRights(setup.os)}, for example over SSH. Its installer asks before it changes anything.")
            }
            GuestHelperWay.ReleaseCommand -> {
                MiniAction("Show the command") { setup.showCommand(releaseCommand(AppVersion.value, bundle)) }
                EngineHint("For a system with internet: it downloads this version's Engine from the release page and checks its hash.")
            }
            // The one-time link's command does the same.
            GuestHelperWay.SshCopy -> Unit
        }
    }
}

@Composable private fun Installing(step: EngineStep.Installing) {
    val p = step.progress
    val text = if (p.installing) "Installing and pairing…" else "Sending the Engine: part ${p.partsSent} of ${p.parts}…"
    Text(text, fontSize = 13.sp, color = Tech.Ink)
}

/** Said when only the installer's output gave the address. */
internal fun engineClaimText(address: String, port: String, guest: Boolean): String =
    "The installer says the Engine answers at $address, port $port. Proxmox gave no address to compare it with. " +
        "Pair if that is this ${if (guest) "guest" else "node"}'s address, or enter the right one."

@Composable private fun AwaitingPairing(setup: EngineSetup) {
    val claimed = setup.claimed
    Text(when {
        setup.busy -> "The Engine is installed. Pairing…"
        claimed != null -> engineClaimText(claimed, setup.port, setup.guest != null)
        else -> "The Engine is installed. RingMASTER has not reached it yet."
    }, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink)
    if (!setup.busy && setup.error != null) EngineFirewallHelp(setup.place, setup.os)
    TechField(setup.host, { setup.host = it }, "Address", Modifier.width(260.dp))
    EngineHint("Engine port ${setup.port}. If you close this first, its token is forgotten. Make a new one there with: " +
        guestHelperNewToken(setup.os) + " (${guestHelperRights(setup.os)})")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniAction(if (claimed != null) "Pair" else "Retry pairing", primary = true, enabled = !setup.busy) { setup.retryPairing() }
        MiniAction("Enter a token", enabled = !setup.busy) { setup.toPairing() }
    }
}

@Composable internal fun CommandBox(command: String) {
    val clipboard = LocalClipboardManager.current
    SelectionContainer {
        Text(command, Modifier.fillMaxWidth().identity(), fontFamily = Tech.Mono, fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Amber)
    }
    Row { MiniAction("Copy the command") { clipboard.setText(AnnotatedString(command)) } }
}

@Composable private fun LinkStep(setup: EngineSetup, step: EngineStep.Link) {
    val status by step.link.status.collectAsState()
    Text("Paste this there, ${guestHelperRights(setup.os)}:", fontSize = 12.sp, color = Tech.Ink)
    CommandBox(step.link.command)
    EngineHint(ENGINE_FIREWALL_NOTE)
    val said = when (status) {
        OneTimeLinkState.Waiting -> "Waiting for the download…"
        OneTimeLinkState.Served -> "The Engine was downloaded. When its installer has finished, pair it."
        OneTimeLinkState.Expired -> "The link has closed without a download. Go back to start a new one."
        OneTimeLinkState.Failed -> "The link stopped working. Go back to start a new one."
    }
    Text(said, fontSize = 12.sp, color = if (status == OneTimeLinkState.Served) Tech.Green else Tech.Muted)
    PairingLine(setup, primary = status == OneTimeLinkState.Served)
}

@Composable private fun CommandStep(setup: EngineSetup, command: String) {
    Text("Paste this there, ${guestHelperRights(setup.os)}:", fontSize = 12.sp, color = Tech.Ink)
    CommandBox(command)
    PairingLine(setup, primary = true)
}

/** The quick way back from an SSH window: one line pasted instead of a fingerprint compared and a token typed. */
@Composable internal fun PairingLine(setup: EngineSetup, primary: Boolean) {
    val field = remember { TextFieldState() }
    fun submit() {
        val line = field.text.toString()
        field.clearText()
        setup.pairFromLine(line)
    }
    SectionLabel("Pair")
    Text("At its end the installer prints a line that begins with RINGMASTER-ENGINE-PAIRING. Paste that whole line here. " +
        "It holds the pairing token, so it is hidden, checked and then forgotten.", fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink)
    SecretInput(field, "Pairing line", onSubmit = ::submit)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniAction(if (setup.busy) "Pairing…" else "Pair", primary = primary, enabled = !setup.busy) { submit() }
        MiniAction("Pair by hand", enabled = !setup.busy) { setup.toPairing() }
    }
}

@Composable private fun AddressStep(setup: EngineSetup) {
    Text("Where does the Engine answer? The installer printed its port; the address is the one of that system.", fontSize = 12.sp, color = Tech.Ink)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        TechField(setup.host, { setup.host = it }, "Address", Modifier.width(260.dp))
        TechField(setup.port, { setup.port = it }, "Port", Modifier.width(110.dp))
    }
    Row { MiniAction(if (setup.busy) "Reading…" else "Read its certificate", primary = true, enabled = !setup.busy) { setup.readCertificate() } }
    EngineHint("Reading the certificate trusts nothing and sends no token.")
}

@Composable private fun FingerprintStep(setup: EngineSetup, step: EngineStep.Fingerprint) {
    Text(ENGINE_FINGERPRINT_QUESTION, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
    val pairs = step.seen.shown.split(':').chunked(16).map { it.joinToString(":") }
    Column(Modifier.identity()) { pairs.forEach { Text(it, fontFamily = Tech.Mono, fontSize = 13.sp, color = Tech.Caution) } }
    EngineHint("Compare it with the line \"Certificate SHA-256\" in the installer's output. Only a match is trusted.")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniAction("Yes, it matches", primary = true) { setup.answer(step.seen, matches = true) }
        MiniAction("No") { setup.answer(step.seen, matches = false) }
    }
}

@Composable private fun TokenStep(setup: EngineSetup, step: EngineStep.Token) {
    val field = remember { TextFieldState() }
    fun submit() {
        val token = field.text.toString().toCharArray()
        field.clearText()
        setup.pair(step.pin, token)
    }
    Text("Enter the pairing token the installer showed once.", fontSize = 12.sp, color = Tech.Ink)
    SecretInput(field, "Pairing token (25 letters and digits)", onSubmit = ::submit)
    Row { MiniAction(if (setup.busy) "Pairing…" else "Pair", primary = true, enabled = !setup.busy) { submit() } }
    EngineHint("The system's password safe may ask once to keep the token. Without it, the pairing lasts until RingMASTER closes.")
}

@Composable private fun DoneStep(step: EngineStep.Done) {
    Text("Paired. RingMASTER now reads its hardware through the RingMASTER Engine, and on Linux its radios too.", fontSize = 13.sp, color = Tech.Green)
    EngineHint("Engine ${step.link.version} at ${step.link.host}:${step.link.port}. Settings › RingMASTER Engine lists it.")
    if (!step.link.tokenInSafe) {
        Text(ENGINE_TOKEN_THIS_RUN, fontSize = 12.sp, color = Tech.Caution)
    }
}

/** A sentence about a bundle file that cannot be used (chosen, or named by RINGMASTER_ENGINE_BUNDLE), shown in the setup dialog. */
internal object GuestEngineProblems {
    var last by mutableStateOf<String?>(null)
        private set
    fun report(sentence: String) { last = sentence }
    fun clear() { last = null }
}
