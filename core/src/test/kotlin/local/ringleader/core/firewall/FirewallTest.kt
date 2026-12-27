package local.ringleader.core.firewall

import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.PDM_KIND
import local.ringleader.core.SessionExpiredException
import kotlin.test.*

class FirewallTest {
    @Test fun switchTableAndPartialCards() {
        val switches = listOf(true, false, null)
        for (dc in switches) for (guest in switches) for (card in switches) {
            val state = when {
                false in listOf(dc, guest, card) -> FirewallState.Off
                null in listOf(dc, guest, card) -> FirewallState.Unknown
                else -> FirewallState.Filtering
            }
            val assessment = assessFirewall(dc, guest, listOf(FirewallCard("net0", card)))
            assertEquals(state, assessment.guest.state, "$dc/$guest/$card")
            val cardFinding = assertNotNull(assessment.cards["net0"])
            assertEquals(state, cardFinding.state)
            if (dc == false) assertContains(cardFinding.reason, "datacenter")
            if (guest == false) assertContains(cardFinding.reason, "guest")
            if (card == false) assertContains(cardFinding.reason, "net0")
        }
        val cards = listOf(FirewallCard("net0", true), FirewallCard("net1", false), FirewallCard("net2", null))
        assertEquals(FirewallState.Partly, assessFirewall(true, true, cards).guest.state)
        assertEquals(FirewallState.Unknown, assessFirewall(true, true, cards.filter { it.enabled != false }).guest.state)
        assertEquals(FirewallState.Unknown, assessFirewall(true, true, null).guest.state)
        assertEquals(FirewallState.Off, assessFirewall(true, true, emptyList()).guest.state)
    }

    @Test fun switchesThatAreOnDoNotHideAnOpenDefaultOrRule() {
        val open = explainFirewallRules(rules("""{"pos":0,"type":"in","action":"ACCEPT","enable":1}"""), null)
        val narrow = explainFirewallRules(rules("""{"pos":0,"type":"in","action":"ACCEPT","enable":1,"source":"192.0.2.0/24"}"""), null)
        val allows = FirewallOptions(true, inbound = "ACCEPT")
        assertEquals(1, openInboundWarnings(FirewallState.Filtering, allows, narrow).size)
        assertEquals(2, openInboundWarnings(FirewallState.Partly, allows, open).size)
        assertTrue(openInboundWarnings(FirewallState.Filtering, FirewallOptions(true), narrow).isEmpty(), "Proxmox drops by default")
        assertTrue(openInboundWarnings(FirewallState.Off, allows, open).isEmpty(), "off already says it")
    }

    @Test fun orderGroupScopeAndIpv6() {
        val group = FirewallGroup("servers", read(rules(
            """{"pos":1,"type":"in","action":"ACCEPT","enable":1,"source":"+dc/office","macro":"SSH"}""",
            """{"pos":0,"type":"in","action":"DROP","enable":0,"source":"dc/blocked","ipversion":6}""",
            """{"pos":2,"type":"out","action":"ACCEPT","enable":1}""",
        )))
        val dc = datacenter(
            listOf(group), FirewallObjects(
                read(listOf(FirewallAlias("blocked", "2001:db8::9"))),
                read(listOf(FirewallSet("office", read(listOf(FirewallMember("blocked", true), FirewallMember("192.0.2.0/24", false)))))),
            )
        )
        val local = FirewallObjects(read(listOf(FirewallAlias("blocked", "2001:db8:2::9"))), read(emptyList()))
        val result = explainFirewallRules(rules(
            """{"pos":2,"type":"in","action":"ACCEPT","enable":1}""",
            """{"pos":1,"type":"group","action":"servers","iface":"net0","enable":1}""",
            """{"pos":0,"type":"in","action":"REJECT","enable":1,"source":"blocked"}""",
        ), dc, local)
        assertEquals(listOf("REJECT", "servers", "DROP", "ACCEPT", "ACCEPT"), result.map { it.rule.action })
        assertContains(result[0].text, "2001:db8:2::9")
        assertContains(result[2].text, "2001:db8::9")
        assertTrue(result[2].disabled)
        assertContains(result[2].text, "IPv6")
        assertContains(result[3].text, "macro SSH")
        assertContains(result[3].text, "exclude blocked (2001:db8::9)")
        assertFalse(result[3].broadAccept)
        assertTrue(result[4].broadAccept)
        assertContains(firewallPolicy(null, true), "Drop")
        assertContains(firewallPolicy(null, false), "Allow")
    }

    @Test fun missingReferencesAndUnknownFieldsStayVisible() {
        val dc = datacenter(emptyList(), FirewallObjects(read(emptyList()), read(emptyList())))
        val result = explainFirewallRules(rules(
            """{"type":"in","action":"ACCEPT","enable":"1","source":"dc/absent","dest":"+dc/absent","newMode":{"a":1}}""",
            """{"type":"group","action":"absent","enable":0}""",
            """{"type":"in","action":"ACCEPT"}""",
        ), dc)
        assertContains(result[0].rule.raw.toString(), "newMode")
        assertTrue(result[0].issues.any { it.contains("Missing alias") })
        assertTrue(result[0].issues.any { it.contains("Missing IP set") })
        assertTrue(result[1].issues.any { it.contains("Missing security group") })
        assertTrue(result[1].disabled)
        assertNull(result[2].rule.enabled)
        assertTrue(result.none { it.broadAccept })
    }

    @Test fun hostileAndOlderConfigReplies() {
        val cards = decodeCards(Json.parseToJsonElement("""
            {"net0":"virtio=02:00:00:00:00:01,bridge=vmbr0","net1":"name=eth0,ip6=2001:db8::1/64,firewall=1",
             "net2":{},"net3":"virtio=02:00:00:00:00:02,firewall=1,firewall=0","description":"do not cache"}
        """.trimIndent()))
        assertEquals(listOf(false, true, null, null), cards.map { it.enabled })
        assertFalse(decodeOptions(Json.parseToJsonElement("{}"), false).enabled)
        assertTrue(decodeOptions(Json.parseToJsonElement("{}"), true).enabled)
        assertFailsWith<FirewallReplyProblem> { decodeOptions(Json.parseToJsonElement("""{"enable":[]}"""), false) }
        assertFailsWith<FirewallReplyProblem> { decodeNames(Json.parseToJsonElement("""[{"name":"../options"}]"""), "name") }
    }

    @Test fun backendExceptionsUseCompilerDefaults() {
        for (nftables in listOf(true, false)) {
            val defaults = guestFirewallExceptions(FirewallOptions(true), nftables)
            assertTrue(defaults.any { it.contains("DHCP replies are allowed") })
            assertTrue(defaults.any { it.contains("neighbor and router discovery messages are allowed") })
            assertEquals(nftables, defaults.any { it.contains("ARP") })
            assertEquals(!nftables, defaults.any { it.contains("fallback policy") })
        }
        val disabled = guestFirewallExceptions(FirewallOptions(true, dhcp = false, ndp = false), true)
        assertTrue(disabled.any { it.contains("DHCP replies are dropped") })
        assertTrue(disabled.any { it.contains("neighbor and router discovery messages are dropped") })
    }

    @Test fun liveReadRoutesUseSharedCacheAndDistinguishFailures() = runBlocking {
        val clock = Clock.fixed(testTime, ZoneOffset.UTC)
        val paths = mutableListOf<String>()
        var fail = false
        connection().use { connection ->
            val source = FirewallSession(connection, clock) { path ->
                paths += path
                when {
                    path.endsWith("/options") && fail -> throw IOException()
                    path.endsWith("/options") -> """{"data":{"enable":"1"}}"""
                    path.endsWith("/rules") -> throw GuestPermissionException()
                    path.endsWith("/aliases") -> error("This firewall read returned HTTP 404.")
                    path.endsWith("/ipset") -> """{"data":[{"name":"../options"}]}"""
                    else -> """{"data":null}"""
                }
            }
            val guest = guest()
            val reading = source.guest(guest)
            assertEquals(true, reading.options.current?.enabled)
            assertEquals(FirewallProblem.Missing, reading.cards.problem)
            assertEquals(FirewallProblem.Refused, reading.rules.problem)
            assertEquals(FirewallProblem.Unsupported, source.guestObjects(guest).aliases.problem)
            assertEquals(FirewallProblem.Malformed, source.guestObjects(guest).sets.problem)
            assertTrue(paths.all { it.startsWith("/api2/json/nodes/node-example-test/qemu/100/") })
            assertTrue(paths.any { it.endsWith("/config?current=1") })
            assertEquals(5, paths.size)
            fail = true
            source.refresh()
            val previous = source.guest(guest).options
            assertEquals(testTime, previous.readAt)
            assertEquals(FirewallProblem.Failed, previous.problem)
            assertEquals(true, previous.value?.enabled)
            assertNull(previous.current)
            assertEquals(FirewallProblem.Stale, reading.options.at(testTime.plusSeconds(301)).problem)
            source.guest(guest.copy(kind = "Container"))
            assertTrue(paths.any { it.endsWith("/lxc/100/config?current=1") })
        }
    }

    @Test fun concurrentReadsAreCappedAndDuplicateRoutesCoalesce() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val total = AtomicInteger()
        connection().use { connection ->
            val source = FirewallSession(connection, Clock.systemUTC()) { path ->
                total.incrementAndGet()
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                try {
                    delay(10)
                    if (path.endsWith("/options")) """{"data":{}}""" else """{"data":[]}"""
                } finally { active.decrementAndGet() }
            }
            List(20) { index -> async { source.node("node${index % 5}-example-test") } }.awaitAll()
            assertEquals(10, total.get())
            assertTrue(peak.get() in 2..4)
        }
    }

    @Test fun foreignSessionsAndExpiredCredentialsStopReads() = runBlocking {
        val direct = connection()
        val pdm = Connection("https://cluster.example.test:8006", "audit@pdm!read", "fixture-token-value", "", PDM_KIND)
        direct.use {
            pdm.use {
                val refused = FirewallSession(pdm, Clock.systemUTC()) { fail("PDM read attempted") }
                assertFailsWith<IllegalArgumentException> { refused.datacenter() }
                val expired = FirewallSession(direct, Clock.systemUTC()) { throw SessionExpiredException() }
                assertFailsWith<SessionExpiredException> { expired.guest(guest()) }
            }
        }
        Unit
    }

    private fun guest() = Guest("https://cluster.example.test:8006", 100, "Web", "node-example-test", "VM", "running")
    private fun connection() = Connection("https://cluster.example.test:8006", "audit@pve!read", "fixture-token-value", "")
    private fun datacenter(groups: List<FirewallGroup>, objects: FirewallObjects) =
        DatacenterFirewall(read(FirewallOptions(true)), read(emptyList()), read(groups), objects, read(mapOf("SSH" to "Secure shell")))
    private fun rules(vararg input: String) = decodeRules(Json.parseToJsonElement(input.joinToString(",", "[", "]")))
    private fun <T> read(value: T) = FirewallRead(value, testTime)
    private val testTime = Instant.parse("2026-12-01T12:00:00Z")
}

