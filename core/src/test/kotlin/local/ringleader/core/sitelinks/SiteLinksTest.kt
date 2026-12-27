package local.ringleader.core.sitelinks

import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*
import local.ringleader.core.*
import local.ringleader.core.integrations.*

class SiteLinksTest {
    private val at = Instant.parse("2026-12-15T00:00:00Z")
    private fun read(table: Table, body: String) = table.parse(routerRows(body), at).links.single()

    @Test fun healthMatchesEvidenceAndExpiresEvenWithoutAnotherPoll() {
        val up = Link("probe", "router", Signal.ProbeUp)
        fun state(row: Link) = health(row, at, at).state
        assertEquals(Health.Good, state(up))
        assertEquals(Health.Poor, state(up.copy(lossPercent = 5.0)))
        assertEquals(Health.Poor, state(up.copy(delayMs = 200.0)))
        assertEquals(Health.Down, state(up.copy(signal = Signal.ProbeDown)))
        assertEquals(Health.Unknown, state(up.copy(signal = Signal.Selected)))
        assertEquals(Health.Unknown, state(up.copy(signal = Signal.Idle)))
        assertEquals(Health.Unknown, state(up.copy(signal = Signal.Handshake, handshake = at.minusSeconds(181))))
        assertEquals(Health.Good, state(up.copy(signal = Signal.Handshake, handshake = at.minusSeconds(180))))
        assertEquals(Health.Stale, health(up, at, at.plusSeconds(60)).state)
        assertEquals(Health.Stale, health(up, at, at, failed = true).state)
        Signal.entries.forEach { assertTrue(health(up.copy(signal = it), at, at).reason.isNotBlank()) }
    }

    @Test fun tailscaleDistinguishesHomeRegionFromRelayAndMissingOnlineFromOffline() {
        val json = """{"BackendState":"Running","Peer":{
            "a":{"ID":"a","HostName":"site","Online":true,"Active":true,"Relay":"dfw","PrimaryRoutes":["192.0.2.0/24"]},
            "b":{"ID":"b","HostName":"idle","Online":true,"Active":false,"Relay":"dfw"},
            "c":{"ID":"c","HostName":"unknown","Relay":"dfw"},
            "d":{"ID":"d","HostName":"direct","Online":true,"Active":true,"CurAddr":"192.0.2.3:41641","LastHandshake":"2026-12-14T23:59:00Z"},
            "e":{"ID":"e","HostName":"unreported-activity","Online":true},
            "f":{"ID":"f","HostName":"offline","Online":false,"Active":false}
        }}"""
        val links = tailnetReport(parseTailscaleStatus(json), tailnetDocument(json), at).links.associateBy { it.name }
        assertContains(links.getValue("site").path, "DERP dfw")
        assertContains(links.getValue("site").detail.orEmpty(), "192.0.2.0/24")
        assertFalse("dfw" in links.getValue("idle").path)
        assertEquals(Health.OnlineIdle, health(links.getValue("idle"), at, at).state)
        assertEquals(Health.Stale, health(links.getValue("idle"), at, at.plusSeconds(60)).state)
        assertEquals(Signal.Missing, links.getValue("unknown").signal)
        assertEquals(Signal.Missing, links.getValue("unreported-activity").signal)
        assertEquals(Signal.PeerOffline, links.getValue("offline").signal)
        assertEquals(at.minusSeconds(60), links.getValue("direct").handshake)
        assertContains(links.getValue("direct").path, "direct")
    }

    @Test fun routerStatisticsHaveUnitsAndNeverUseThresholds() {
        val probe = read(Table.Probes, """[{"host":"192.0.2.1","status":"up","rtt-avg":"12ms500us","loss-percent":"2.5%"}]""")
        assertEquals(12.5, probe.delayMs)
        assertEquals(2.5, probe.lossPercent)
        val invalid = read(Table.Probes, """[{"host":"192.0.2.2","rtt-avg":"123","loss-percent":"101","thr-avg":"1ms","status":"yes"}]""")
        assertNull(invalid.delayMs)
        assertNull(invalid.lossPercent)
        assertEquals(Signal.Missing, invalid.signal)
        val peer = read(Table.Peers, """[{"name":"east","interface":"wg0","last-handshake":"1m10s","private-key":"discard-me"}]""")
        assertEquals(at.minusSeconds(70), peer.handshake)
        assertFalse("discard-me" in peer.toString())
        assertNull(durationMs("12msBad"))
        assertNull(durationMs("1s1s"))
        assertNull(durationMs("-2ms"))
        assertEquals(Signal.Missing, read(Table.Ports, """[{"name":"ether1","running":[]}]""").signal)
        assertFails { read(Table.Ports, """[{"name":"ether1","running":true,"running":false}]""") }
        assertFails { read(Table.Ports, """[{"name":"a\nb"}]""") }
        assertFails { routerRows("""{"error":403}""") }
        assertFails { routerRows("[".repeat(1000)) }
    }

    @Test fun selectionChangesArePerTableAndSetAndFailuresRetainAge() {
        fun route(gw: String, state: String) = read(Table.V4, """[{"dst-address":"0.0.0.0/0","routing-table":"main",
            "immediate-gw":"$gw","contribution":"$state","distance":"2"}]""")
        val a = route("192.0.2.1%wan1", "active")
        val b = route("192.0.2.2%wan2", "active")
        val standby = route("192.0.2.3%wan3", "candidate")
        assertEquals(Signal.Candidate, standby.signal)
        assertEquals(2, b.route?.distance)
        fun sample(time: Long, vararg links: Link) = listOf(Report(Table.V4.title, links.toList(), at = at.plusSeconds(time)))
        val first = Snapshot().accept(sample(0, a, b, standby))
        assertNull(first.elections.values.single().previous)
        val second = first.accept(sample(1, b, standby, a))
        assertEquals(first.elections, second.elections)
        val failure = second.accept(listOf(Report(Table.V4.title, problem = Problem.Refused)))
        assertEquals(second.reports.single().at, failure.reports.single().at)
        assertEquals(second.elections, failure.elections)
        val change = failure.accept(sample(2, b, standby)).elections.values.single()
        assertEquals(at.plusSeconds(2), change.observed)
        assertEquals(setOf(a.name, b.name), change.previous)
        assertEquals(setOf(b.name), change.paths)
        assertEquals(emptySet(), first.accept(sample(3)).elections.values.single().paths)
    }

    @Test fun proxmoxChecksReleaseAndUsesOnlySafeNodeAndFabricSegments() = runBlocking {
        val calls = mutableListOf<String>()
        var release = "9.2"
        var fabric = "mesh"
        val adapter = ProxmoxSdn(listOf("node-a", "../bad")) { path ->
            calls.add(path)
            when {
                path == PVE_VERSION_PATH -> """{"data":{"release":"$release"}}"""
                "/fabrics/fabric?" in path -> """{"data":[{"id":"$fabric","protocol":"wireguard"}]}"""
                "/zones?" in path -> """{"data":[{"zone":"z","type":"simple"}]}"""
                "/vnets?" in path -> throw GuestPermissionException()
                path.endsWith("/interfaces") -> """{"data":[{"name":"wg0","state":"up"}]}"""
                else -> """{"data":[{"interface":"wg0","status":"idle","name":"branch","latest-handshake":1781234567}]}"""
            }
        }
        val old = adapter.read()
        assertTrue(old.any { it.problem == Problem.Unsupported })
        assertTrue(old.any { it.problem == Problem.Refused })
        assertFalse(calls.any { it.endsWith("/neighbors") })
        release = "9.3"
        val rows = adapter.read().flatMap { it.links }
        assertTrue("/api2/json/nodes/node-a/sdn/fabrics/mesh/neighbors" in calls)
        assertEquals(Signal.Idle, rows.single { it.name == "branch" }.signal)
        assertEquals(Signal.Running, rows.single { it.name == "wg0" }.signal)
        fabric = "x/../bad"
        assertTrue(adapter.read().any { it.problem == Problem.Invalid })
        assertFalse(calls.any { ".." in it })
    }

    private class Safe : SecretVault {
        var entry: CharArray? = null
        override val name = "Test"
        override fun status() = VaultStatus.Available
        override fun store(profileId: String, login: String, label: String, secret: CharArray) { entry = secret.copyOf() }
        override fun read(profileId: String) = entry?.copyOf()
        override fun forget(profileId: String) { entry = null }
        override fun forgetAll() { entry = null }
    }

    private val address = "https://router.example.test"
    private val cert = ProbedCertificate("a".repeat(64), "b".repeat(64), "test", "test", Instant.EPOCH, Instant.MAX)
    private val trust = ManualTrust(address, observed = cert.fingerprint, certificate = cert)

    @Test fun refusalStopsRequestsBeforeAnySaveAndErrorsNeverReachTheTrace() = runBlocking {
        val vault = Safe()
        val account = RouterAccount(address, "reader", vault)
        val password = "test-password"
        val basic = Base64.getEncoder().encodeToString("reader:$password".toByteArray())
        var calls = 0
        val wire = RouterWire { _, pin, request, _ ->
            calls++
            assertEquals(cert.fingerprint, pin.sha256)
            assertEquals(WireMethod.GET, request.method)
            assertEquals("Basic $basic", request.headers.single().second)
            assertFalse(basic in request.toString())
            throw ServiceWireException(WireFailure.CertificateChanged, password)
        }
        assertFails { RouterAccount("http://router.example.test", "reader", vault) }
        assertFails { account.approved(trust, trust.copy(error = "changed"), password.toCharArray(), true, wire) }
        val expired = trust.copy(certificate = cert.copy(notAfter = Instant.EPOCH))
        assertFails { account.approved(expired, expired, password.toCharArray(), true, wire) }
        assertEquals(0, calls)
        val router = account.approved(trust, trust, password.toCharArray(), true, wire)
        val result = router.use { it.read() }
        assertEquals(1, calls)
        assertTrue(result.all { it.problem == Problem.Certificate })
        assertNull(vault.entry)
        val text = "$account $router $result ${Trace.snapshot()}"
        assertFalse(password in text)
        assertFalse(basic in text)
    }

    @Test fun rememberRequiresSuccessAndSameCertificate() = runBlocking {
        val vault = Safe()
        val account = RouterAccount(address, "reader", vault)
        val wire = RouterWire { _, _, request, _ ->
            assertTrue(".proplist=" in request.path)
            WireAnswer(200, emptyMap(), "[]".toByteArray(), null, null)
        }
        val router = account.approved(trust, trust, "sample".toCharArray(), true, wire)
        assertNull(vault.entry)
        router.use { it.read() }
        assertNotNull(vault.entry)
        account.approved(trust, trust, charArrayOf(), true, wire).close()
        val changed = trust.copy(observed = cert.spki, certificate = cert.copy(fingerprint = cert.spki))
        assertFails { account.approved(changed, changed, charArrayOf(), true, wire) }
        account.forget()
        assertNull(vault.entry)
    }

    @Test fun cancellingTheVisiblePageStopsTheMonitor() = runBlocking {
        val monitor = LinkMonitor { listOf(Report("Peers", problem = Problem.Unavailable)) }
        val job = launch { monitor.watch() }
        withTimeout(5000) { monitor.state.first { it.reports.isNotEmpty() } }
        job.cancelAndJoin()
        assertFalse(job.isActive)
    }
}
