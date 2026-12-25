package local.ringleader.core.guesthelper

import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import local.ringleader.core.BtScan
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestBluetoothGateway
import local.ringleader.core.GuestRadioGateway
import local.ringleader.core.GuestRadioKind
import local.ringleader.core.GuestRadioProbe
import local.ringleader.core.HardwareSummary
import local.ringleader.core.RecordedMember
import local.ringleader.core.WifiScan
import local.ringleader.core.guestBluetoothSource
import local.ringleader.core.guestRadioSource
import local.ringleader.core.integrations.GuestRef
import local.ringleader.core.metrics.EngineMetricCarrier
import local.ringleader.core.metrics.EngineMetricReads
import local.ringleader.core.parseBluezScanOutput
import local.ringleader.core.parseGuestRadioProbe
import local.ringleader.core.parseLinuxWifiScan

/*
 * The Engine as a second way into a guest. It runs the same radio scripts as the guest agent, and its text goes to the same
 * parsers. Which way a call goes is decided in one place, [guestRadioRoute]: a paired Engine for that guest first, the
 * guest agent otherwise.
 */

/** The pairing place of [guest]: its kind, id and scope, on its own server. */
fun guestHelperPlace(guest: Guest) = GuestHelperPlace.Guest(GuestRef(guest.kind, guest.id, guest.scope), guest.remote)

/** The pairing place of a node, on its own server. */
fun guestHelperPlace(node: RecordedMember) = GuestHelperPlace.Node(node.name, remote = node.remote)

/** Which way a call into a guest goes. */
enum class GuestRadioRoute { Engine, GuestAgent }

/** THE choice: an Engine paired for the guest is used whenever there is one; otherwise the guest agent, with its own refusals. */
fun guestRadioRoute(pairing: GuestHelperLink?): GuestRadioRoute = if (pairing != null) GuestRadioRoute.Engine else GuestRadioRoute.GuestAgent

/** Finds the pairing of a guest, or null. [GuestHelperPairings.forPlace] in the app; a map in tests. */
fun interface GuestHelperFinder {
    fun pairingFor(guest: Guest): GuestHelperLink?
}

/** Only pairings that can work: one whose token ended with an earlier run must not stand in the way of the guest agent. */
fun GuestHelperPairings.finder() = GuestHelperFinder { guest -> forPlace(guestHelperPlace(guest))?.takeIf(::hasToken) }

/** Opens a client for a pairing. [GuestHelperPairings.client] in the app; a fake Engine's client in tests. */
fun interface GuestHelperClients {
    fun clientFor(link: GuestHelperLink): GuestHelperClient
}

const val GUEST_HELPER_NOT_PAIRED = "No $GUEST_HELPER_NAME is paired for this guest."

/**
 * Inside a container, `/sys/class/bluetooth` is not separated from the node: it lists the node's controllers, which the
 * container cannot use. They are taken out of the container's own list and said in words instead.
 */
fun containerRadioProbe(probe: GuestRadioProbe): GuestRadioProbe {
    val borrowed = probe.radios.count { it.kind == GuestRadioKind.Bluetooth }
    if (borrowed == 0) return probe
    val controllers = if (borrowed == 1) "Bluetooth controller" else "$borrowed Bluetooth controllers"
    val sentence = "The node's $controllers show through here, but a container cannot use them unless the node passes one in."
    val own = probe.radios.filterNot { it.kind == GuestRadioKind.Bluetooth }
    val note = listOfNotNull(probe.note.takeIf { own.isNotEmpty() }, sentence).joinToString(" ")
    return probe.copy(radios = own, note = note)
}

const val GUEST_HELPER_RUN_TIMED_OUT = "The $GUEST_HELPER_NAME stopped the radio tools because they took too long. This may be incomplete."
const val GUEST_HELPER_RUN_TRUNCATED = "The answer was too long and was cut short. This may be incomplete."

/** What the Engine says went wrong with a run, or null when the script ended by itself and its text is whole. */
internal fun runProblem(run: GuestHelperRun): String? = when {
    run.timedOut -> GUEST_HELPER_RUN_TIMED_OUT
    run.truncated -> GUEST_HELPER_RUN_TRUNCATED
    run.exit != 0 -> "The radio tools in the guest failed" + (run.exit?.let { " (exit $it)." } ?: ".")
    else -> null
}

/** The probe and the Wi-Fi scan through a paired Engine. Refuses with [GUEST_HELPER_NOT_PAIRED] when there is no pairing. */
class GuestHelperRadioGateway(
    private val finder: GuestHelperFinder,
    private val clients: GuestHelperClients,
    private val clock: () -> Instant = Instant::now,
) : GuestRadioGateway {
    override suspend fun probe(connection: Connection, guest: Guest, hardware: HardwareSummary?): GuestRadioProbe =
        runInterruptible(Dispatchers.IO) {
            val run = client(guest).radios()
            val read = parseGuestRadioProbe(run.output, guestRadioSource(guest), clock())
            val problem = runProblem(run)
            val probe = if (problem == null) read else read.copy(note = problem, complete = false)
            if (guest.kind == "VM") probe else containerRadioProbe(probe)
        }

    override suspend fun wifiScan(connection: Connection, guest: Guest, hardware: HardwareSummary?, seconds: Int): WifiScan =
        runInterruptible(Dispatchers.IO) {
            val window = seconds.coerceIn(GuestHelperClient.SCAN_SECONDS.first, GuestHelperClient.SCAN_SECONDS.last)
            val run = client(guest).scanWifi(window)
            val scan = parseLinuxWifiScan(run.output, guestRadioSource(guest), clock())
            // The parser's own reason is the more exact one: no adapter, no tool, not allowed.
            if (scan.note == null) scan.copy(note = runProblem(run)) else scan
        }

    private fun client(guest: Guest): GuestHelperClient {
        val link = finder.pairingFor(guest) ?: throw GuestHelperException(GuestHelperFailure.Refused, GUEST_HELPER_NOT_PAIRED)
        return clients.clientFor(link)
    }
}

/** The Bluetooth scan through a paired Engine: its `bt-scan.sh` prints what the guest agent's scan prints, for the same parser. */
class GuestHelperBluetoothGateway(
    private val finder: GuestHelperFinder,
    private val clients: GuestHelperClients,
    private val clock: () -> Instant = Instant::now,
) : GuestBluetoothGateway {
    override suspend fun scan(connection: Connection, guest: Guest, seconds: Int): BtScan = runInterruptible(Dispatchers.IO) {
        val link = finder.pairingFor(guest) ?: throw GuestHelperException(GuestHelperFailure.Refused, GUEST_HELPER_NOT_PAIRED)
        val window = seconds.coerceIn(GuestHelperClient.SCAN_SECONDS.first, GuestHelperClient.SCAN_SECONDS.last)
        val run = clients.clientFor(link).scanBluetooth(window)
        val problem = runProblem(run)
        val scan = try {
            parseBluezScanOutput(run.output, guestBluetoothSource(guest), clock())
        } catch (e: IllegalStateException) {
            // BlueZ answers in one piece of JSON, which a cut makes unreadable: say what happened, not that it is invalid.
            throw if (problem == null) e else IllegalStateException(problem, e)
        }
        if (scan.note == null) scan.copy(note = problem) else scan
    }
}

/**
 * Probe and Wi-Fi scan by [guestRadioRoute]: the Engine when one is paired for the guest, [agent] otherwise. It also carries
 * the paired Engines' hardware metrics to the workspace, which gets this gateway from the app anyway.
 */
class RoutedGuestRadioGateway(
    private val engine: GuestRadioGateway,
    private val agent: GuestRadioGateway,
    private val finder: GuestHelperFinder,
    override val engineMetrics: EngineMetricReads? = null,
) : GuestRadioGateway, EngineMetricCarrier {
    private fun way(guest: Guest) = if (guestRadioRoute(finder.pairingFor(guest)) == GuestRadioRoute.Engine) engine else agent

    override suspend fun probe(connection: Connection, guest: Guest, hardware: HardwareSummary?): GuestRadioProbe =
        way(guest).probe(connection, guest, hardware)

    override suspend fun wifiScan(connection: Connection, guest: Guest, hardware: HardwareSummary?, seconds: Int): WifiScan =
        way(guest).wifiScan(connection, guest, hardware, seconds)
}

/** The Bluetooth scan inside a guest by [guestRadioRoute]. */
class RoutedGuestBluetoothGateway(
    private val engine: GuestBluetoothGateway,
    private val agent: GuestBluetoothGateway,
    private val finder: GuestHelperFinder,
) : GuestBluetoothGateway {
    override suspend fun scan(connection: Connection, guest: Guest, seconds: Int): BtScan {
        val way = if (guestRadioRoute(finder.pairingFor(guest)) == GuestRadioRoute.Engine) engine else agent
        return way.scan(connection, guest, seconds)
    }
}
