@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.guesthelper.GUEST_HELPER_NO_BUNDLE
import local.ringleader.core.guesthelper.GUEST_HELPER_PORT
import local.ringleader.core.guesthelper.GUEST_HELPER_UNINSTALL
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperIdentity
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.guestHelperAge
import local.ringleader.core.guesthelper.guestHelperAgeOf
import local.ringleader.core.guesthelper.guestHelperAgeSentence

/*
 * Settings › RingMASTER Engine › Windows Subsystem for Linux: Windows-only manual setup, saved status, and radio
 * inventory for one selected local WSL 2 distribution over 127.0.0.1. Requires no Proxmox connection.
 */

internal const val WSL_ENGINE_INTRO =
    "On Windows, RingMASTER can pair with a RingMASTER Engine you install inside one local WSL 2 distribution over " +
        "127.0.0.1 (listen=loopback). RingMASTER never starts WSL, runs root commands, or changes Windows settings."
internal const val WSL_ENGINE_EMPTY =
    "No WSL 2 distribution is paired yet. Install the Linux Engine inside a WSL 2 distribution with listen=loopback, then pair it here."

@Composable internal fun WslEngineSettingsSection(hub: EngineHub?, discovery: WslDiscovery) {
    SectionLabel("Windows Subsystem for Linux")
    Text(WSL_ENGINE_INTRO, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
    if (hub == null) {
        Text(WSL_ENGINE_EMPTY, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
        return
    }
    val version by hub.version.collectAsState()
    val links = remember(hub, version) { hub.wslPairings.list() }
    var detection by remember(discovery) { mutableStateOf<WslDetection?>(null) }
    var dialogTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    LaunchedEffect(discovery, links.size) {
        if (links.isNotEmpty()) {
            detection = withContext(Dispatchers.IO) { discovery.detect() }
        }
    }
    hub.wslPairings.blockedReason?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val label = if (links.isEmpty()) "Set up WSL Engine…" else "Change WSL Engine…"
        MiniAction(label, primary = links.isEmpty()) {
            val current = links.firstOrNull()
            val distro = (current?.place as? GuestHelperPlace.Wsl)?.distribution.orEmpty()
            dialogTarget = distro to (current?.port ?: GUEST_HELPER_PORT)
        }
    }
    if (links.isEmpty()) {
        Text(WSL_ENGINE_EMPTY, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
    } else {
        val known = (detection as? WslDetection.Ready)?.distros.orEmpty()
        links.forEach { link ->
            val distro = (link.place as? GuestHelperPlace.Wsl)?.distribution.orEmpty()
            val detected = known.firstOrNull { it.name.equals(distro, ignoreCase = true) }
            WslPairingRow(
                hub = hub,
                link = link,
                detected = detected,
                refreshDetection = {
                    val fresh = withContext(Dispatchers.IO) { discovery.detect() }
                    detection = fresh
                    (fresh as? WslDetection.Ready)?.distros?.firstOrNull { it.name.equals(distro, ignoreCase = true) }
                },
                onRepair = { dialogTarget = distro to link.port },
            )
        }
    }
    dialogTarget?.let { (initialDistro, initialPort) ->
        WslEngineSetupDialog(hub, discovery, initialDistro, initialPort) { dialogTarget = null }
    }
}

@Composable internal fun WslPairingRow(
    hub: EngineHub,
    link: GuestHelperLink,
    detected: WslDistro?,
    refreshDetection: suspend () -> WslDistro?,
    onRepair: () -> Unit,
) {
    val distribution = (link.place as? GuestHelperPlace.Wsl)?.distribution ?: enginePlaceLabel(link.place)
    val scope = rememberCoroutineScope()
    var busy by remember(link.id) { mutableStateOf(false) }
    var said by remember(link.id) { mutableStateOf<String?>(null) }
    var liveIdentity by remember(link.id) { mutableStateOf<GuestHelperIdentity?>(null) }
    var inventory by remember(link.id) { mutableStateOf<GuestProbeView?>(null) }
    var showRemove by remember(link.id) { mutableStateOf(false) }

    fun act(block: suspend (WslDistro?) -> String?) {
        if (busy) return
        busy = true
        said = null
        scope.launch {
            var latestDistro = detected
            try {
                latestDistro = refreshDetection() ?: detected
                said = block(latestDistro)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                said = wslFailureSentence(e, distribution, latestDistro, link.port)
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .3f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val title = listOf(enginePlaceLabel(link.place), link.hostName).filter { it.isNotBlank() }.joinToString(" · ")
            Text(title, Modifier.weight(1f).identity(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
            if (detected != null) {
                StatusTag(if (detected.isRunning) "WSL running" else "WSL ${detected.state.lowercase()}", healthy = detected.isRunning)
            }
        }
        Text(
            "${link.host}:${link.port} · Engine ${link.version} · ${engineSeenText(link.lastSeen)}",
            Modifier.identity(),
            fontFamily = Tech.Mono,
            fontSize = 11.sp,
            color = Tech.Muted,
        )
        if (detected?.isStopped == true) {
            Text("$distribution is stopped in WSL. Start it before checking status or reading radios. $WSL_KEEP_OPEN",
                fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution)
        }
        val age = liveIdentity?.let(::guestHelperAge) ?: guestHelperAgeOf(link.version)
        val shownVersion = liveIdentity?.version ?: link.version
        guestHelperAgeSentence(age, shownVersion)?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
        engineTokenNote(hub.wslPairings, link)?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MiniAction("Check now", enabled = !busy) {
                act {
                    val who = withContext(Dispatchers.IO) {
                        val identity = hub.wslPairings.client(link).whoami()
                        hub.wslPairings.seen(link.id, identity).getOrThrow()
                        identity
                    }
                    liveIdentity = who
                    hub.changed()
                    "It answered: Engine ${who.version} on ${who.osName.ifBlank { who.host }} (${who.arch})."
                }
            }
            MiniAction("Read radios", primary = inventory == null, enabled = !busy) {
                act {
                    inventory = withContext(Dispatchers.IO) { readWslRadioInventory(hub, link, distribution) }
                    null
                }
            }
            MiniAction("Re-pair…", enabled = !busy, onClick = onRepair)
            MiniAction("Unpair", enabled = !busy) {
                act {
                    withContext(Dispatchers.IO) { hub.wslPairings.unpair(link.id).getOrThrow() }
                    hub.changed()
                    "Unpaired. The Engine is still installed in WSL ($distribution) until you remove it there."
                }
            }
            MiniAction("How to remove it") { showRemove = !showRemove }
        }
        if (showRemove) WslRemoveCommand(distribution)
        said?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted) }
        inventory?.let { WslRadioInventoryPanel(distribution, it) }
    }
}

@Composable private fun WslRemoveCommand(distribution: String) {
    val clipboard = LocalClipboardManager.current
    Text("Run this inside WSL ($distribution), as root, then unpair here:", Modifier.identity(), fontSize = 12.sp, color = Tech.Ink)
    Text(GUEST_HELPER_UNINSTALL, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Amber)
    Row { MiniAction("Copy the command") { clipboard.setText(AnnotatedString(GUEST_HELPER_UNINSTALL)) } }
}

@Composable private fun WslRadioInventoryPanel(distribution: String, probe: GuestProbeView) {
    RadioPanel(Modifier.fillMaxWidth(), rail = Tech.Green, padding = 10.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "RADIO INVENTORY · WSL ${distribution.uppercase()}",
                Modifier.identity(),
                fontFamily = Tech.Mono,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
                color = Tech.Muted,
            )
            probe.note?.let { RadioNoteLine(it, size = 11) }
            if (probe.bluetooth.isEmpty() && probe.wifi.isEmpty()) {
                Text(WSL_NO_RADIOS, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink)
            }
            probe.bluetooth.forEach { c -> WslProbeRadioRow(RadioKind.Bluetooth, c.name, c.driver, c.address, c.state, c.stateWhy) }
            probe.wifi.forEach { w -> WslProbeRadioRow(RadioKind.WiFi, w.name, w.driver, w.address, w.state, w.stateWhy) }
        }
    }
}

@Composable private fun WslProbeRadioRow(
    kind: RadioKind,
    name: String,
    driver: String?,
    address: String?,
    state: RadioState,
    why: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RadioGlyph(kind)
            val title = listOfNotNull(name, driver?.let { "driver $it" }).joinToString(" · ")
            Text(title, fontFamily = Tech.Mono, fontSize = 12.sp, color = Tech.Ink)
            address?.let { Text(it, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted) }
            RadioStateTag(state)
        }
        if (why.isNotEmpty()) Text(why, Modifier.padding(start = 26.dp), fontSize = 11.sp, color = Tech.Muted)
    }
}

@Composable internal fun WslEngineSetupDialog(
    hub: EngineHub,
    discovery: WslDiscovery,
    initialDistribution: String = "",
    initialPort: Int = GUEST_HELPER_PORT,
    onClose: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val setup = remember(hub, discovery, initialDistribution, initialPort) {
        WslEngineSetup(hub, discovery, scope, initialDistribution, initialPort, onClose)
    }
    LaunchedEffect(setup) { setup.refreshDistributions() }
    DisposableEffect(setup) { onDispose { setup.close() } }
    val subtitle = setup.distribution.trim().takeIf { it.isNotEmpty() }?.let { "WSL · $it · $WSL_ENGINE_HOST" }
        ?: "Windows Subsystem for Linux · $WSL_ENGINE_HOST"
    TechDialog(
        title = "Set up WSL RingMASTER Engine",
        onDismiss = { setup.close() },
        width = 680.dp,
        subtitle = subtitle,
        dismiss = Dismiss.Confirm,
        actions = {
            if (setup.step !is WslEngineStep.Configure && setup.step !is WslEngineStep.Done) {
                TechAction("Back", enabled = !setup.busy) { setup.back() }
            }
            val done = setup.step is WslEngineStep.Done
            TechAction(if (done) "Done" else "Close", active = done) { setup.close() }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (val current = setup.step) {
                WslEngineStep.Configure -> WslConfigureStep(setup, hub)
                is WslEngineStep.Fingerprint -> WslFingerprintStep(setup, current)
                is WslEngineStep.Token -> WslTokenStep(setup, current)
                is WslEngineStep.Done -> WslDoneStep(current)
            }
            setup.error?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution) }
        }
    }
}

@Composable private fun WslConfigureStep(setup: WslEngineSetup, hub: EngineHub) {
    val chosen by hub.chosenBundle.collectAsState()
    val hostArch = remember { wslHostArch() }
    val bundle = chosen?.takeIf { it.os == GuestHelperOs.Linux } ?: hub.bundleFor(hostArch)
    val existing = remember(hub, setup.distribution) {
        hub.wslPairings.list().firstOrNull()?.place as? GuestHelperPlace.Wsl
    }

    SectionLabel("1. Select WSL 2 distribution")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MiniAction(if (setup.detecting) "Reading WSL…" else "Refresh distributions", enabled = !setup.detecting && !setup.busy) {
            setup.refreshDistributions()
        }
        WslHint("Read-only check via wsl.exe --list --verbose. No distribution is started.")
    }
    when (val found = setup.detection) {
        null -> if (setup.detecting) WslHint("Checking registered WSL distributions…")
        is WslDetection.Unavailable -> Text(found.reason, fontSize = 12.sp, color = Tech.Muted)
        is WslDetection.Ready -> {
            if (found.wsl2.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    found.wsl2.forEach { distro ->
                        val selected = setup.distribution.trim().equals(distro.name, ignoreCase = true)
                        MiniAction(distro.choiceLabel, primary = selected, enabled = !setup.busy) {
                            setup.selectDistribution(distro.name)
                        }
                    }
                }
            } else if (found.distros.isNotEmpty()) {
                Text("Only WSL 1 distributions were found. RingMASTER Engine needs a WSL 2 distribution.", fontSize = 12.sp, color = Tech.Caution)
            } else {
                Text("No installed WSL distributions were reported. Install or import a WSL 2 distribution first, or enter its name below.",
                    fontSize = 12.sp, color = Tech.Muted)
            }
        }
    }
    TechField(setup.distribution, { setup.distribution = it }, "WSL 2 distribution", Modifier.width(320.dp).identity(),
        placeholder = "Ubuntu-24.04", enabled = !setup.busy)
    setup.detectedDistro?.let { distro ->
        if (!distro.isWsl2) {
            Text("${distro.name} is WSL ${distro.version}. Choose a WSL 2 distribution.", fontSize = 12.sp, color = Tech.Caution)
        } else if (distro.isStopped) {
            Text("${distro.name} is stopped. Start it in a terminal first. $WSL_KEEP_OPEN",
                fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution)
        }
    }
    if (existing != null && setup.distribution.isNotBlank() && !existing.distribution.equals(setup.distribution.trim(), ignoreCase = true)) {
        WslHint("Pairing ${setup.distribution.trim()} replaces the current WSL pairing (${existing.distribution}).")
    }

    SectionLabel("2. Manual install inside WSL")
    WslBundleLine(bundle, hub)
    val shell = wslRootShellCommand(setup.distribution)
    if (shell != null) {
        Text("Open a root shell in the distribution from a Windows terminal:", fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink)
        WslCommandBox(shell)
    }
    Text(if (bundle != null) "Then paste this into that shell. It checks the bundle's SHA-256 and installs it:"
        else "Then unpack a Linux Engine bundle there and run its installer:", fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink)
    WslCommandBox(wslInstallCommand(setup.port, bundle))
    WslHint(
        "Writes listen=loopback to /etc/ringmaster-engine/engine.conf so the Engine binds 127.0.0.1 only, " +
            "then prints Certificate SHA-256 and a one-time pairing token."
    )

    SectionLabel("3. Pair on local loopback")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        TechField(WSL_ENGINE_HOST, {}, "Address (fixed)", Modifier.width(200.dp), enabled = false)
        TechField(setup.port, { setup.port = it }, "Port", Modifier.width(120.dp), enabled = !setup.busy)
    }
    Row {
        MiniAction(if (setup.busy) "Reading…" else "Read its certificate", primary = true, enabled = !setup.busy) {
            setup.readCertificate()
        }
    }
    WslHint("Reading the certificate connects only to $WSL_ENGINE_HOST, trusts nothing yet, and sends no token.")
}

@Composable private fun WslBundleLine(bundle: GuestHelperBundle?, hub: EngineHub) {
    val host = LocalAppHost.current
    when {
        bundle == null -> Text(
            if (host.filePicker) GUEST_HELPER_NO_BUNDLE else "This build does not include the Engine bundle. Pair with an Engine already installed in WSL.",
            fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Caution,
        )
        bundle.packaged -> WslHint("Engine ${bundle.version} for ${bundle.arch}, packed with this app. SHA-256 ${bundle.sha256}")
        else -> Text("Engine ${bundle.version} for ${bundle.arch} from ${bundle.file.fileName} (not a release file). SHA-256 ${bundle.sha256}",
            Modifier.identity(), fontSize = 11.sp, lineHeight = 16.sp, color = Tech.Caution)
    }
    GuestEngineProblems.last?.let { Text(it, fontSize = 11.sp, color = Tech.Caution) }
    if ((bundle == null || !bundle.packaged) && host.filePicker) {
        Row { MiniAction("Choose a bundle file…") { chooseBundle(hub, host) } }
    }
}

@Composable private fun WslCommandBox(command: String) {
    val clipboard = LocalClipboardManager.current
    SelectionContainer {
        Text(command, Modifier.fillMaxWidth().identity(), fontFamily = Tech.Mono, fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Amber)
    }
    Row { MiniAction("Copy the command") { clipboard.setText(AnnotatedString(command)) } }
}

@Composable private fun WslFingerprintStep(setup: WslEngineSetup, step: WslEngineStep.Fingerprint) {
    Text(ENGINE_FINGERPRINT_QUESTION, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
    WslHint("Target: WSL ${step.distribution} at $WSL_ENGINE_HOST:${step.seen.port}")
    val pairs = step.seen.shown.split(':').chunked(16).map { it.joinToString(":") }
    Column(Modifier.identity()) {
        pairs.forEach { Text(it, fontFamily = Tech.Mono, fontSize = 13.sp, color = Tech.Caution) }
    }
    WslHint("Compare it with the line \"Certificate SHA-256\" in the WSL installer's output. Only a match is trusted.")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniAction("Yes, it matches", primary = true) { setup.answer(step, matches = true) }
        MiniAction("No") { setup.answer(step, matches = false) }
    }
}

@Composable private fun WslTokenStep(setup: WslEngineSetup, step: WslEngineStep.Token) {
    val field = remember { TextFieldState() }
    DisposableEffect(field) { onDispose { wipeSecretInput(field) } }
    fun submit() {
        val current = field.text
        val token = CharArray(current.length) { current[it] }
        wipeSecretInput(field)
        setup.pair(step, token)
    }
    Text("Enter the pairing token the installer in ${step.distribution} showed once.", Modifier.identity(), fontSize = 12.sp, color = Tech.Ink)
    SecretInput(field, "Pairing token (25 letters and digits)", onSubmit = ::submit)
    Row { MiniAction(if (setup.busy) "Pairing…" else "Pair", primary = true, enabled = !setup.busy) { submit() } }
    WslHint("Windows Credential Manager keeps the token when available. Without it, the pairing lasts until RingMASTER closes.")
}

@Composable private fun WslDoneStep(step: WslEngineStep.Done) {
    val distro = (step.link.place as? GuestHelperPlace.Wsl)?.distribution ?: enginePlaceLabel(step.link.place)
    Text("Paired with WSL $distro.", Modifier.identity(), fontSize = 13.sp, color = Tech.Green)
    WslHint("Engine ${step.link.version} on ${step.identity.osName.ifBlank { step.identity.host }} at ${step.link.host}:${step.link.port}. " +
        "Check status and read radios in Settings › RingMASTER Engine.")
    WslHint(WSL_KEEP_OPEN)
    if (!step.link.tokenInSafe) Text(ENGINE_TOKEN_THIS_RUN, fontSize = 12.sp, color = Tech.Amber)
}

@Composable private fun WslHint(text: String) {
    Text(text, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = Tech.Mono, color = Tech.Muted)
}
