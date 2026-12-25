package local.ringleader.desktop

import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import local.ringleader.core.AdapterHardware
import local.ringleader.core.Guest
import local.ringleader.core.GuestAgentFailure
import local.ringleader.core.GuestInspection
import local.ringleader.core.GuestRadio
import local.ringleader.core.GuestRadioKind
import local.ringleader.core.GuestRefusal
import local.ringleader.core.InspectionSection
import local.ringleader.core.NoVault
import local.ringleader.core.RadioBlock
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperStore
import local.ringleader.core.guesthelper.guestHelperPlace
import local.ringleader.core.integrations.GuestRef
import local.ringleader.core.integrations.ServiceWire
import kotlin.test.*

/** The Engine in the app's screens: the offer on refusals, the state of a guest's radios, and the small helpers. */
class EngineUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wire = ServiceWire("RingMASTER/0.0.0-test")
    private val hub = EngineHub(GuestHelperPairings(GuestHelperStore(null), NoVault("No safe in tests."), wire), wire, { emptyList() })
    private val ct = Guest("https://192.0.2.1:8006", 991, "lab-ct", "node-a", "Container", "running")
    private val stopped = Guest("https://192.0.2.1:8006", 992, "lab-off", "node-a", "VM", "stopped")

    @AfterTest fun stop() { scope.cancel() }

    private fun guests(): LiveGuestRadios {
        val workspace = Workspace(scope)
        return LiveGuestRadios(LiveRadiosFeed(scope, workspace, null), workspace, hub)
    }

    private fun pair(guest: Guest) {
        val link = GuestHelperLink("id-${guest.id}", guestHelperPlace(guest), "192.0.2.7", 8696, "a".repeat(64), "0.1.0", "", Instant.EPOCH, null)
        hub.pairings.save(link, "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE".toCharArray()).getOrThrow()
        hub.changed()
    }

    @Test fun aRefusalTheEngineWouldGetAroundOffersToSetItUp() {
        val radios = guests()
        val note = radios.probeRefusal(ct)!!
        assertEquals(RADIOS_CT_PROBE, note.text)
        assertEquals(ENGINE_SETUP_LABEL, note.action?.label)
        note.action!!.run()
        assertEquals(ct, radios.setup.value, "the action opens the setup for that guest")
        assertNull(guests().setup.value, "another session does not open the dialog")
    }

    @Test fun linkRemainsOwnedDuringPairingAndClosesOnBackOrDispose() = kotlinx.coroutines.runBlocking {
        val file = java.nio.file.Files.createTempFile("engine-link", ".tar.gz")
        val bundle = local.ringleader.core.guesthelper.GuestHelperBundle("x86_64", "0.1.0", file, "a".repeat(64), false)
        val setup = EngineSetup(hub, Workspace(scope), scope, ct, null, "127.0.0.1")
        try {
            suspend fun open(): local.ringleader.core.guesthelper.OneTimeLink {
                setup.openLink(bundle)
                return kotlinx.coroutines.withTimeout(5000) {
                    while (setup.step !is EngineStep.Link) kotlinx.coroutines.delay(10)
                    (setup.step as EngineStep.Link).link
                }
            }
            val first = open()
            setup.toPairing()
            assertEquals(local.ringleader.core.guesthelper.OneTimeLinkState.Waiting, first.status.value)
            setup.back()
            assertEquals(local.ringleader.core.guesthelper.OneTimeLinkState.Expired, first.status.value)
            val second = open()
            setup.toPairing()
            setup.close()
            assertEquals(local.ringleader.core.guesthelper.OneTimeLinkState.Expired, second.status.value)
        } finally {
            setup.close()
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    /** A port on this computer that counts who connects, in the place of an Engine. */
    private class Listener : AutoCloseable {
        private val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val calls = java.util.concurrent.atomic.AtomicInteger()
        private val thread = Thread { runCatching { while (true) server.accept().use { calls.incrementAndGet() } } }.apply { isDaemon = true; start() }
        override fun close() { server.close(); thread.join(5000) }
    }

    private fun printed(port: Int, vararg addresses: String) = local.ringleader.core.guesthelper.GuestHelperInstalled(
        "0.3.0", port, "a".repeat(64), "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE".toCharArray(), addresses.toList())

    private suspend fun EngineSetup.settled() =
        kotlinx.coroutines.withTimeout(20_000) { while (busy || step == EngineStep.Choose) kotlinx.coroutines.delay(10) }

    @Test fun anAddressOnlyTheScreenGaveIsShownAndNothingConnectsBeforeAClick() = kotlinx.coroutines.runBlocking {
        Listener().use { listener ->
            val setup = EngineSetup(hub, Workspace(scope), scope, ct, null, null)
            try {
                setup.pairFrom(printed(listener.port, "127.0.0.1"))
                setup.settled()
                assertEquals(EngineStep.AwaitingPairing, setup.step)
                assertEquals("127.0.0.1", setup.claimed)
                assertEquals(listener.port.toString(), setup.port)
                assertNull(setup.error)
                val said = engineClaimText(setup.claimed!!, setup.port, guest = true)
                assertTrue("127.0.0.1, port ${listener.port}" in said, said)
                // A second result on the screen is no click either.
                setup.pairFrom(printed(listener.port, "127.0.0.1"))
                setup.settled()
                kotlinx.coroutines.delay(200)
                assertEquals(0, listener.calls.get())
                setup.retryPairing()
                setup.settled()
                assertNull(setup.claimed)
                assertTrue(listener.calls.get() > 0, "the click connects")
                assertNotNull(setup.error, "that was no Engine")
            } finally { setup.close() }
        }
    }

    @Test fun anAddressProxmoxGaveNeedsNoClickAndTheScreenCannotChangeIt() = kotlinx.coroutines.runBlocking {
        Listener().use { listener ->
            val setup = EngineSetup(hub, Workspace(scope), scope, ct, null, "127.0.0.1")
            try {
                setup.pairFrom(printed(listener.port, "192.0.2.99"))
                setup.settled()
                assertEquals("127.0.0.1", setup.host)
                assertNull(setup.claimed)
                assertTrue(listener.calls.get() > 0)
            } finally { setup.close() }
        }
    }

    @Test fun browserCannotInvokeHostBundlePicker() {
        var calls = 0
        val browser = object : AppHost(web = true, hostActions = true) {
            override fun pickFile(title: String, extensions: Set<String>): java.nio.file.Path? {
                calls++
                return null
            }
        }
        chooseBundle(hub, browser)
        assertEquals(0, calls)
    }

    @Test fun runtimeDenialOffersSetupInTheSameLiveSession() = kotlinx.coroutines.runBlocking {
        val workspace = local.ringleader.core.sampleWorkspace(scope)
        try {
            workspace.state.first { it.overview != null }
            val guest = workspace.state.value.overview!!.guests.first { it.kind == "VM" && it.status == "running" }
            val config = local.ringleader.core.parseHardware("""{"data":{"agent":"1","ostype":"l26"}}""")
            val radios = LiveGuestRadios(LiveRadiosFeed(scope, workspace, null), workspace, hub)
            radios.view(guest, config, RadiosBoard())
            assertFailsWith<GuestAgentFailure> {
                workspace.guestAgentAvailability.observe(guest) { throw GuestAgentFailure(GuestRefusal.NoPermission) }
            }
            val note = radios.probeRefusal(guest)!!
            assertEquals(ENGINE_SETUP_LABEL, note.action!!.label)
            note.action!!.run()
            assertEquals(guest, radios.setup.value)
        } finally { workspace.close() }
    }

    @Test fun aRefusalItCannotHelpWithOffersNothing() {
        val note = guests().probeRefusal(stopped)!!
        assertEquals(GuestRefusal.NotRunning.sentence, note.text)
        assertNull(note.action)
    }

    @Test fun onceAnEngineIsPairedTheButtonsSimplyWork() {
        pair(ct)
        val radios = guests()
        assertNull(radios.probeRefusal(ct))
        assertTrue(radios.view(ct, null, RadiosBoard()).throughEngine)
        assertNull(radios.view(ct, null, RadiosBoard()).probeRefusal)
    }

    @Test fun aGuestsRadiosHaveTheirStateByTheSharedRule() {
        val bt = GuestRadio(GuestRadioKind.Bluetooth, "hci0", "", powered = true, block = RadioBlock.None)
        assertEquals(RadioState.Neutral to "On and ready.", guestRadioNow(bt))
        assertEquals(RadioState.Inactive to "Bluetooth is turned off in the guest.", guestRadioNow(bt.copy(powered = false)))
        assertEquals(RadioState.Disabled, guestRadioNow(bt.copy(block = RadioBlock.Software)).first)
        assertEquals("The system did not say whether it is on.", guestRadioNow(bt.copy(powered = null)).second)
        val wifi = GuestRadio(GuestRadioKind.WiFi, "wlan0", "", powered = true, block = RadioBlock.None, connected = true,
            hardware = AdapterHardware(driver = "iwlwifi"))
        assertEquals(RadioState.Active to "Connected.", guestRadioNow(wifi))
        assertEquals(RadioState.Neutral, guestRadioNow(wifi.copy(hasInterface = false)).first)
    }

    @Test fun aPlaceReadsAsTheUserKnowsIt() {
        assertEquals("VM 112 on 192.0.2.1:8006", enginePlaceLabel(GuestHelperPlace.Guest(GuestRef("VM", 112), "https://192.0.2.1:8006")))
        assertEquals("Container 991", enginePlaceLabel(GuestHelperPlace.Guest(GuestRef("Container", 991))))
        assertEquals("Node pve-a", enginePlaceLabel(GuestHelperPlace.Node("pve-a")))
    }

    @Test fun theGuestsAddressIsTakenBareFromTheInventory() {
        val shown = listOf("fd00::7/64", "192.0.2.7/24 (Tailscale)")
        val inspection = GuestInspection(ct.resource, "node-a", "hour", InspectionSection(), InspectionSection(), InspectionSection(),
            InspectionSection(), InspectionSection(shown))
        assertEquals("192.0.2.7", guestAddress(WorkspaceState(inspection = inspection), ct))
        assertNull(guestAddress(WorkspaceState(), ct))
        val turned = inspection.copy(addresses = InspectionSection(listOf("::ffff:127.0.0.1/96", "fd00::5/64")))
        assertEquals("fd00::5", guestAddress(WorkspaceState(inspection = turned), ct), "an address of this computer is not the guest's")
    }

    @Test fun everyFailureBecomesASentence() {
        assertEquals(GuestRefusal.NoPermission.sentence, setupFailure(GuestAgentFailure(GuestRefusal.NoPermission)))
        assertEquals("Busy.", setupFailure(GuestHelperException(GuestHelperFailure.Busy, "Busy.")))
        assertEquals("The setup step failed.", setupFailure(IllegalStateException()))
    }

    @Test fun theUserAgentVersionKeepsOnlyWhatTheWireAllows() {
        assertEquals("0.26.0", GuestEngine.userAgentVersion("0.26.0"))
        assertEquals("0.26.0dev", GuestEngine.userAgentVersion("0.26.0 (dev)"))
        assertEquals("0", GuestEngine.userAgentVersion("  "))
    }
}
