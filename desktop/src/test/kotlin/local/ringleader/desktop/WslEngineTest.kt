package local.ringleader.desktop

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.BtSource
import local.ringleader.core.Guest
import local.ringleader.core.SecretVault
import local.ringleader.core.VaultStatus
import local.ringleader.core.WorkspaceState
import local.ringleader.core.guesthelper.GUEST_HELPER_API
import local.ringleader.core.guesthelper.GUEST_HELPER_VERSION
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperScripts
import local.ringleader.core.guesthelper.GuestHelperStore
import local.ringleader.core.integrations.GuestRef
import local.ringleader.core.integrations.ServiceWire
import local.ringleader.core.parseGuestRadioProbe
import kotlin.test.*

internal class WslTestVault : SecretVault {
    override val name: String = "Test Credential Manager"
    val stored = LinkedHashMap<String, String>()
    override fun status(): VaultStatus = VaultStatus.Available
    override fun store(key: String, secretKind: String, label: String, secret: CharArray) {
        stored[key] = secret.concatToString()
    }
    override fun read(key: String): CharArray? = stored[key]?.toCharArray()
    override fun forget(key: String) { stored.remove(key) }
    override fun forgetAll() { stored.clear() }
}

internal class LoopbackFakeEngine(
    tls: WslTestTls = WslTestTls.primary,
    val expectedToken: String = CANONICAL_TOKEN,
    var whoamiJson: () -> String = { defaultIdentityJson() },
    var radiosOutput: () -> String = { NO_RADIO_PROBE_OUTPUT },
    var product: String = "ringmaster-engine",
) : AutoCloseable {
    private val server: HttpsServer = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        httpsConfigurator = HttpsConfigurator(tls.sslContext)
        createContext("/v1/ping") { ex ->
            val body = """{"product":"$product","api":$GUEST_HELPER_API}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        createContext("/v1/whoami") { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != "Bearer $expectedToken") {
                val err = """{"error":"token"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val body = whoamiJson().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        createContext("/v1/radios") { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != "Bearer $expectedToken") {
                val err = """{"error":"token"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val body = runJson("probe", radiosOutput()).toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        start()
    }

    val port: Int get() = server.address.port
    val pin: String = tls.pin

    override fun close() = server.stop(0)

    companion object {
        const val DISPLAY_TOKEN = "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE"
        const val CANONICAL_TOKEN = "AAAAABBBBBCCCCCDDDDDEEEEE"

        val NO_RADIO_PROBE_OUTPUT = listOf(
            "RINGMASTER-RADIO 1 probe b4d491806f66f8be",
            "b4d491806f66f8be\ttools",
            "b4d491806f66f8be\tuid\t999",
            "b4d491806f66f8be\tdone",
        ).joinToString("\n", postfix = "\n")

        val ATTACHED_RADIOS_PROBE_OUTPUT = listOf(
            "RINGMASTER-RADIO 1 probe 0a1b",
            "0a1b\ttools\tbluetoothctl\tiw",
            "0a1b\tbt\tid=hci0\tdriver=btusb\tbus=usb",
            "0a1b\twifi\tid=wlan0\tphy=phy0\tmac=02:00:00:00:00:31\toperstate=up\tcarrier=1\tdriver=mt7921u",
            "0a1b\tbegin\thciconfig",
            "hci0:\tType: Primary  Bus: USB",
            "\tBD Address: 00:1A:7D:DA:71:13  ACL MTU: 310:10  SCO MTU: 64:8",
            "\tDOWN",
            "0a1b\tend\thciconfig",
            "0a1b\tdone",
        ).joinToString("\n", postfix = "\n")

        fun defaultIdentityJson(
            version: String = GUEST_HELPER_VERSION,
            host: String = "wsl-ubuntu",
            osName: String = "Ubuntu 24.04.1 LTS",
            arch: String = "x86_64",
        ): String =
            """{"product":"ringmaster-engine","version":"$version","api":$GUEST_HELPER_API,""" +
                """"probe_sha256":"${GuestHelperScripts.probeSha256}","host":"$host","os_id":"ubuntu",""" +
                """"os_version":"24.04","os_name":"$osName","kind":"container","kind_detail":"wsl","arch":"$arch",""" +
                """"uid":999,"root":false,"sees":{"bluetooth_controllers":1,"wireless_interfaces":1,"system_bus":true,""" +
                """"rfkill":true,"bluetoothctl":true,"iw":true,"nmcli":false},"started":1700000000,"now":1700000100}"""

        fun runJson(mode: String, output: String): String =
            """{"api":1,"mode":"$mode","seconds":0,"exit":0,"timed_out":false,"truncated":false,"ms":12,""" +
                """"probe_sha256":"${GuestHelperScripts.probeSha256}","output":${JsonPrimitive(output)}}"""
    }
}

internal class WslTestTls private constructor(val sslContext: SSLContext, val pin: String) {
    companion object {
        val primary: WslTestTls by lazy { generate("wsl-primary") }
        val secondary: WslTestTls by lazy { generate("wsl-secondary") }

        private fun generate(alias: String): WslTestTls {
            val dir = Files.createTempDirectory("wsl-engine-tls")
            val p12 = dir.resolve("$alias.p12")
            val password = "fixture-only".toCharArray()
            try {
                val exe = if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool"
                val keytool = Path.of(System.getProperty("java.home"), "bin", exe)
                val proc = ProcessBuilder(
                    keytool.toString(), "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
                    "-validity", "1", "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12",
                    "-keystore", p12.toString(), "-storepass", String(password), "-keypass", String(password), "-noprompt",
                ).redirectErrorStream(true).start()
                proc.inputStream.readAllBytes()
                check(proc.waitFor() == 0) { "keytool failed for $alias" }
                val ks = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(p12).use { load(it, password) } }
                val cert = ks.getCertificate(alias)
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                val fingerprint = digest.joinToString("") { "%02x".format(it) }
                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
                val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
                return WslTestTls(ctx, fingerprint)
            } finally {
                Files.deleteIfExists(p12)
                Files.deleteIfExists(dir)
            }
        }
    }
}

class WslEngineTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wire = ServiceWire("RingMASTER/0.0.0-wsl-test")

    @AfterTest fun tearDown() { scope.cancel() }

    @Test fun placeLabelsAndTargetLocationsNeverAssumeWslIsAVm() {
        val wsl = GuestHelperPlace.Wsl("Ubuntu-24.04")
        assertEquals("WSL Ubuntu-24.04", enginePlaceLabel(wsl))
        assertEquals("in WSL (Ubuntu-24.04)", enginePlaceTargetWhere(wsl))
        assertEquals("Node pve-a", enginePlaceLabel(GuestHelperPlace.Node("pve-a")))
        assertEquals("on the node", enginePlaceTargetWhere(GuestHelperPlace.Node("pve-a")))
        assertEquals("VM 100", enginePlaceLabel(GuestHelperPlace.Guest(GuestRef("VM", 100))))
        assertEquals("in the guest", enginePlaceTargetWhere(GuestHelperPlace.Guest(GuestRef("VM", 100))))
        val vmInInventory = Guest("https://192.0.2.1:8006", 100, "vm", "pve-a", "VM", "running")
        val overview = local.ringleader.core.Overview(1, listOf(vmInInventory))
        assertNull(inventoryGuest(WorkspaceState(overview = overview), wsl))
    }

    @Test fun windowsDesktopGateExcludesLinuxAndBrowserMode() {
        assertTrue(isWindowsDesktop(AppHost(web = false), "Windows 11"))
        assertFalse(isWindowsDesktop(AppHost(web = true), "Windows 11"))
        assertFalse(isWindowsDesktop(AppHost(web = false), "Linux"))
        assertNotNull(defaultWslDiscovery(AppHost(web = false), "Windows 11"))
        assertNull(defaultWslDiscovery(AppHost(web = true), "Windows 11"))
        assertNull(defaultWslDiscovery(AppHost(web = false), "Linux"))
        assertEquals("x86_64", wslHostArch("amd64"))
        assertEquals("aarch64", wslHostArch("aarch64"))
        assertEquals("aarch64", wslHostArch("ARM64"))
        assertNull(wslHostArch("riscv64"))
    }

    @Test fun manualInstallCommandAlwaysConfiguresLoopbackListener() {
        assertEquals("sh install.sh --listen loopback", wslInstallCommand("8696"))
        assertEquals("sh install.sh --listen loopback", wslInstallCommand(""))
        assertEquals("sh install.sh --listen loopback --port 9443", wslInstallCommand(" 9443 "))
        val file = java.nio.file.Path.of("ringmaster-engine-0.2.0-linux-x86_64.tar.gz")
        val command = wslInstallCommand("9443", GuestHelperBundle("x86_64", "0.2.0", file, "a".repeat(64), true))
        assertTrue("wslpath -u '${file.toAbsolutePath()}'" in command, command)
        assertTrue("sha256sum -c -" in command && "/install.sh --listen loopback --port 9443" in command, command)
        assertEquals("wsl -d \"Ubuntu-24.04\" -u root", wslRootShellCommand(" Ubuntu-24.04 "))
        assertNull(wslRootShellCommand("a\" & calc"))
    }

    @Test fun wslListParserHandlesUtf16LeBomlessUtf8AndFiltersWsl1AndDockerData() {
        val listing = listOf(
            "  NAME                   STATE           VERSION",
            "* Ubuntu-24.04           Running         2",
            "  Custom Lab Distro      Stopped         2",
            "  Legacy-Ubuntu          Stopped         1",
            "  docker-desktop         Running         2",
            "  docker-desktop-data    Stopped         2",
        ).joinToString("\r\n")
        val utf16NoBom = listing.toByteArray(Charsets.UTF_16LE)
        val parsed = assertIs<WslDetection.Ready>(parseWslListVerbose(utf16NoBom, 0))
        assertEquals(listOf("Ubuntu-24.04", "Custom Lab Distro", "docker-desktop", "Legacy-Ubuntu"), parsed.distros.map { it.name })
        assertEquals(listOf("Ubuntu-24.04", "Custom Lab Distro", "docker-desktop"), parsed.wsl2.map { it.name })
        assertTrue(parsed.wsl2.first().isDefault)
        assertTrue(parsed.wsl2.first().isRunning)
        assertTrue(parsed.wsl2[1].isStopped)

        val utf8Empty = "Windows Subsystem for Linux has no installed distributions.".toByteArray(Charsets.UTF_8)
        assertEquals(emptyList(), assertIs<WslDetection.Ready>(parseWslListVerbose(utf8Empty, 1)).distros)

        val oversized = ByteArray(WSL_MAX_OUTPUT_BYTES + 1)
        assertIs<WslDetection.Unavailable>(parseWslListVerbose(oversized, 0))
        assertIs<WslDetection.Unavailable>(parseWslListVerbose("Access denied".toByteArray(), 1))
    }

    @Test fun manualPairingStoresOnlyInSeparateWslStoreAndLeavesProxmoxStoreUntouched() = runBlocking {
        val dir = Files.createTempDirectory("wsl-separate-store")
        val guestFile = dir.resolve("guest-helpers.json")
        val wslFile = dir.resolve("wsl-engines.json")
        val vault = WslTestVault()
        val hub = EngineHub(
            pairings = GuestHelperPairings(GuestHelperStore(guestFile), vault, wire),
            wire = wire,
            packaged = { emptyList() },
            wslPairings = GuestHelperPairings(GuestHelperStore(wslFile, wsl = true), vault, wire),
        )
        val discovery = WslDiscovery {
            WslDetection.Ready(listOf(WslDistro("Ubuntu-24.04", "Running", 2, true), WslDistro("Debian", "Running", 2)))
        }
        try {
            LoopbackFakeEngine().use { engine ->
                val setup = WslEngineSetup(hub, discovery, scope)
                setup.refreshDistributions()
                withTimeout(5_000) { while (setup.detection == null || setup.distribution.isBlank()) delay(10) }
                assertEquals("Ubuntu-24.04", setup.distribution)
                setup.port = engine.port.toString()

                setup.readCertificate()
                val fpStep = withTimeout(5_000) {
                    while (setup.step !is WslEngineStep.Fingerprint) delay(10)
                    setup.step as WslEngineStep.Fingerprint
                }
                assertEquals(WSL_ENGINE_HOST, fpStep.seen.host)
                assertEquals(engine.port, fpStep.seen.port)
                assertEquals(engine.pin, fpStep.seen.fingerprint)

                // Rejecting the fingerprint trusts and stores nothing.
                setup.answer(fpStep, matches = false)
                assertIs<WslEngineStep.Configure>(setup.step)
                assertTrue(hub.wslPairings.list().isEmpty())

                // Read again, confirm, and pair with the token.
                setup.readCertificate()
                val confirmedFp = withTimeout(5_000) {
                    while (setup.step !is WslEngineStep.Fingerprint) delay(10)
                    setup.step as WslEngineStep.Fingerprint
                }
                setup.answer(confirmedFp, matches = true)
                val tokenStep = assertIs<WslEngineStep.Token>(setup.step)
                val typedToken = LoopbackFakeEngine.DISPLAY_TOKEN.toCharArray()
                setup.pair(tokenStep, typedToken)
                val done = withTimeout(5_000) {
                    while (setup.step !is WslEngineStep.Done) delay(10)
                    setup.step as WslEngineStep.Done
                }
                assertTrue(typedToken.all { it == Char(0) }, "submitted token buffer is wiped")
                assertEquals(GuestHelperPlace.Wsl("Ubuntu-24.04"), done.link.place)
                assertEquals(WSL_ENGINE_HOST, done.link.host)
                assertEquals(engine.port, done.link.port)
                assertTrue(Files.exists(wslFile), "wsl-engines.json written")
                assertFalse(Files.exists(guestFile), "guest-helpers.json untouched")
                assertEquals(emptyList(), hub.pairings.list())
                assertEquals(listOf(done.link), GuestHelperStore(wslFile, wsl = true).load())
                assertEquals(LoopbackFakeEngine.DISPLAY_TOKEN, vault.stored["guesthelper:${done.link.id}"])

                // Selecting and pairing another WSL 2 distribution replaces the previous WSL target and forgets its vault token.
                val firstId = done.link.id
                val secondSetup = WslEngineSetup(hub, discovery, scope, initialDistribution = "Debian", initialPort = engine.port)
                secondSetup.readCertificate()
                val secondFp = withTimeout(5_000) {
                    while (secondSetup.step !is WslEngineStep.Fingerprint) delay(10)
                    secondSetup.step as WslEngineStep.Fingerprint
                }
                secondSetup.answer(secondFp, matches = true)
                secondSetup.pair(assertIs<WslEngineStep.Token>(secondSetup.step), LoopbackFakeEngine.DISPLAY_TOKEN.toCharArray())
                val secondDone = withTimeout(5_000) {
                    while (secondSetup.step !is WslEngineStep.Done) delay(10)
                    secondSetup.step as WslEngineStep.Done
                }
                assertNull(vault.stored["guesthelper:$firstId"], "replaced WSL pairing token removed from vault")
                assertEquals(listOf(GuestHelperPlace.Wsl("Debian")), hub.wslPairings.list().map { it.place })
                assertEquals(LoopbackFakeEngine.DISPLAY_TOKEN, vault.stored["guesthelper:${secondDone.link.id}"])
                secondSetup.close()
                setup.close()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun wsl1DistributionIsRefusedBeforeNetworkProbe() = runBlocking {
        val vault = WslTestVault()
        val hub = EngineHub(GuestHelperPairings(GuestHelperStore(null), vault, wire), wire, { emptyList() })
        val discovery = WslDiscovery { WslDetection.Ready(listOf(WslDistro("Legacy", "Running", 1, true))) }
        val setup = WslEngineSetup(hub, discovery, scope, initialDistribution = "Legacy")
        setup.refreshDistributions()
        withTimeout(5_000) { while (setup.detection == null || setup.distribution.isBlank()) delay(10) }
        setup.readCertificate()
        assertTrue(setup.error.orEmpty().contains("WSL 2"), setup.error)
        assertIs<WslEngineStep.Configure>(setup.step)
        setup.close()
    }

    @Test fun actionableFailuresCoverStoppedDistroUnreachableOccupiedPortAndMismatchedCertificate() {
        val stopped = WslDistro("Ubuntu-24.04", "Stopped", 2)
        val running = WslDistro("Ubuntu-24.04", "Running", 2)

        val stoppedMsg = wslFailureSentence(
            GuestHelperException(GuestHelperFailure.NotTls, "No TLS"), "Ubuntu-24.04", stopped, 8696,
        )
        assertTrue("stopped" in stoppedMsg && "listen=loopback" in stoppedMsg, stoppedMsg)

        val unreachablePort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val vault = WslTestVault()
        val wslPairings = GuestHelperPairings(GuestHelperStore(null, wsl = true), vault, wire)
        val link = GuestHelperLink(
            "wsl-1", GuestHelperPlace.Wsl("Ubuntu-24.04"), "127.0.0.1", unreachablePort,
            WslTestTls.primary.pin, GUEST_HELPER_VERSION, "wsl-ubuntu", Instant.EPOCH, null,
        )
        wslPairings.save(link, LoopbackFakeEngine.DISPLAY_TOKEN.toCharArray()).getOrThrow()
        val unreachable = assertFailsWith<GuestHelperException> { wslPairings.client(link).whoami() }
        val unreachableMsg = wslFailureSentence(unreachable, "Ubuntu-24.04", running, unreachablePort)
        assertTrue("Nothing answered on 127.0.0.1:$unreachablePort" in unreachableMsg && "listen=loopback" in unreachableMsg, unreachableMsg)

        // Plain HTTP occupying the port.
        val plain = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { ex -> ex.sendResponseHeaders(200, 2); ex.responseBody.use { it.write("ok".toByteArray()) } }
            start()
        }
        try {
            val plainErr = assertFailsWith<GuestHelperException> {
                EngineHub(GuestHelperPairings(GuestHelperStore(null), vault, wire), wire, { emptyList() })
                    .pairing.readCertificate("127.0.0.1", plain.address.port)
            }
            assertEquals(GuestHelperFailure.NotTls, plainErr.failure)
            assertTrue("plain-HTTP" in wslFailureSentence(plainErr, "Ubuntu-24.04", running, plain.address.port))
        } finally {
            plain.stop(0)
        }

        // Foreign TLS service occupying the port.
        LoopbackFakeEngine(product = "another-daemon").use { foreign ->
            val occupied = assertFailsWith<GuestHelperException> {
                EngineHub(GuestHelperPairings(GuestHelperStore(null), vault, wire), wire, { emptyList() })
                    .pairing.readCertificate("127.0.0.1", foreign.port)
            }
            assertEquals(GuestHelperFailure.NotAnEngine, occupied.failure)
            assertTrue("occupied by another service" in wslFailureSentence(occupied, "Ubuntu-24.04", running, foreign.port))
        }

        // Mismatched certificate on a saved WSL pairing.
        LoopbackFakeEngine(tls = WslTestTls.secondary).use { replaced ->
            val pinnedToOld = link.copy(port = replaced.port)
            wslPairings.save(pinnedToOld, LoopbackFakeEngine.DISPLAY_TOKEN.toCharArray()).getOrThrow()
            val mismatch = assertFailsWith<GuestHelperException> { wslPairings.client(pinnedToOld).whoami() }
            assertEquals(GuestHelperFailure.CertificateChanged, mismatch.failure)
            val msg = wslFailureSentence(mismatch, "Ubuntu-24.04", running, replaced.port)
            assertTrue("does not match" in msg && "re-pair" in msg, msg)
        }
    }

    @Test fun wslRadioInventoryFormatsEmptyAndAttachedRadiosWithoutVmWording() {
        val emptyProbe = parseGuestRadioProbe(
            LoopbackFakeEngine.NO_RADIO_PROBE_OUTPUT, BtSource("wsl:Ubuntu-24.04", "WSL Ubuntu-24.04"), Instant.EPOCH,
        )
        val emptyView = wslProbeView(emptyProbe)
        assertTrue(emptyView.bluetooth.isEmpty() && emptyView.wifi.isEmpty())
        assertNull(emptyView.note, "core GUEST_RADIO_NONE ('This VM...') is suppressed in favour of WSL_NO_RADIOS")
        assertFalse("VM" in WSL_NO_RADIOS)

        val populatedProbe = parseGuestRadioProbe(
            LoopbackFakeEngine.ATTACHED_RADIOS_PROBE_OUTPUT, BtSource("wsl:Ubuntu-24.04", "WSL Ubuntu-24.04"), Instant.EPOCH,
        )
        val populatedView = wslProbeView(populatedProbe)
        assertEquals(1, populatedView.bluetooth.size)
        assertEquals("Bluetooth is turned off in WSL.", populatedView.bluetooth.single().stateWhy)
        assertFalse("guest" in populatedView.bluetooth.single().stateWhy)
        assertEquals(1, populatedView.wifi.size)
        assertEquals(RadioState.Active, populatedView.wifi.single().state)
    }
}
