package local.ringleader.core.linked

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.FleetRemote
import local.ringleader.core.Guest
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PdmRemoteRecord
import local.ringleader.core.RecordedMember
import local.ringleader.core.WatchScope
import local.ringleader.core.WorkspaceState
import local.ringleader.core.parsePdmRemotes

class LinkedServersTest {
    private val now = Instant.parse("2026-12-26T12:00:00Z")
    private val pinA = "aa".repeat(32); private val pinB = "bb".repeat(32); private val pinC = "cc".repeat(32)
    private val east = "https://192.0.2.10:8006"; private val west = "https://192.0.2.20:8006"; private val pdm = "https://pdm.example.test:8443"

    private fun remote(scope: String, origin: String, pin: String?, stale: Boolean = false) =
        FleetRemote(scope, "pve", stale, endpoints = listOf(RemoteEndpoint(origin, pin)))
    private val remotes = listOf(remote("east", east, pinA), remote("west", west, pinB), remote("archive", "https://192.0.2.30:8006", pinC))
    private fun guest(origin: String, id: Int, name: String, scope: String = "") = Guest(origin, id, name, "pve", "VM", "running", scope = scope)

    private fun manager(id: Long = 1, list: List<FleetRemote> = remotes, stale: Boolean = false) = SessionView(id, WorkspaceState(
        connected = true, address = pdm, kind = PDM_KIND, stale = stale, updatedAt = now, overview = Overview(3, listOf(
            guest(pdm, 100, "dns", "east"), guest(pdm, 100, "web", "west"), guest(pdm, 101, "db", "west"), guest(pdm, 100, "films", "archive")), list)))

    private fun direct(id: Long, origin: String, pin: String?, guests: List<Guest>, stale: Boolean = false, age: Long = 60) = SessionView(id, WorkspaceState(
        connected = true, address = origin, stale = stale, updatedAt = now.minusSeconds(age),
        watchIdentity = WatchScope.of(null, DIRECT_PVE_KIND, origin, "root@pam", pin),
        overview = Overview(1, guests, members = listOf(RecordedMember(origin, "pve", "online", null, .5, 8.0, 4, 8, null, null, null)))))
    private val eastSession = direct(2, east, pinA, listOf(guest(east, 100, "dns"), guest(east, 102, "new")))
    private val linkedChoice = LinkChoice(LinkMode.Linked)
    private fun situation(vararg views: SessionView, choice: LinkChoice = linkedChoice) = linkSituations(views.toList(), now) { choice }.single()

    @Test fun whereAServerIsReachedIsReadWithoutItsCredentials() {
        val parsed = parsePdmRemotes("""{"data":[{"id":"east","type":"pve","authid":"root@pam","token":"very-secret",
            "nodes":["192.0.2.10:8006,fingerprint=${"AA:".repeat(31)}AA","pve.example.test","hostname=192.0.2.12:9000",7,
                "bad host/path","192.0.2.13,fingerprint=12"]}]}""")
        assertEquals(listOf(PdmRemoteRecord("east", "pve", endpoints = listOf(RemoteEndpoint(east, pinA),
            RemoteEndpoint("https://pve.example.test:8006"), RemoteEndpoint("https://192.0.2.12:9000")))), parsed)
        val text = parsed.toString()
        assertFalse("very-secret" in text || "192.0.2" in text || pinA in text || "root@pam" in text, text)
    }

    @Test fun aCertificateDecidesAndTwoDifferentOnesNeverMatch() {
        fun proof(origin: String, pin: String?) = matchServers(remotes, listOf(DirectServer(2, origin, pin))).singleOrNull()?.let { it.scope to it.proof }
        assertEquals("east" to LinkProof.Both, proof(east, pinA))
        assertEquals("east" to LinkProof.Certificate, proof("https://100.64.0.9:8006", pinA), "the same server by another address")
        assertEquals("east" to LinkProof.Address, proof(east, null), "without a certificate to compare it is only a question")
        assertNull(proof(east, pinB.reversed().replace('b', 'd')), "another certificate at the same address is another server")
        assertNull(proof("https://192.0.2.99:8006", null))
    }

    @Test fun oneCertificateOnSeveralServersNeedsTheAddress() {
        val shared = listOf(remote("east", east, pinA), remote("west", west, pinA))
        assertEquals("west", matchServers(shared, listOf(DirectServer(2, west, pinA))).single().scope)
        assertTrue(matchServers(shared, listOf(DirectServer(2, "https://100.64.0.9:8006", pinA))).isEmpty())
    }

    @Test fun theQuestionIsAskedOnceAndAgainOnlyForSomethingNew() {
        val matches = matchServers(remotes, listOf(DirectServer(2, east, pinA)))
        val more = matches + matchServers(remotes, listOf(DirectServer(3, west, null)))
        assertEquals(matches, LinkChoice().question(matches))
        val separate = LinkChoice().keepSeparate(matches)
        assertEquals(LinkMode.Separate, separate.mode)
        assertTrue(separate.question(matches).isEmpty())
        assertEquals(listOf("west"), separate.question(more).map { it.scope })
        val linked = LinkChoice().link(matches)
        assertEquals(listOf("west"), linked.question(more).map { it.scope }, "an address alone is confirmed first")
        assertFalse(linked.accepts(more.last()))
        assertTrue(linked.link(more.takeLast(1)).accepts(more.last()))
        val without = linked.keepSeparate(more.takeLast(1))
        assertEquals(LinkMode.Linked, without.mode)
        assertTrue(without.question(more).isEmpty())
        assertTrue(LinkChoice(LinkMode.Overview).question(more).isEmpty())
    }

    @Test fun everyGuestIsListedOnceWithItsOwnServersReadingsFirst() {
        val link = situation(manager(), eastSession)
        val fleet = assertNotNull(link.fleet)
        assertEquals(listOf(LinkHealth.SignedIn, LinkHealth.ViewOnly, LinkHealth.ViewOnly), fleet.servers.map { it.health })
        assertEquals(listOf("dns", "new", "web", "db", "films"), fleet.overview.guests.map { it.name })
        assertEquals(east, fleet.overview.guests.first().remote)
        assertEquals(setOf(2L), link.covered)
        assertEquals(setOf(1L, 2L), fleet.sessions)
        assertEquals(2L, fleet.serverOf(guest(east, 100, "dns").resource)?.owner?.id)
        assertEquals(1L, fleet.serverOf(guest(pdm, 100, "web", "west").resource)?.owner?.id, "the same number on another server is another guest")
    }

    @Test fun aLostServerIsShownByDatacenterManagerAndComesBack() {
        fun east(age: Long) = situation(manager(), direct(2, east, pinA, listOf(guest(east, 100, "dns")), stale = true, age = age)).fleet!!
        assertEquals(LinkHealth.SignedIn, east(5).servers.first().health, "one missed reading is not a lost server")
        assertTrue(east(5).servers.first().old)
        val lost = east(60)
        assertEquals(LinkHealth.Lost, lost.servers.first().health)
        assertEquals(1L, lost.servers.first().owner.id)
        assertEquals("east", lost.successor(2, guest(east, 100, "dns"))?.scope, "the selection moves to the row that is left")
        assertNull(lost.successor(1, guest(pdm, 100, "web", "west")))
        val back = situation(manager(), eastSession).fleet!!
        assertEquals(east, back.successor(1, guest(pdm, 100, "dns", "east"))?.remote)
        assertNull(back.successor(2, guest(east, 999, "gone")))
    }

    @Test fun aLostDatacenterManagerLeavesSignedInServersCurrent() {
        val servers = situation(manager(stale = true), eastSession).fleet!!.servers
        assertFalse(servers[0].old)
        assertTrue(servers[1].old && servers[2].old)
    }

    @Test fun aServerKeptSeparateLeavesTheFleet() {
        val westSession = direct(3, west, pinB, listOf(guest(west, 100, "web")))
        val link = situation(manager(), eastSession, westSession, choice = linkedChoice.copy(separate = setOf("west")))
        assertEquals(listOf("east", "archive"), link.fleet!!.servers.map { it.scope })
        assertEquals(setOf(2L), link.covered)
    }

    @Test fun theOtherModesCombineNothing() {
        assertNull(situation(manager(), eastSession, choice = LinkChoice(LinkMode.Separate)).fleet)
        val overview = situation(manager(), eastSession, choice = LinkChoice(LinkMode.Overview))
        assertNull(overview.fleet); assertEquals(setOf(2L), overview.covered); assertTrue(overview.question.isEmpty())
        val unanswered = situation(manager(), eastSession, choice = LinkChoice())
        assertNull(unanswered.fleet); assertEquals(1, unanswered.question.size); assertTrue(unanswered.covered.isEmpty())
        assertNull(situation(manager()).fleet, "nothing signed in, nothing to link")
        assertTrue(linkSituations(listOf(eastSession), now) { linkedChoice }.isEmpty())
    }

    @Test fun twoConnectionsToOneServerStandInForEachOther() {
        val second = direct(3, "https://100.64.0.9:8006", pinA, listOf(guest("https://100.64.0.9:8006", 100, "dns")))
        val broken = direct(2, east, pinA, listOf(guest(east, 100, "dns")), stale = true)
        val server = situation(manager(), broken, second).fleet!!.servers.first()
        assertEquals(LinkHealth.SignedIn, server.health); assertEquals(3L, server.owner.id); assertEquals(listOf(2L, 3L), server.direct)
        assertEquals(1, server.guests.size)
    }

    @Test fun theTrendTakesOneSamplePerInterval() {
        val fleet = situation(manager(), eastSession).fleet!!
        val trend = LinkedTrend(Duration.ofSeconds(5))
        trend.record(fleet, now); trend.record(fleet, now.plusSeconds(2))
        assertEquals(1, trend.series.samples.size)
        assertEquals(.5, trend.record(fleet, now.plusSeconds(6)).samples.last().cpu)
        assertEquals(2, trend.series.samples.size)
    }
}
