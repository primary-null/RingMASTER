package local.ringleader.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

/**
 * Signing in to Proxmox Datacenter Manager. The answers are shaped after PDM's source, not recorded from a server:
 * proxmox-auth-api `src/api/access.rs` (ticket) and `src/api/mod.rs` (token header), proxmox-datacenter-manager
 * `server/src/api/{mod,resources}.rs`, `server/src/api/remotes/mod.rs` and `server/src/api/access/mod.rs`.
 */
class PdmSignInTest {
    private class Seen(val method: String, val path: String, val cookie: String?, val authorization: String?, val form: Map<String, String>)
    private class Answer(val status: Int, val body: String, val cookie: String? = null, val delayMs: Long = 0)

    private val signature = "c2lnbmF0dXJl+/8="
    private val ticket = "PDM:root@pam:6500AAAA::$signature"
    private val renewed = "PDM:root@pam:6500BBBB::$signature"

    /** access.rs, create_ticket_http_only: the ticket is only in the cookie, `ticket-info` holds no signature. */
    private fun signedIn(value: String = ticket) = Answer(200,
        """{"data":{"username":"root@pam","CSRFPreventionToken":"6500AAAA:hash",""" +
            """"ticket-info":"PDM:root@pam:6500AAAA::ticketinfo"},"status":200,"success":true}""",
        "__Host-PDMAuthCookie=$value; Secure; SameSite=Lax; HttpOnly; Path=/;")

    /** ticket.rs percent-encodes the colons of the challenge; there is no NeedTFA and no cookie. */
    private fun challengeTicket(factors: String) = "PDM:!tfa!${factors.replace(":", "%3A")}:6500AAAA::$signature"
    private fun challenge(factors: String = """{"totp":true,"recovery":[0,1]}""") = Answer(200,
        """{"data":{"username":"root@pam","ticket":"${challengeTicket(factors).replace("\"", "\\\"")}",""" +
            """"CSRFPreventionToken":"invalid"},"status":200,"success":true}""")

    private val refused = Answer(401, "permission check failed.")

    private fun defaults(path: String): Answer = when (path) {
        "/api2/json/version" -> Answer(200, """{"data":{"version":"1.2.2","release":"1","repoid":"abc","ui-version":"1.2.2"}}""")
        "/api2/json/remotes/remote" -> Answer(200, """{"data":[{"id":"aa","type":"pve","token":"","authid":"x@pam!y","nodes":[]}]}""")
        "/api2/json/resources/list" -> Answer(200, """{"data":[{"remote":"aa","resources":[{"type":"pve-qemu","id":"remote/aa/guest/100",""" +
            """"vmid":100,"name":"vm","node":"n1","status":"running","template":false,"tags":["prod","web"]}]}]}""")
        "/api2/json/access/permissions" -> Answer(200, """{"data":{}}""")
        else -> Answer(404, "not found")
    }

    private fun server(handler: (Seen) -> Answer?, block: (address: String, pin: String, seen: List<Seen>) -> Unit) {
        val seen = CopyOnWriteArrayList<Seen>()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = pool
        server.httpsConfigurator = HttpsConfigurator(keys.serverContext())
        server.createContext("/") { e: HttpExchange ->
            val body = e.requestBody.use { it.readAllBytes() }.toString(Charsets.UTF_8)
            val form = if (body.isEmpty()) emptyMap() else body.split('&').associate {
                URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
            val request = Seen(e.requestMethod, e.requestURI.path, e.requestHeaders.getFirst("Cookie"), e.requestHeaders.getFirst("Authorization"), form)
            seen += request
            val answer = handler(request) ?: defaults(request.path)
            if (answer.delayMs > 0) Thread.sleep(answer.delayMs)
            answer.cookie?.let { e.responseHeaders.add("set-cookie", it) }
            val bytes = answer.body.toByteArray()
            runCatching { e.sendResponseHeaders(answer.status, bytes.size.toLong()); e.responseBody.use { it.write(bytes) } }
        }
        server.start()
        try { block("https://127.0.0.1:${server.address.port}", keys.pin(), seen) } finally { server.stop(0); pool.shutdownNow() }
    }

    private fun password(address: String, pin: String, otp: String? = null, user: String = "root@pam") =
        Connection(address, user, "made up & 1%", pin, PDM_KIND, otp)
    private fun token(address: String, pin: String, secret: String = "0b6f-made-up") = Connection(address, "reader@pdm!app", secret, pin, PDM_KIND)
    private fun Seen.isLogin() = path == "/api2/json/access/ticket"

    // Token

    /** mod.rs:180-199 splits at the first colon and percent-decodes the secret only. */
    @Test fun theTokenHeaderSurvivesPdmsDecoding() {
        fun sent(secret: String) = authorizationHeader(PDM_KIND, "reader@pdm!app", secret)
        assertEquals("PDMAPIToken=reader@pdm!app:0b6f-1c", sent("0b6f-1c"))
        for (secret in listOf("a%41b", "a+b=c:d", " spaced ", "caf\u00e9")) {
            val value = sent(secret).substringAfter(':')
            assertTrue(value.all { it.code in 0x21..0x7e }, value)
            assertEquals(secret, URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8))
        }
        assertEquals("PVEAPIToken=reader@pve!app=a%41b", authorizationHeader(DIRECT_PVE_KIND, "reader@pve!app", "a%41b"))
    }

    @Test fun aWorkingTokenReadsTheFleetWithItsTags() = server({ null }) { address, pin, seen ->
        token(address, pin).use { c ->
            val fleet = PdmClient().read(c)
            assertEquals("1.2.2 1 (abc)", fleet.serverLabel)
            assertEquals(listOf("prod", "web"), fleet.groups.single().guests.single().tags)
        }
        assertEquals(3, seen.size)
        assertTrue(seen.all { it.method == "GET" && it.cookie == null && it.authorization == "PDMAPIToken=reader@pdm!app:0b6f-made-up" })
    }

    /** resources.rs: "user has no access to resources" is a 403 although the same token passed the first two reads. */
    @Test fun aTokenWithoutPermissionIsToldWhichOneAndWhere() {
        val noAccess = { r: Seen ->
            when (r.path) {
                "/api2/json/remotes/remote" -> Answer(200, """{"data":[]}""")
                "/api2/json/resources/list" -> Answer(403, "user has no access to resources")
                "/api2/json/access/ticket" -> signedIn()
                else -> null
            }
        }
        server(noAccess) { address, pin, _ ->
            val message = token(address, pin).use { c -> assertFailsWith<PdmPermissionException> { PdmClient().read(c) }.message.orEmpty() }
            for (part in listOf("Resource.Audit", "Access Control > Permissions", "Add > Token Permission", "/resource", "Auditor", "Propagate")) {
                assertTrue(part in message, part)
            }
            assertEquals(message, readableError(PdmPermissionException(false)))
            val user = password(address, pin, user = "ann@pdm").use { c -> assertFailsWith<PdmPermissionException> { PdmClient().read(c) }.message.orEmpty() }
            assertTrue("Add > User Permission" in user && "token" !in user.lowercase(), user)
        }
    }

    @Test fun aTokenThatSeesNothingOffersThePasswordOfItsUser() {
        val at = "https://pdm.example.test:8443"
        val failed = WorkspaceState(connected = true, address = at, account = "root@pam!app", error = PDM_TOKEN_NO_ACCESS)
        val form = ManualForm(at, "root@pam!app", "root@pam", PDM_KIND)
        assertEquals(form, pdmPasswordInstead(failed))
        assertTrue("password" in connectionFailureAdvice(failed).orEmpty())
        // A refused token closes its session, which keeps only the server and the account.
        val closed = WorkspaceState(failedAddress = at, account = "ann@pdm!app", error = PDM_TOKEN_REFUSED)
        assertEquals(form.copy(tokenId = "ann@pdm!app", user = "ann@pdm"), pdmPasswordInstead(closed))
        assertEquals(null, pdmPasswordInstead(failed.copy(error = PDM_LOGIN_REFUSED)))
        assertEquals(null, pdmPasswordInstead(WorkspaceState()))
    }

    /** remotes/mod.rs filters the list and answers 200, so an empty one is checked against the account's own permissions. */
    @Test fun anEmptyFleetIsOnlyBelievedWithPermission() {
        fun read(permissions: Answer): Result<PdmFleetDocument> {
            var result: Result<PdmFleetDocument>? = null
            server({ r ->
                when (r.path) {
                    "/api2/json/remotes/remote", "/api2/json/resources/list" -> Answer(200, """{"data":[]}""")
                    "/api2/json/access/permissions" -> permissions
                    else -> null
                }
            }) { address, pin, _ -> result = token(address, pin).use { c -> runCatching { PdmClient().read(c) } } }
            return result!!
        }
        assertTrue(read(Answer(200, """{"data":{"/resource":{"Resource.Audit":true}}}""")).isSuccess)
        assertTrue(read(Answer(200, """{"data":{"/":{"Resource.Audit":true,"System.Audit":true}}}""")).isSuccess)
        assertTrue(read(Answer(403, "no")).isSuccess, "an unreadable permission list proves nothing")
        for (lacking in listOf("""{}""", """{"/resource":{"Resource.Audit":false}}""", """{"/system":{"System.Audit":true}}""")) {
            assertIs<PdmPermissionException>(read(Answer(200, """{"data":$lacking}""")).exceptionOrNull(), lacking)
        }
    }

    /** rest.rs answers every bad token with 401 "authentication failed". */
    @Test fun aRefusedTokenSaysWhatToCheck() = server({ Answer(401, "authentication failed") }) { address, pin, seen ->
        token(address, pin).use { c -> assertEquals(PDM_TOKEN_REFUSED, assertFailsWith<LoginRefusedException> { PdmClient().read(c) }.message) }
        assertEquals(1, seen.size)
    }

    /** Before 1.1.14 one offline server held the resource list longer than this client waits. */
    @Test fun aSlowServerListKeepsTheSignInAndSaysWhatIsMissing() = server({ r ->
        if (r.path == "/api2/json/resources/list") Answer(200, """{"data":[]}""", delayMs = 6_000) else null
    }) { address, pin, _ ->
        token(address, pin).use { c ->
            val fleet = mergePdmFleet(null, c.remoteKey, PdmClient(readTimeoutMs = 2_000).read(c))
            assertEquals(PDM_READ_TIMEOUT, fleet.remotes.single().error)
            assertTrue(fleet.remotes.single().stale)
        }
    }

    @Test fun onlyTheVersionItselfIsNeeded() {
        val (version, release, repoid) = parsePdmVersion("""{"data":{"version":"1.3"}}""")
        assertEquals("1.3", PdmFleetDocument(version, release, repoid, emptyList(), emptyList()).serverLabel)
    }

    // Password

    @Test fun aPasswordSignInPostsOnceAndThenOnlyReads() = server({ if (it.isLogin()) signedIn() else null }) { address, pin, seen ->
        password(address, pin).use { c ->
            PdmClient().read(c); PdmClient().read(c)
            PdmClient().metricRead(c, "/api2/json/version")
            assertFalse(signature in c.tickets.get(c).toString())
        }
        val login = seen.single { it.method != "GET" }
        assertEquals("POST" to "/api2/json/access/ticket", login.method to login.path)
        // types.rs, CreateTicket: no other field is accepted, so `new-format` would fail the login.
        assertEquals(mapOf("username" to "root@pam", "password" to "made up & 1%"), login.form)
        assertNull(login.cookie)
        val reads = seen.filter { it.method == "GET" }
        assertEquals(7, reads.size)
        // The server percent-decodes the cookie value once (proxmox-rest-server, src/lib.rs:89-109).
        assertTrue(reads.all { it.authorization == null && it.cookie == "__Host-PDMAuthCookie=${formEncode(ticket)}" })
    }

    @Test fun aRefusedPasswordIsRememberedAndNotSentAgain() = server({ if (it.isLogin()) refused else null }) { address, pin, seen ->
        password(address, pin).use { c ->
            repeat(2) { assertEquals(PDM_LOGIN_REFUSED, assertFailsWith<LoginRefusedException> { PdmClient().read(c) }.message) }
        }
        assertEquals(1, seen.size)
        assertTrue(isPdmSignInRefusal(PDM_LOGIN_REFUSED)); assertFalse(isPdmSignInRefusal(null))
    }

    @Test fun twoFactorSendsTheChallengeBackWithTheCode() = server({ r ->
        if (!r.isLogin()) null else if ("tfa-challenge" in r.form) signedIn() else challenge()
    }) { address, pin, seen ->
        password(address, pin, otp = "123456").use { c -> PdmClient().read(c) }
        val second = seen.filter { it.isLogin() }.also { assertEquals(2, it.size) }.last()
        val sent = challengeTicket("""{"totp":true,"recovery":[0,1]}""")
        assertEquals(mapOf("username" to "root@pam", "password" to "totp:123456", "tfa-challenge" to sent), second.form)
        password(address, pin).use { c -> assertFailsWith<TwoFactorRequiredException> { PdmClient().read(c) } }
    }

    @Test fun aWrongCodeAndASecurityKeyHaveTheirOwnWords() {
        server({ r -> if (!r.isLogin()) null else if ("tfa-challenge" in r.form) refused else challenge() }) { address, pin, seen ->
            password(address, pin, otp = "000000").use { c ->
                assertEquals(PDM_CODE_REFUSED, assertFailsWith<LoginRefusedException> { PdmClient().read(c) }.message)
            }
            assertEquals(2, seen.size)
        }
        server({ if (it.isLogin()) challenge("""{"webauthn":{"publicKey":{"challenge":"x"}}}""") else null }) { address, pin, seen ->
            password(address, pin, otp = "123456").use { c ->
                assertEquals(PDM_CODE_UNSUPPORTED, assertFailsWith<LoginRefusedException> { PdmClient().read(c) }.message)
            }
            assertEquals(1, seen.size)
        }
    }

    @Test fun renewalPostsTheOldTicketAndUsesTheNewCookie() {
        var logins = 0
        server({ if (it.isLogin()) signedIn(if (logins++ == 0) ticket else renewed) else null }) { address, pin, seen ->
            var now = Instant.parse("2026-12-26T00:00:00Z")
            password(address, pin).use { c ->
                val store = TicketStore { now }
                assertEquals(ticket, store.get(c).ticket)
                now = now.plusSeconds(61 * 60)
                assertEquals("__Host-PDMAuthCookie=${formEncode(renewed)}", store.get(c).cookie)
            }
            assertEquals(listOf("made up & 1%", ticket), seen.map { it.form["password"] })
        }
    }

    @Test fun anAnswerWithoutAUsableTicketIsAnError() {
        val odd = listOf(null, "__Host-PDMAuthCookie=; Path=/", "__Host-PDMAuthCookie=other; Path=/", "Else=$ticket; Path=/",
            "__Host-PDMAuthCookie=PDM:${"x".repeat(9000)}; Path=/")
        for (cookie in odd) server({ if (it.isLogin()) Answer(200, """{"data":{"username":"root@pam"}}""", cookie) else null }) { address, pin, seen ->
            password(address, pin).use { c ->
                assertEquals("The server returned an invalid login response.", assertFailsWith<IllegalStateException> { PdmClient().read(c) }.message)
            }
            assertEquals(1, seen.size)
        }
    }

    @Test fun theStringTransportNeverSignsInWithAPassword() = server({ null }) { address, pin, seen ->
        assertFailsWith<IllegalArgumentException> { ProxmoxTransport().pdm(address, "root@pam", "made-up", pin, "/api2/json/version") }
        password(address, pin).use { c ->
            assertFailsWith<IllegalArgumentException> { ProxmoxTransport().pdm(c, "/api2/json/nodes/n1/status") }
            assertFailsWith<IllegalArgumentException> { ProxmoxTransport().direct(c.address, "x@pam!y", "s", pin, "/api2/json/remotes/remote") }
        }
        assertTrue(seen.isEmpty())
    }

    // Redaction

    @Test fun pdmTicketsAreMaskedInEveryForm() {
        val tfa = challengeTicket("""{"totp":true,"recovery":[0,1]}""")
        val cases = listOf(ticket, formEncode(ticket), tfa, formEncode(tfa), "__Host-PDMAuthCookie=$ticket; Secure", "PDMAuthCookie=${formEncode(ticket)}",
            "set-cookie: __Host-PDMAuthCookie=$ticket; Path=/", "username=root%40pam&tfa-challenge=${formEncode(tfa)}",
            """{"ticket":"${tfa.replace("\"", "\\\"")}","username":"x"}""")
        for (case in cases) {
            val shown = Redact.text("before $case")
            assertFalse(signature in shown || formEncode(signature) in shown || "6500AAAA" in shown || "recovery" in shown, shown)
            assertTrue(shown.startsWith("before "))
        }
        assertEquals("connect to pdm:8443 failed", Redact.text("connect to pdm:8443 failed"))
    }

    @Test fun theTraceOfAPasswordSignInHoldsNoSecret() = server({ if (it.isLogin()) signedIn() else null }) { address, pin, _ ->
        password(address, pin).use { c -> PdmClient().read(c) }
        val trace = Trace.snapshot().joinToString { Trace.jsonLine(it) }
        assertFalse(signature in trace || formEncode(signature) in trace || "made up" in trace || "6500AAAA" in trace)
    }

    companion object {
        private val keys by lazy { TrustFixtures.selfSigned("pdm") }
    }
}
