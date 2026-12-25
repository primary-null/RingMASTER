package local.ringleader.core.guesthelper

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.AuditCerts
import local.ringleader.core.integrations.Reply
import local.ringleader.core.integrations.ScriptedServer
import local.ringleader.core.integrations.ServiceWire

/** The metrics answer is a guest's own claim: what the protocol allows is read, and anything else stops the reading. */
class GuestHelperMetricsTest {
    private companion object {
        val store by lazy { AuditCerts.generate("engine-metrics") }
        const val NOW = 1_700_000_100_000L
        const val CPU = """{"m":"cpu.user","i":"","c":true}"""
        const val LOAD = """{"m":"load.1","i":"","c":false}"""
    }

    private fun answer(
        series: String = "[$CPU,$LOAD]", rows: String = "[[1700000000000,10,0.5],[1700000010000,20]]", more: String = "false",
        run: String = "\"5f3a\"", now: String = "$NOW", cores: String = "4", oldest: String = "1700000000000", api: String = "1", extra: String = "",
    ) = """{"api":$api,"metrics":1,"run":$run,"now":$now,"step":10,"cores":$cores,"oldest":$oldest,"more":$more,"series":$series,"rows":$rows$extra}"""

    private fun read(text: String, since: Long = 0, step: Int = 10) = parseEngineMetrics(text, since, step)
    private fun refused(text: String, since: Long = 0, step: Int = 10): GuestHelperException =
        assertFailsWith<GuestHelperException>(text.take(300)) { read(text, since, step) }
    private fun malformed(vararg texts: String) = texts.forEach { assertEquals(GuestHelperFailure.Malformed, refused(it).failure, it.take(300)) }

    @Test fun aGoodAnswerIsReadAsItIs() {
        val reply = read(answer(series = """[$CPU,$LOAD,{"m":"temp","i":"Core 0","c":false,"limit":95.5}]"""))
        assertEquals("5f3a", reply.run)
        assertEquals(NOW, reply.now)
        assertEquals(4, reply.cores)
        assertEquals(1_700_000_000_000, reply.oldest)
        assertFalse(reply.more)
        assertEquals(listOf("cpu.user", "load.1", "temp"), reply.series.map { it.metric })
        assertEquals(listOf(true, false, false), reply.series.map { it.counter })
        assertEquals(95.5, reply.series[2].limit)
        assertContentEquals(longArrayOf(1_700_000_000_000, 1_700_000_010_000), reply.times)
        assertContentEquals(doubleArrayOf(10.0, 0.5), reply.rows[0])
        assertContentEquals(doubleArrayOf(20.0), reply.rows[1], "a row may end before the last series")
    }

    @Test fun missingValuesAreGapsAndUnknownFieldsArePassedOver() {
        val reply = read(answer(rows = "[[1700000000000,null,1e1]]", oldest = "null", extra = ""","later":{"a":[1,{"b":"\"]}"}],"c":null}"""))
        assertTrue(reply.rows[0][0].isNaN())
        assertEquals(10.0, reply.rows[0][1])
        assertNull(reply.oldest)
        assertEquals(0, read(answer(rows = "[]")).rows.size)
    }

    @Test fun aBrokenOrPaddedAnswerIsRefused() {
        val good = answer()
        malformed(
            "", "[]", "null", good.dropLast(1), good + "x", good.replace("\"cores\":4,", ""), good.replace("\"cores\":4", "\"cores\":4,\"cores\":8"),
            answer(run = "\"\""), answer(run = "\"../x\""), answer(run = "7"), answer(cores = "0"), answer(cores = "99999999"), answer(cores = "-1"),
            answer(cores = "4.5"), answer(now = "1e18"), answer(now = "99999999999999999999"), answer(now = "\"1\""), answer(more = "1"),
        )
        for (cut in good.indices step 7) assertEquals(GuestHelperFailure.Malformed, refused(good.take(cut)).failure)
    }

    @Test fun numbersAreFiniteAndInDigits() = malformed(
        answer(rows = "[[1700000000000,NaN]]"), answer(rows = "[[1700000000000,Infinity]]"), answer(rows = "[[1700000000000,1e999]]"),
        answer(rows = "[[1700000000000,\"5\"]]"), answer(rows = "[[1700000000000,true]]"), answer(rows = "[[1700000000000,[1]]]"),
        answer(rows = "[[1700000000000,${"1".repeat(41)}]]"), answer(rows = "[[1700000000000,]]"), answer(rows = "[[]]"), answer(rows = "[[null,1]]"),
    )

    @Test fun timesRiseFromTheRowAskedForAndStayNearTheEnginesClock() {
        malformed(
            answer(rows = "[[1700000010000,1],[1700000010000,1]]"), answer(rows = "[[1700000010000,1],[1700000000000,1]]"),
            answer(rows = "[[-5,1]]"), answer(rows = "[[${NOW + 60_001},1]]"),
        )
        assertEquals(1, read(answer(rows = "[[${NOW + 60_000},1]]")).rows.size)
        assertEquals(GuestHelperFailure.Malformed, refused(answer(rows = "[[1700000000000,1]]"), since = 1_700_000_000_000).failure)
        assertEquals(1, read(answer(rows = "[[1700000000001,1]]"), since = 1_700_000_000_000).rows.size)
    }

    @Test fun moreWithoutARowWouldNeverEnd() {
        malformed(answer(rows = "[]", more = "true"))
        assertTrue(read(answer(more = "true")).more)
    }

    @Test fun countsAreBounded() {
        fun many(n: Int) = (0 until n).joinToString(",", "[", "]") { """{"m":"core.busy","i":"$it","c":true}""" }
        assertEquals(1024, read(answer(series = many(1024))).series.size)
        malformed(answer(series = many(1025)), answer(series = "[$CPU]"), answer(rows = "[[1700000000000${",1".repeat(1025)}]]"))
        // A day of hourly rows is 24, and a hostile guest cannot send thousands of them.
        fun rows(n: Int) = (1..n).joinToString(",", "[", "]") { "[${NOW - 100_000 + it}]" }
        assertEquals(27, read(answer(rows = rows(27)), step = 3600).rows.size)
        assertEquals(GuestHelperFailure.Malformed, refused(answer(rows = rows(28)), step = 3600).failure)
        malformed(answer(extra = ",\"x\":" + "[".repeat(5000)), answer(extra = ",\"${"k".repeat(33)}\":1"))
    }

    @Test fun namesAreShortUniqueAndPrintable() {
        fun named(name: String, metric: String = "net.in") = answer(series = """[{"m":"$metric","i":"$name","c":true}]""", rows = "[]")
        assertEquals("Größe 网卡", read(named("Größe 网卡")).series.single().instance)
        assertEquals("a".repeat(80), read(named("a".repeat(80))).series.single().instance)
        malformed(
            named("a".repeat(81)), named("a\\u001b[2J"), named("a\\nb"), named("a\\u0000"), named("a\\u009b"), named("x", metric = "Net In"),
            named("x", metric = ""), named("x", metric = "n".repeat(33)), answer(series = "[$CPU,$CPU]"), answer(series = """[{"m":"temp","c":false}]"""),
            answer(series = """[{"m":"temp","i":"x"}]"""), answer(series = """[{"m":"temp","i":"x","c":false,"limit":"hot"}]"""),
        )
        val turned = read(named("card\\u202egpj.exe\\u200b")).series.single().instance
        assertEquals("card\uFFFDgpj.exe\uFFFD", turned, "nothing in a name can hide or turn the text around it")
    }

    @Test fun anotherProtocolIsNotGuessedAt() {
        assertEquals(GuestHelperFailure.UnknownApi, refused(answer(api = "2")).failure)
        assertEquals(GuestHelperFailure.UnknownApi, refused(answer().replace("\"metrics\":1", "\"metrics\":2")).failure)
    }

    // The client.

    private val token = "AAAAA-BBBBB-CCCCC-DDDDD-EEEEE"
    private fun <T> asking(reply: Reply, token: String? = this.token, block: (GuestHelperClient, ScriptedServer) -> T): T =
        ScriptedServer(AuditCerts.serverContext(store)) { reply }.use { server ->
            val pin = AuditCerts.pin(AuditCerts.cert(store))
            val client = GuestHelperClient("127.0.0.1", server.port, pin, ServiceWire("RingMASTER/test")) { token?.toCharArray() }
            block(client, server)
        }

    @Test fun theClientAsksWithTheTokenInTheHeaderOnly() = asking(Reply.json(200, answer())) { client, server ->
        assertEquals(2, client.metrics(1_699_999_999_999, 60).rows.size)
        val request = server.received.single()
        assertEquals("GET /v1/metrics?since=1699999999999&step=60", request.line)
        assertEquals("Bearer AAAAABBBBBCCCCCDDDDDEEEEE", request.header("Authorization"))
        assertFailsWith<IllegalArgumentException> { client.metrics(0, 9) }
        assertFailsWith<IllegalArgumentException> { client.metrics(0, 3601) }
        assertFailsWith<IllegalArgumentException> { client.metrics(-1, 60) }
        assertEquals(1, server.received.size)
    }

    private fun failure(reply: Reply, token: String? = this.token) =
        asking(reply, token) { client, _ -> assertFailsWith<GuestHelperException> { client.metrics(0, 60) } }

    @Test fun anOldEngineIsOutdatedAndNotAStranger() {
        val old = failure(Reply.json(404, """{"error":"not-found"}"""))
        assertEquals(GuestHelperFailure.Outdated, old.failure)
        assertEquals("Update the Engine to see hardware metrics.", old.message)
    }

    @Test fun otherRefusalsAreSentencesWithoutTheToken() {
        val said = listOf(
            failure(Reply.json(501, """{"error":"$token"}""")), failure(Reply.json(503, """{"error":"$token"}""")),
            failure(Reply.json(401, """{"error":"$token"}""")), failure(Reply.json(200, """{"api":"$token"}""")),
        )
        assertEquals(
            listOf(GuestHelperFailure.Refused, GuestHelperFailure.Refused, GuestHelperFailure.WrongToken, GuestHelperFailure.Malformed),
            said.map { it.failure },
        )
        assertTrue(said.all { it.message!!.endsWith(".") && "AAAAA" !in it.message!! && "HTTP" !in it.message!! }, said.map { it.message }.toString())
        assertEquals(GuestHelperFailure.TooLarge, failure(Reply.Huge(2L * 1024 * 1024)).failure)
    }

    @Test fun withoutATokenNothingIsSent() = asking(Reply.json(200, answer()), token = null) { client, server ->
        assertEquals(GuestHelperFailure.NoToken, assertFailsWith<GuestHelperException> { client.metrics(0, 60) }.failure)
        assertTrue(server.received.isEmpty())
    }
}
