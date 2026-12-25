@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.Guest
import local.ringleader.core.GuestAgentAvailability
import local.ringleader.core.HardwareSummary
import local.ringleader.core.PDM_KIND
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guestRadioRefusal
import local.ringleader.core.guesthelper.GUEST_HELPER_ABOUT
import local.ringleader.core.guesthelper.GUEST_HELPER_NEW_TOKEN
import local.ringleader.core.guesthelper.GUEST_HELPER_WINDOWS_NEW_TOKEN
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.guestHelperAgeOf
import local.ringleader.core.guesthelper.guestHelperAgeSentence
import local.ringleader.core.guesthelper.guestHelperOs
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.core.guesthelper.guestHelperRights
import local.ringleader.core.guesthelper.guestHelperUninstall

/*
 * Settings › RingMASTER Engine: what it is, where it is paired, and the way to unpair or remove it. Removing runs the
 * uninstaller through the guest agent where that can be used (one confirmation), and otherwise shows the command.
 */

/** The app's Engine where Settings opens; null where there is none (scenes and tests). */
internal val LocalEngineHub = staticCompositionLocalOf<EngineHub?> { null }

internal const val ENGINE_SETTINGS_EMPTY =
    "Nothing is paired yet. The setup shows each step, for a Proxmox node, a Linux guest or a Windows guest."
internal const val ENGINE_SETTINGS_USES =
    "Used for the hardware metrics of a guest or node, and by a guest's Radios tab: Look inside, the Bluetooth scan and the Wi-Fi " +
        "scan. Without a pairing the Radios tab uses the guest agent."

/** Said when the token is kept in memory only: there is no password safe, or it did not take the token (its prompt was declined). */
internal const val ENGINE_TOKEN_THIS_RUN =
    "The password safe did not keep the token, so the pairing lasts only until RingMASTER closes."

internal const val ENGINE_TOKEN_GONE =
    "The pairing ended when RingMASTER last closed, because the password safe did not keep its token. To pair again, make a new " +
        "token where the Engine runs. On Linux, as root: $GUEST_HELPER_NEW_TOKEN. " +
        "On Windows, in PowerShell opened as Administrator: $GUEST_HELPER_WINDOWS_NEW_TOKEN"

/** What to say about a token that is not in the safe, or null when it is. */
internal fun engineTokenNote(pairings: GuestHelperPairings, link: GuestHelperLink): String? = when {
    link.tokenInSafe -> null
    pairings.hasToken(link) -> ENGINE_TOKEN_THIS_RUN
    else -> ENGINE_TOKEN_GONE
}

/** How a pairing's place reads: "VM 112 on 192.0.2.1", "Node pve-a", or "WSL Ubuntu-24.04". */
internal fun enginePlaceLabel(place: GuestHelperPlace): String = when (place) {
    is GuestHelperPlace.Guest -> {
        val kind = if (place.guest.kind == "VM") "VM" else "Container"
        val server = place.remote.substringAfter("://").substringBefore('/').ifBlank { null }
        listOfNotNull("$kind ${place.guest.vmid}", server?.let { "on $it" }).joinToString(" ")
    }
    is GuestHelperPlace.Node -> "Node ${place.node}"
    is GuestHelperPlace.Wsl -> "WSL ${place.distribution}"
}

internal fun enginePlaceTargetWhere(place: GuestHelperPlace): String = when (place) {
    is GuestHelperPlace.Guest -> "in the guest"
    is GuestHelperPlace.Node -> "on the node"
    is GuestHelperPlace.Wsl -> "in WSL (${place.distribution})"
}

/** The guest of [place] in this session's inventory, when it is there. */
internal fun inventoryGuest(state: WorkspaceState, place: GuestHelperPlace): Guest? =
    if (place !is GuestHelperPlace.Guest) null else state.overview?.guests?.firstOrNull { guestHelperPlace(it) == place }

private val seenFormat = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm")
internal fun engineSeenText(at: Instant?) = at?.let { "last seen " + seenFormat.format(it.atZone(ZoneId.systemDefault())) } ?: "not seen yet"

@Composable internal fun EngineSettingsSection(
    state: WorkspaceState,
    workspace: Workspace,
    wsl: WslDiscovery? = defaultWslDiscovery(LocalAppHost.current),
) {
    val hub = LocalEngineHub.current
    GUEST_HELPER_ABOUT.forEach { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Ink) }
    Text(ENGINE_SETTINGS_USES, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
    var walking by remember { mutableStateOf(false) }
    if (hub != null) {
        Row { MiniAction("Set up on a node or guest…", primary = true) { walking = true } }
        if (walking) EngineWalkthrough(hub, workspace, state) { walking = false }
    }
    if (wsl != null) WslEngineSettingsSection(hub, wsl)
    SectionLabel("Paired")
    val version = hub?.version?.collectAsState()?.value
    val links = remember(hub, version) { hub?.pairings?.list().orEmpty() }
    hub?.pairings?.blockedReason?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
    if (links.isEmpty()) Text(ENGINE_SETTINGS_EMPTY, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
    if (hub != null) links.forEach { link -> PairingRow(hub, workspace, state, link) }
}

@Composable internal fun PairingRow(
    hub: EngineHub, workspace: Workspace, state: WorkspaceState, link: GuestHelperLink,
    agentAccess: GuestAgentAvailability = workspace.guestAgentAvailability,
    loadHardware: suspend (Workspace, Guest) -> local.ringleader.core.HardwareSummary? = { w, g ->
        agentAccess.hardware(w, g)
    },
) {
    val scope = rememberCoroutineScope()
    var said by remember(link.id) { mutableStateOf<String?>(null) }
    var busy by remember(link.id) { mutableStateOf(false) }
    var consent by remember(link.id) { mutableStateOf(agentAccess.revision()) }
    var removalHardware by remember(link.id) { mutableStateOf<HardwareSummary?>(null) }
    var removalGuest by remember(link.id) { mutableStateOf<Guest?>(null) }
    var confirmRemove by remember(link.id) { mutableStateOf(false) }
    var showUpgrade by remember(link.id) { mutableStateOf(false) }
    var showCommand by remember(link.id) { mutableStateOf(false) }
    val guest = inventoryGuest(state, link.place)
    val node = remember(state.overview, link.place) { engineTargets(state).firstOrNull { it.guest == null && it.place == link.place } }
    val availability by agentAccess.version.collectAsState()
    val revision = agentAccess.revision()
    var hardware by remember(agentAccess, workspace, revision, guest?.resource, guest?.node, guest?.name, guest?.status, guest?.template) {
        mutableStateOf<local.ringleader.core.HardwareSummary?>(null)
    }
    LaunchedEffect(agentAccess, workspace, revision, guest?.resource, guest?.node, guest?.name, guest?.status, guest?.template, state.inspectionLoading) {
        hardware = null
        if (guest != null && guest.kind == "VM" && guest.status == "running" && state.kind != PDM_KIND && guest.scope.isEmpty()) {
            try { hardware = loadHardware(workspace, guest) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { said = setupFailure(e); showCommand = true }
        }
    }
    val agentRefusal = remember(agentAccess, workspace, availability, guest, hardware, state) {
        guest?.let { agentAccess.engineRefusal(it, hardware) }
    }
    val agentFree = guest != null && agentRefusal == null && hardware?.identity?.best(false) != null
    fun act(block: suspend () -> String?) {
        busy = true
        said = null
        scope.launch {
            try { said = block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { said = setupFailure(e); showCommand = true }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .3f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        val title = listOf(enginePlaceLabel(link.place), link.hostName).filter { it.isNotBlank() }.joinToString(" · ")
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
        Text("${link.host}:${link.port} · Engine ${link.version} · ${engineSeenText(link.lastSeen)}",
            fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Muted)
        guestHelperAgeSentence(guestHelperAgeOf(link.version), link.version)?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
        engineTokenNote(hub.pairings, link)?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MiniAction("Check now", enabled = !busy) { act { checkNow(hub, link) } }
            if ((guest != null || node != null) && hub.packagedBundles.isNotEmpty()) {
                MiniAction("Upgrade Engine…", enabled = !busy) { showUpgrade = true }
            }
            MiniAction("Unpair", enabled = !busy) { act { unpair(hub, link) } }
            if (agentFree) MiniAction("Remove…", enabled = !busy) {
                removalGuest = guest
                removalHardware = hardware
                consent = agentAccess.revision()
                confirmRemove = true
            }
            else MiniAction("How to remove it") { showCommand = !showCommand }
        }
        if (showCommand) RemoveCommand(link.place, engineSystems(link.place, hardware))
        said?.let { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted) }
    }
    if (showUpgrade && guest != null) {
        EngineSetupDialog(hub, workspace, state, guest, hardware, existing = link) { showUpgrade = false }
    }
    if (showUpgrade && node != null) EngineWalkthrough(hub, workspace, state, node.place) { showUpgrade = false }
    val confirmedHardware = removalHardware
    val confirmed = removalGuest
    if (confirmRemove && confirmed != null && confirmedHardware != null) {
        TechDialog("Remove the RingMASTER Engine?", { confirmRemove = false }, subtitle = enginePlaceLabel(link.place), actions = {
            TechAction("Remove", active = true) {
                confirmRemove = false
                act { removeThroughAgent(hub, workspace, confirmed, link, consent, confirmedHardware, agentAccess) }
            }
            TechAction("Cancel") { confirmRemove = false }
        }) {
            Text("RingMASTER will run the Engine's uninstaller in ${confirmed.kind} ${confirmed.id} through the QEMU guest agent. " +
                "It stops the service and removes the program, its folder and its account, then checks that nothing is left.",
                fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}

/** What the Engine at [place] may run on. Only a VM can have Windows, and only its configuration says so: until then it is either. */
internal fun engineSystems(place: GuestHelperPlace, hardware: HardwareSummary?): List<GuestHelperOs> = when {
    place !is GuestHelperPlace.Guest || place.guest.kind != "VM" -> listOf(GuestHelperOs.Linux)
    hardware == null -> GuestHelperOs.entries
    else -> listOf(guestHelperOs(hardware))
}

@Composable private fun RemoveCommand(place: GuestHelperPlace, systems: List<GuestHelperOs>) {
    val clipboard = LocalClipboardManager.current
    systems.forEach { os ->
        val command = guestHelperUninstall(os)
        val which = if (systems.size > 1) "On ${os.label}, run" else "Run"
        Text("$which this ${enginePlaceTargetWhere(place)}, ${guestHelperRights(os)}, then unpair here:", fontSize = 12.sp, color = Tech.Ink)
        Text(command, Modifier.identity(), fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Amber)
        Row { MiniAction("Copy the command") { clipboard.setText(AnnotatedString(command)) } }
    }
}

private suspend fun checkNow(hub: EngineHub, link: GuestHelperLink): String = withContext(Dispatchers.IO) {
    val identity = hub.pairings.client(link).whoami()
    hub.pairings.seen(link.id, identity).getOrThrow()
    hub.changed()
    "It answered: Engine ${identity.version} on ${identity.osName.ifBlank { identity.host }}."
}

private suspend fun unpair(hub: EngineHub, link: GuestHelperLink): String = withContext(Dispatchers.IO) {
    hub.pairings.unpair(link.id).getOrThrow()
    hub.changed()
    "Unpaired. The Engine is still installed ${enginePlaceTargetWhere(link.place)} until you remove it there."
}

private suspend fun removeThroughAgent(
    hub: EngineHub, workspace: Workspace, guest: Guest, link: GuestHelperLink, consent: Pair<Long, Long>,
    confirmedHardware: HardwareSummary, agentAccess: GuestAgentAvailability = workspace.guestAgentAvailability,
): String {
    withContext(Dispatchers.IO) {
        agentAccess.mutate(workspace, guest, consent, confirmedHardware) { connection, live ->
            hub.installer.remove(connection, live, guestHelperOs(confirmedHardware))
        }
    }
    unpair(hub, link)
    return "Removed from ${guest.kind} ${guest.id}, and unpaired. Nothing of the Engine is left there."
}
