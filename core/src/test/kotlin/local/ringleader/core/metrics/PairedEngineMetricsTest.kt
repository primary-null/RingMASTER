package local.ringleader.core.metrics

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.ringleader.core.AuditCerts
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestDetails
import local.ringleader.core.InventoryGateway
import local.ringleader.core.LiveGuestRadioGateway
import local.ringleader.core.LiveInventoryGateway
import local.ringleader.core.Overview
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperFinder
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperStore
import local.ringleader.core.guesthelper.RoutedGuestRadioGateway
import local.ringleader.core.integrations.MemoryVault
import local.ringleader.core.integrations.Reply
import local.ringleader.core.integrations.ScriptedServer
import local.ringleader.core.integrations.ServiceWire

/** The app's reads over real pairings and a real TLS connection to a fake Engine on this computer. */
class PairedEngineMetricsTest {
    private companion object {
        val store by lazy { AuditCerts.generate("engine-reads") }
        const val TOKEN = "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE"
        const val ROWS = """{"api":1,"metrics":1,"run":"a","now":1700000000000,"cores":2,"oldest":null,"more":false,"series":[],"rows":[]}"""
    }
    private val wire = ServiceWire("RingMASTER/test")
    private val pairings = GuestHelperPairings(GuestHelperStore(null), MemoryVault(), wire)
    private val reads = PairedEngineMetrics(pairings, MutableStateFlow(0))
    private val pin = AuditCerts.pin(AuditCerts.cert(store))

    private fun pair(server: ScriptedServer, id: String = "one", pin: String = this.pin): GuestHelperLink =
        pairings.save(fakeLink(guestPlace(100), id).copy(host = "127.0.0.1", port = server.port, pin = pin), TOKEN.toCharArray()).getOrThrow()

    private fun server(reply: () -> Reply, block: suspend CoroutineScope.(ScriptedServer) -> Unit) =
        ScriptedServer(AuditCerts.serverContext(store)) { reply() }.use { runBlocking { block(it) } }

    private suspend fun failure(link: GuestHelperLink) = assertFailsWith<GuestHelperException> { reads.metrics(link, 0, 60) }

    @Test fun aRefusedTokenIsSentOnceAndNotAgainUntilPairedAnew() {
        var reply = Reply.json(401, """{"error":"token"}""")
        server({ reply }) { server ->
            val link = pair(server)
            repeat(5) { assertEquals(GuestHelperFailure.WrongToken, failure(link).failure) }
            assertFailsWith<GuestHelperException> { reads.identify(link) }
            assertEquals(1, server.received.size, "five wrong tokens lock this computer out")
            assertFalse("AAAAA" in failure(link).toString())
            // Another pairing of the same guest has another token.
            reply = Reply.json(200, ROWS)
            assertEquals(2, reads.metrics(pair(server, "two"), 0, 60).cores)
        }
    }

    @Test fun aCheckThePersonStartedOpensTheWayAgain() {
        var reply = Reply.json(429, """{"error":"locked"}""", "Retry-After: 900\r\n")
        server({ reply }) { server ->
            val link = pair(server)
            repeat(2) { assertEquals(GuestHelperFailure.LockedOut, failure(link).failure) }
            assertEquals(1, server.received.size)
            reply = Reply.json(200, ROWS)
            assertEquals(GuestHelperFailure.LockedOut, failure(link).failure)
            pairings.seen(link.id, identity(), Instant.ofEpochSecond(5)).getOrThrow()
            assertEquals(2, reads.metrics(link, 0, 60).cores)
        }
    }

    private fun identity() = local.ringleader.core.guesthelper.GuestHelperIdentity("0.3.0", 1, "0".repeat(64), "h", "", "", "", "vm", "", "x86_64", 1, false,
        local.ringleader.core.guesthelper.GuestHelperSees(0, 0, false, false, false, false, false), 0, 0)

    @Test fun anotherCertificateGetsNoTokenAndIsNotTriedAgain() = server({ Reply.json(200, ROWS) }) { server ->
        val link = pair(server, pin = "cd".repeat(32))
        repeat(3) { assertEquals(GuestHelperFailure.CertificateChanged, failure(link).failure) }
        assertEquals(1, server.connections.get())
        assertTrue(server.received.isEmpty(), "no request, so no token, reached it")
    }

    @Test fun otherFailuresMayBeTriedAgain() {
        var reply = Reply.json(503, "{}")
        server({ reply }) { server ->
            val link = pair(server)
            assertEquals(GuestHelperFailure.Refused, failure(link).failure)
            reply = Reply.json(200, ROWS)
            assertEquals(2, reads.metrics(link, 0, 60).cores)
        }
    }

    @Test fun theConnectionEndsWithTheOneWhoAsked() = server({ Reply.Hang }) { server ->
        val link = pair(server)
        val asking = async { reads.metrics(link, 0, 60) }
        withTimeout(5000) { while (server.received.isEmpty()) delay(10) }
        withTimeout(3000) { asking.cancelAndJoin() }
    }

    @Test fun onlyPairingsWithATokenOnGuestsAndNodesAreListed() {
        val saved = pairings.save(fakeLink(GuestHelperPlace.Node("node-a", remote = FAKE_SERVER), "node"), TOKEN.toCharArray()).getOrThrow()
        assertEquals(listOf("node"), reads.links().map { it.id })
        // A token that was kept only for an earlier run is gone in this one.
        val file = java.nio.file.Files.createTempDirectory("engine-links").resolve("guest-helpers.json")
        GuestHelperStore(file).save(listOf(saved.copy(tokenInSafe = false)))
        assertTrue(PairedEngineMetrics(GuestHelperPairings(GuestHelperStore(file), MemoryVault(), wire), MutableStateFlow(0)).links().isEmpty())
        file.parent.toFile().deleteRecursively()
    }

    @Test fun aWorkspaceOverMadeUpDataGetsNoEngines() {
        val made = object : InventoryGateway {
            override suspend fun overview(connection: Connection) = Overview(1, emptyList())
            override suspend fun details(connection: Connection, guest: Guest): GuestDetails = error("Not used")
        }
        val agent = LiveGuestRadioGateway()
        val carrier = RoutedGuestRadioGateway(agent, agent, GuestHelperFinder { null }, reads)
        assertNull(engineReadsFor(made, carrier))
        assertSame(reads, engineReadsFor(LiveInventoryGateway(), carrier))
        assertNull(engineReadsFor(LiveInventoryGateway(), agent))
    }

    @Test fun aPairingBelongsToItsOwnServerAndCluster() {
        assertNull(engineTarget(guestPlace(100), null))
        assertNull(engineTarget(guestPlace(100), "https://other.test:8006"))
        assertNull(engineTarget(guestPlace(100, server = ""), FAKE_SERVER), "one without a server is nobody's")
        assertNull(engineTarget(GuestHelperPlace.Wsl("Lab"), FAKE_SERVER))
        val guest = Guest(FAKE_SERVER, 100, "alpha", "node-a", "VM", "running")
        assertEquals(MetricTarget.Guest(guest.resource), engineTarget(guestPlace(100), FAKE_SERVER))
        assertEquals(MetricTarget.Node("node-a", "east"), engineTarget(GuestHelperPlace.Node("node-a", "east", FAKE_SERVER), FAKE_SERVER))
    }
}
