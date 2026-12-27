package local.ringleader.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

/**
 * A password typed on the Connect form has to reach the server as it was typed. This drives the form's own calls
 * ([ProfileDesk.setManualSecret], [ProfileDesk.connectManual]) with live gateways against a loopback HTTPS server, and
 * reads the sign-in from the raw request body the way Proxmox VE does. Every password here is made up.
 */
class SignInRegressionTest {
    private data class Login(val method: String, val username: String?, val password: String?, val raw: String)

    /** Splits and decodes a form body by hand, so the check does not share code with the encoder it checks. */
    private fun decodeForm(body: String): Map<String, String> = body.split('&').associate { pair ->
        decode(pair.substringBefore('=')) to decode(pair.substringAfter('='))
    }

    private fun decode(text: String): String {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            when (val c = text[i]) {
                '+' -> out.write(' '.code)
                '%' -> { out.write(text.substring(i + 1, i + 3).toInt(16)); i += 2 }
                else -> { check(c.code in 0x21..0x7e) { "An unencoded character was sent." }; out.write(c.code) }
            }
            i++
        }
        return out.toString(Charsets.UTF_8)
    }

    private inner class FakePve(dir: Path) : AutoCloseable {
        val logins = CopyOnWriteArrayList<Login>()
        /** Every request in order, as "METHOD path". */
        val order = CopyOnWriteArrayList<String>()
        @Volatile var accepts: (String?) -> Boolean = { true }
        /** Runs before a sign-in is answered. */
        @Volatile var beforeAnswer: (String?) -> Unit = {}
        val pin: String
        val origin: String
        private val server: HttpsServer
        private val threads = Executors.newCachedThreadPool { Thread(it, "sign-in-regression").apply { isDaemon = true } }

        init {
            val key = dir.resolve("server.p12")
            val executable = if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool"
            val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-dname", "CN=server.invalid", "-storetype", "PKCS12", "-keystore", key.toString(),
                "-storepass", "fixture-only", "-keypass", "fixture-only", "-noprompt").redirectErrorStream(true).start()
            process.inputStream.readAllBytes()
            check(process.waitFor() == 0)
            val secret = "fixture-only".toCharArray()
            val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(key).use { load(it, secret) } }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, secret) }
            val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            pin = MessageDigest.getInstance("SHA-256").digest(store.getCertificate("server").encoded).joinToString("") { "%02x".format(it) }
            server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.httpsConfigurator = HttpsConfigurator(context)
            server.executor = threads
            server.createContext("/") { e -> try { respond(e) } finally { e.close() } }
            server.start()
            origin = "https://127.0.0.1:${server.address.port}"
        }

        private fun respond(e: HttpExchange) {
            order += "${e.requestMethod} ${e.requestURI.path}"
            val body = e.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val (status, answer) = when (e.requestURI.path) {
                "/api2/json/access/ticket" -> {
                    val form = decodeForm(body)
                    val password = form["password"]
                    logins += Login(e.requestMethod, form["username"], password, body)
                    beforeAnswer(password)
                    if (accepts(password)) 200 to """{"data":{"ticket":"made-up","CSRFPreventionToken":"made-up","username":"root@pam"}}"""
                    else 401 to """{"data":null}"""
                }
                "/api2/json/cluster/resources" -> 200 to """{"data":[{"type":"node","node":"node-a","status":"online","id":"node/node-a"}]}"""
                else -> 200 to """{"data":[]}"""
            }
            val bytes = answer.toByteArray()
            e.sendResponseHeaders(status, bytes.size.toLong())
            e.responseBody.use { it.write(bytes) }
        }

        override fun close() { server.stop(0); threads.shutdownNow() }
    }

    private class Bench(val server: FakePve, val desk: ProfileDesk, val sessions: Sessions, private val ui: kotlinx.coroutines.CoroutineDispatcher) {
        fun <T> onUi(block: suspend () -> T): T = runBlocking(ui) { block() }
        val active get() = sessions.state.value.active.workspace

        /** Types [password] one character at a time, as the field reports it, and presses Connect. */
        fun connect(password: String, user: String = "root@pam"): Workspace = onUi {
            for (end in 1..password.length) desk.setManualSecret(password.substring(0, end))
            press(user)
            active
        }

        /** Puts [password] in the field in one step, as a paste does, and presses Connect. */
        fun paste(password: String): Workspace = onUi { desk.setManualSecret(password); press(); active }

        /** Connect with whatever the desk holds: the first time through "Trust and connect", then with the remembered pin. */
        fun press(user: String = "root@pam") {
            val trust = desk.manualTrust(server.origin, server.pin)
            val opened = desk.connectManual(server.origin, user, "", passwordLogin = true, observed = server.pin,
                approval = trust.takeIf { it.needsApproval })
            assertTrue(opened, desk.state.value.formError)
        }

        fun opened(workspace: Workspace) = onUi {
            val state = withTimeout(15_000) { workspace.state.first { !it.loading && (it.overview != null || it.error != null) } }
            assertNotNull(state.overview, state.error)
            assertNull(state.error)
        }

        fun refused(workspace: Workspace) = onUi {
            assertEquals(LOGIN_REFUSED, withTimeout(15_000) { workspace.state.first { !it.connected && it.error != null } }.error)
        }
    }

    private fun bench(test: Bench.() -> Unit) {
        val dir = Files.createTempDirectory("sign-in-regression")
        val ui = Executors.newSingleThreadExecutor { Thread(it, "sign-in-ui").apply { isDaemon = true } }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        try {
            FakePve(dir).use { server ->
                val (sessions, desk) = runBlocking(ui) {
                    val sessions = Sessions(scope) { Workspace(scope) }
                    sessions to ProfileDesk(sessions.state.value.active.workspace, ProfileStore(dir.resolve("profiles.json"))).also(sessions::bind)
                }
                try { Bench(server, desk, sessions, ui).test() }
                finally { runBlocking(ui) { desk.close(); sessions.close() } }
            }
        } finally {
            scope.cancel(); ui.close()
            dir.toFile().deleteRecursively()
        }
    }

    private val printable = (0x20..0x7e).map { it.toChar() }

    @Test fun everyPrintableCharacterReachesTheServerAsTyped() = bench {
        assertEquals(95, printable.size)
        val passwords = printable.map { "a${it}b" } + printable.filter { it != ' ' }.map { "$it" } + listOf(
            printable.joinToString(""),                    // all of them, starting with a space
            printable.reversed().joinToString(""),         // and ending with one
            "a+b c%2Bd&password=x&username=y=z%", "%00%zz++  &&==", "caf\u00e9 \u20ac",
        )
        for (password in passwords) opened(connect(password))
        assertEquals(passwords, server.logins.map { it.password })
        assertTrue(server.logins.all { it.method == "POST" && it.username == "root@pam" })
        assertTrue(server.logins.all { decodeForm(it.raw).keys == setOf("username", "password", "new-format") })
    }

    @Test fun aSignInStartsWithOnePostAndAUserWithoutARealmIsRootAtPam() = bench {
        opened(connect("made up + 1%", user = " root "))
        assertEquals("POST /api2/json/access/ticket", server.order.first())
        assertEquals(1, server.order.count { it.endsWith("/access/ticket") })
        assertEquals("root@pam" to "made up + 1%", server.logins.single().let { it.username to it.password })
    }

    @Test fun theRightPasswordWorksAfterARefusedOne() = bench {
        server.accepts = { it == "right & proper" }
        val generation = desk.state.value.secretGeneration
        repeat(2) { refused(connect("wrong $it")) }
        assertEquals(generation + 2, desk.state.value.secretGeneration, "the field is emptied after each attempt")
        assertFalse(desk.hasManualSecret())
        // A second press with the emptied field sends nothing and keeps the reason on the form.
        onUi { assertFalse(desk.connectManual(server.origin, "root@pam", "", passwordLogin = true, observed = server.pin)) }
        assertEquals("Enter the password.", desk.state.value.formError)
        val again = connect("right & proper")
        opened(again)
        assertEquals(listOf("wrong 0", "wrong 1", "right & proper"), server.logins.map { it.password })
        assertEquals(1, sessions.state.value.open.size)
    }

    @Test fun correctingAndEmptyingTheFieldLeavesOnlyTheLastText() = bench {
        onUi {
            desk.setManualSecret("a much longer first attempt")
            desk.setManualSecret("")
            assertFalse(desk.hasManualSecret())
            desk.setManualSecret("first")
            desk.discardSecrets()                          // leaving the Desk
            assertFalse(desk.hasManualSecret())
            desk.setManualSecret("shor")
            desk.setManualSecret("short#1")                // a paste over the selection
            press()
        }
        opened(active)
        assertEquals(listOf<String?>("short#1"), server.logins.map { it.password })
    }

    @Test fun longPasswordsArriveWholePastedOrTyped() = bench {
        val passwords = listOf(64, 65, 128, 200).map { length -> String(CharArray(length) { printable[(it * 7 + length) % printable.size] }) }
        assertEquals(listOf(64, 65, 128, 200), passwords.map { it.length })
        for (password in passwords) {
            opened(paste(password))
            opened(connect(password))
        }
        assertEquals(passwords.flatMap { listOf(it, it) }, server.logins.map { it.password })
    }

    /** Extra characters a paste can bring that dots in the field do not show. The server compares them like any other. */
    @Test fun aPastedInvisibleCharacterIsSentAndTheServerRefusesIt() = bench {
        val right = "made-up & right"
        server.accepts = { it == right }
        val pasted = listOf("$right ", " $right", "$right\t", "$right\u00a0", "$right\u200b", "\ufeff$right")
        for (password in pasted) refused(paste(password))
        assertEquals(pasted, server.logins.map { it.password }, "each is sent once, unchanged")
        opened(paste(right))
    }

    @Test fun aPastedLineBreakIsStoppedBeforeTheServer() = bench {
        val right = "made-up & right"
        for (password in listOf("$right\n", "$right\r\n", "$right\r", "made-up\n& right")) {
            onUi {
                desk.setManualSecret(password)
                val trust = desk.manualTrust(server.origin, server.pin)
                assertFalse(desk.connectManual(server.origin, "root@pam", "", passwordLogin = true, observed = server.pin, approval = trust))
            }
            val message = assertNotNull(desk.state.value.formError, "the form says why")
            assertNotEquals(LOGIN_REFUSED, message)
            assertNull(active.state.value.error)
        }
        assertEquals(emptyList(), server.order, "nothing is sent")
        opened(paste(right))
    }

    @Test fun theLateRefusalOfAnOlderAttemptIsNotShownOnTheNewOne() = bench {
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answered = CountDownLatch(1)
        server.accepts = { it != "wrong" }
        server.beforeAnswer = { if (it == "wrong") { asked.countDown(); release.await(20, TimeUnit.SECONDS); answered.countDown() } }
        try {
            connect("wrong")
            assertTrue(asked.await(10, TimeUnit.SECONDS), "the first sign-in is waiting for its answer")
            val second = connect("right")
            opened(second)
            release.countDown()
            assertTrue(answered.await(10, TimeUnit.SECONDS))
            onUi { delay(700) }
            val now = second.state.value
            assertTrue(now.connected)
            assertNull(now.error)
            assertNotNull(now.overview)
            assertSame(second, active)
            assertNull(sessions.state.value.notice)
            assertEquals(listOf("wrong", "right"), server.logins.map { it.password })
        } finally { release.countDown() }
    }
}
