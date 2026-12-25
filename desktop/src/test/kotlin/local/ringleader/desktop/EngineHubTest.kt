package local.ringleader.desktop

import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.Guest
import local.ringleader.core.NoVault
import local.ringleader.core.RecordedMember
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperOs
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperStore
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.core.integrations.GuestRef
import local.ringleader.core.integrations.ServiceWire
import local.ringleader.core.metrics.EngineMetricCarrier
import local.ringleader.core.parseHardware

/** The app's Engines by guest and node, their bundles by system, and the metrics that go with the gateway. */
class EngineHubTest {
    private val server = "https://example.test:8006"
    private val wire = ServiceWire("RingMASTER/test")
    private val linux = GuestHelperBundle("x86_64", "0.3.0", Path.of("linux"), "0".repeat(64), true)
    private val windows = linux.copy(file = Path.of("windows"), os = GuestHelperOs.Windows)
    private val hub = EngineHub(GuestHelperPairings(GuestHelperStore(null), NoVault("Test"), wire), wire, { listOf(linux, windows) })
    private fun member(name: String) = RecordedMember(server, name, "online", null, null, null, null, null, null, null, null)
    private fun pair(place: GuestHelperPlace) = hub.pairings.save(
        GuestHelperLink(place.toString(), place, "192.0.2.7", 8696, "a".repeat(64), "0.3.0", "fixture", Instant.EPOCH, null),
        "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE".toCharArray(),
    ).getOrThrow()

    @Test fun aNodeAndAGuestEachHaveTheirOwnPairing() {
        val guest = Guest(server, 100, "alpha", "node-a", "VM", "running")
        val onNode = pair(guestHelperPlace(member("node-a")))
        val inGuest = pair(guestHelperPlace(guest))
        assertEquals(onNode, hub.pairingFor(member("node-a")))
        assertEquals(onNode, hub.engineFor(member("node-a")))
        assertEquals(inGuest, hub.engineFor(guest))
        assertEquals(onNode, hub.forPlace(GuestHelperPlace.Node("node-a", remote = server)))
        assertNull(hub.pairingFor(member("node-b")))
        assertNull(hub.forPlace(GuestHelperPlace.Node("node-a", remote = "https://other.test:8006")))
    }

    @Test fun aChosenBundleIsOnlyForItsOwnSystem() {
        assertEquals(windows, hub.bundleFor(null, GuestHelperOs.Windows))
        val chosen = linux.copy(packaged = false)
        hub.choose(chosen)
        assertEquals(chosen, hub.bundleFor("x86_64"))
        assertEquals(windows, hub.bundleFor("x86_64", GuestHelperOs.Windows))
    }

    @Test fun theGatewayCarriesTheMetricsOfThePairedEngines() {
        val metrics = assertNotNull((hub.radioGateway() as EngineMetricCarrier).engineMetrics)
        assertTrue(metrics.links().isEmpty())
        val link = pair(GuestHelperPlace.Node("node-a", remote = server))
        val before = metrics.changes.value
        hub.changed()
        assertEquals(before + 1, metrics.changes.value)
        assertEquals(listOf(link), metrics.links())
    }

    @Test fun theRemovalCommandIsTheOneOfTheGuestsSystem() {
        val vm = GuestHelperPlace.Guest(GuestRef("VM", 100), server)
        assertEquals(listOf(GuestHelperOs.Windows), engineSystems(vm, parseHardware("""{"data":{"ostype":"win11"}}""")))
        assertEquals(listOf(GuestHelperOs.Linux), engineSystems(vm, parseHardware("""{"data":{"ostype":"l26"}}""")))
        assertEquals(GuestHelperOs.entries, engineSystems(vm, null), "nothing says yet which it is")
        assertEquals(listOf(GuestHelperOs.Linux), engineSystems(GuestHelperPlace.Guest(GuestRef("Container", 101), server), null))
        assertEquals(listOf(GuestHelperOs.Linux), engineSystems(GuestHelperPlace.Node("node-a", remote = server), null))
    }
}
