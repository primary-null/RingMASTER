package local.ringleader.core.guesthelper

import local.ringleader.core.Guest
import local.ringleader.core.GuestRefusal
import local.ringleader.core.HardwareSummary
import local.ringleader.core.guestRadioRefusal
import local.ringleader.core.qemuAgentEnabled
import local.ringleader.core.windowsGuestOs

/*
 * Setting up the Engine for one guest: which ways in are open, best first, and the pairing that follows an install through
 * the guest agent, which needs no question because the fingerprint and token came back over Proxmox itself.
 */

/** A way to get the Engine into a guest or onto a node, best first. */
enum class GuestHelperWay(val label: String) {
    /** The app sends the bundle and runs the installer through the QEMU guest agent, then pairs by itself. */
    GuestAgent("Through the guest agent"),
    /** The node's own console in RingMASTER, with the command filled in; the person presses Enter. */
    Console("In the node's console"),
    /** One line for a terminal on this computer: it copies the bundle over SSH and starts the installer there. */
    SshCopy("Over SSH from this computer"),
    /** The app serves the bundle once on this computer; the user pastes one command in the guest. */
    OneTimeLink("One-time link from this computer"),
    /** The guest downloads the bundle from the public release page; the user pastes the command. */
    ReleaseCommand("Command to copy"),
}

/** What [hardware], a VM's configuration, says the guest runs. Containers and nodes are always Linux. */
fun guestHelperOs(hardware: HardwareSummary?): GuestHelperOs =
    if (hardware?.fields?.get("ostype")?.lowercase() in windowsGuestOs) GuestHelperOs.Windows else GuestHelperOs.Linux

/**
 * Why the guest agent cannot carry an Engine into [guest], or null when it may be tried. The same reasons as for a radio scan
 * through the agent, but for one: a scan needs Linux, and the Engine has a Windows build.
 */
fun guestHelperAgentRefusal(guest: Guest, directPve: Boolean, hardware: HardwareSummary?): GuestRefusal? {
    val refusal = guestRadioRefusal(guest, directPve, hardware)
    if (refusal != GuestRefusal.WindowsGuest) return refusal
    return GuestRefusal.AgentOff.takeIf { !qemuAgentEnabled(hardware?.fields?.get("agent")) }
}

/**
 * The ways open for [guest], best first. [agentRefusal] is why the guest agent cannot be used (null: it may be tried;
 * the token's permission shows only when it is). Without a bundle nothing can be installed. The release page has only the
 * bundles this app's own release packed, so a bundle a developer chose cannot be fetched from there. A bundle for another
 * system than the guest's [os] opens no way at all.
 */
fun guestHelperWays(
    guest: Guest, agentRefusal: GuestRefusal?, bundle: GuestHelperBundle?, os: GuestHelperOs = GuestHelperOs.Linux,
): List<GuestHelperWay> {
    if (bundle == null || bundle.os != os) return emptyList()
    return buildList {
        if (guest.kind == "VM" && agentRefusal == null) add(GuestHelperWay.GuestAgent)
        add(GuestHelperWay.OneTimeLink)
        if (bundle.packaged) add(GuestHelperWay.ReleaseCommand)
    }
}

/** The ways onto [node], best first. A node has no guest agent; without a Linux bundle there is no way. */
fun guestHelperWays(@Suppress("UNUSED_PARAMETER") node: GuestHelperPlace.Node, bundle: GuestHelperBundle?): List<GuestHelperWay> {
    if (bundle == null || bundle.os != GuestHelperOs.Linux) return emptyList()
    return buildList {
        add(GuestHelperWay.Console)
        add(GuestHelperWay.SshCopy)
        add(GuestHelperWay.OneTimeLink)
        if (bundle.packaged) add(GuestHelperWay.ReleaseCommand)
    }
}

const val GUEST_HELPER_NO_ADDRESS = "The installer did not say where it can be reached. Enter its address to pair."

/** [pairFromInstaller] for a guest. */
fun pairFromInstaller(
    pairing: GuestHelperPairing,
    pairings: GuestHelperPairings,
    guest: Guest,
    installed: GuestHelperInstalled,
    host: String? = installed.addresses.firstOrNull(),
): GuestHelperLink = pairFromInstaller(pairing, pairings, guestHelperPlace(guest), installed, host)

/**
 * Pairs [place], a guest or a node, with what its installer printed: the certificate is read on the network and must be the one the installer
 * made, then the token is checked and the pairing saved. [host] defaults to the first address the guest printed.
 * The token in [installed] is wiped either way.
 */
fun pairFromInstaller(
    pairing: GuestHelperPairing,
    pairings: GuestHelperPairings,
    place: GuestHelperPlace,
    installed: GuestHelperInstalled,
    host: String? = installed.addresses.firstOrNull(),
): GuestHelperLink {
    val token = installed.token ?: throw GuestHelperException(GuestHelperFailure.WrongToken,
        "The Engine was already installed, so no new token was shown. Remove it and install again, or pair with its token.")
    try {
        require(place !is GuestHelperPlace.Wsl) { "WSL is paired in Settings." }
        val address = host ?: throw GuestHelperException(GuestHelperFailure.Unreachable, GUEST_HELPER_NO_ADDRESS)
        val seen = pairing.readCertificate(address, installed.port, expected = installed.fingerprint)
        // The user confirmed the install; the fingerprint came back on its own way and must match, which confirm() checks.
        val pin = pairing.confirm(seen, userConfirmed = true)
        val identity = pairing.checkToken(pin, token.copyOf())
        val link = pairing.link(place, pin, identity)
        return pairings.save(link, token.copyOf()).getOrThrow()
    } finally {
        token.fill(Char(0))
    }
}
