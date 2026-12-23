package local.ringleader.core

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * End-to-end transport and security checks for [LiveAiInventoryService] against a local HTTPS fixture.
 * Handwritten JSON bodies only; no real server, credential, or profile is ever used.
 */
class AiInventoryServiceTest {
    private class Seen(val method: String, val target: String, val authorization: String?)
    private class Reply(val status: Int = 200, val body: String = """{"data":[]}""", val location: String? = null)

    private val fixedNow: Instant = Instant.parse("2026-12-13T10:00:00Z")
    private val secret = "test-only-ai-secret-value"

    private object Tls {
        val pin: String
        val context: SSLContext

        init {
            val dir = Files.createTempDirectory("ringmaster-ai-inv-tls")
            val key = dir.resolve("fixture.p12")
            val executable = if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool"
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-dname", "CN=fixture.invalid", "-storetype", "PKCS12", "-keystore", key.toString(),
                "-storepass", "fixture-only", "-keypass", "fixture-only", "-noprompt",
            ).redirectErrorStream(true).start()
            process.inputStream.readAllBytes()
            check(process.waitFor() == 0)
            val store = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(key).use { load(it, "fixture-only".toCharArray()) }
            }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store, "fixture-only".toCharArray())
            }
            context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            pin = MessageDigest.getInstance("SHA-256")
                .digest(store.getCertificate("fixture").encoded)
                .joinToString("") { "%02x".format(it) }
            Files.deleteIfExists(key)
            Files.deleteIfExists(dir)
        }
    }

    private suspend fun withServer(
        reply: (Seen) -> Reply,
        block: suspend (address: String, pin: String, seen: MutableList<Seen>) -> Unit,
    ) {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Seen>())
        val pool = Executors.newCachedThreadPool()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = pool
        server.httpsConfigurator = HttpsConfigurator(Tls.context)
        server.createContext("/") { exchange ->
            val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val request = Seen(exchange.requestMethod, target, exchange.requestHeaders.getFirst("Authorization"))
            seen += request
            val answer = reply(request)
            val bytes = answer.body.toByteArray(Charsets.UTF_8)
            answer.location?.let { exchange.responseHeaders.add("Location", it) }
            exchange.sendResponseHeaders(answer.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("https://127.0.0.1:${server.address.port}", Tls.pin, seen)
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun connection(address: String, pin: String, kind: String = DIRECT_PVE_KIND) = Connection(
        address = address,
        tokenId = if (kind == PDM_KIND) "fixture@pdm!ai" else "fixture@pve!ai",
        secret = secret,
        fingerprint = pin,
        kind = kind,
    )

    private fun service(readTimeoutMs: Int = 5_000) = LiveAiInventoryService(
        connectTimeoutMs = 3_000,
        readTimeoutMs = readTimeoutMs,
        clock = { fixedNow },
    )

    private fun pveFixture(request: Seen): Reply = when (request.target) {
        "/api2/json/cluster/resources" -> Reply(
            body = """
                {"data":[
                  {"type":"node","node":"pve-1","status":"online","cpu":0.2,"mem":2147483648,"maxmem":8589934592,
                   "disk":1000,"maxdisk":5000,"uptime":3600,"notes":"node-secret","ip":"10.0.0.10"},
                  {"type":"node","node":"pve-2","status":"offline"},
                  {"type":"qemu","vmid":100,"name":"web-01","node":"pve-1","status":"running","template":0,
                   "cpu":0.15,"mem":1073741824,"maxmem":4294967296,"tags":"prod;10.0.0.11","notes":"vm-note"},
                  {"type":"lxc","vmid":101,"name":"cache-01","node":"pve-1","status":"stopped","template":0}
                ]}
            """.trimIndent(),
        )
        "/api2/json/nodes/pve-1/status" -> Reply(
            body = """
                {"data":{
                  "cpu":0.22,"uptime":3605,"pveversion":"pve-manager/8.3.2/deadbeef",
                  "loadavg":["0.10","0.20","0.30"],
                  "memory":{"used":2147483648,"total":8589934592,"free":6442450944},
                  "rootfs":{"used":1000,"total":5000,"free":4000,"avail":3900},
                  "cpuinfo":{"cores":4,"cpus":8,"sockets":1,"model":"Test CPU"},
                  "current-kernel":{"release":"6.8.12-4-pve","sysname":"Linux","version":"v"},
                  "notes":"secret-node-status","ip":"10.0.0.12"
                }}
            """.trimIndent(),
        )
        "/api2/json/nodes/pve-1/qemu/100/status/current" -> Reply(
            body = """
                {"data":{
                  "vmid":100,"name":"web-01","status":"running","cpus":2,"cpu":0.15,
                  "mem":1073741824,"maxmem":4294967296,"disk":999,"maxdisk":34359738368,
                  "uptime":1800,"netin":500,"netout":600,"ha":{"managed":1,"state":"started"},
                  "tags":"secret-tag","notes":"secret-guest-note","ip-addresses":[{"ip-address":"10.0.0.20"}]
                }}
            """.trimIndent(),
        )
        "/api2/json/nodes/pve-1/lxc/101/status/current" -> Reply(
            body = """
                {"data":{
                  "vmid":101,"name":"cache-01","status":"stopped","cpus":1,
                  "maxmem":536870912,"disk":2048,"maxdisk":8589934592,"uptime":0
                }}
            """.trimIndent(),
        )
        else -> Reply(404)
    }

    private fun pdmFixture(request: Seen): Reply = when (request.target) {
        "/api2/json/resources/list?max-age=0" -> Reply(
            body = """
                {"data":[
                  {"remote":"site-a","resources":[
                    {"type":"pve-node","node":"pve-1","status":"online","cpu":0.1,"mem":1000,"maxmem":4000,"uptime":1200},
                    {"type":"pve-node","node":"pve-off","status":"offline"},
                    {"type":"pve-qemu","vmid":100,"name":"alpha-vm","node":"pve-1","status":"running","template":false,
                     "cpu":0.25,"mem":500,"maxmem":2000,"tags":["a-tag"],"notes":"a-secret"},
                    {"type":"pve-lxc","vmid":101,"name":"alpha-ct","node":"pve-1","status":"running","template":false}
                  ]},
                  {"remote":"site-b","resources":[
                    {"type":"pve-node","node":"pve-1","status":"online","cpu":0.3,"mem":2000,"maxmem":8000,"uptime":2400},
                    {"type":"pve-qemu","vmid":100,"name":"beta-vm","node":"pve-1","status":"stopped","template":false}
                  ]},
                  {"remote":"site-down","error":"connect https://192.168.50.9:8006 failed: token=$secret"}
                ]}
            """.trimIndent(),
        )
        "/api2/json/pve/remotes/site-a/nodes/pve-1/status" -> Reply(
            body = """
                {"data":{
                  "cpu":0.11,"uptime":1205,"pveversion":"pve-manager/8.3.2/sitea",
                  "memory":{"used":1000,"total":4000,"free":3000},
                  "rootfs":{"used":500,"total":2500,"free":2000,"avail":1900}
                }}
            """.trimIndent(),
        )
        "/api2/json/pve/remotes/site-a/qemu/100/status?node=pve-1" -> Reply(
            body = """{"data":{"vmid":100,"name":"alpha-vm","status":"running","cpus":2,"mem":500,"maxmem":2000,"uptime":300}}""",
        )
        "/api2/json/pve/remotes/site-a/lxc/101/status?node=pve-1" -> Reply(
            body = """{"data":{"vmid":101,"name":"alpha-ct","status":"running","cpus":1,"disk":1024,"maxdisk":4096,"uptime":400}}""",
        )
        "/api2/json/pve/remotes/site-b/qemu/100/status?node=pve-1" -> Reply(
            body = """{"data":{"vmid":100,"name":"beta-vm","status":"stopped","cpus":4,"maxmem":4096}}""",
        )
        else -> Reply(404)
    }

    @Test fun pveOperationsUseExactGetPathsAndStripPlantedSecrets() = runBlocking {
        withServer(::pveFixture) { address, pin, seen ->
            connection(address, pin, DIRECT_PVE_KIND).use { conn ->
                val svc = service()
                val nodes = assertIs<AiInventoryResult.Ok<AiNodeList>>(svc.nodes(conn))
                assertEquals(fixedNow, nodes.readAt)
                assertEquals(listOf("pve-1", "pve-2"), nodes.value.nodes.map { it.name })
                assertEquals(true, nodes.value.nodes[0].online)
                assertEquals(false, nodes.value.nodes[1].online)
                assertNull(nodes.value.nodes[1].cpuPercent)

                val guests = assertIs<AiInventoryResult.Ok<AiGuestList>>(
                    svc.guests(conn, AiGuestFilters(state = AiGuestState.Running, name = "WEB")),
                )
                assertEquals(listOf(100), guests.value.guests.map { it.vmid })

                val onlineNode = assertIs<AiInventoryResult.Ok<AiNodeDetail>>(svc.nodeStatus(conn, "pve-1"))
                assertEquals("pve-manager/8.3.2/deadbeef", onlineNode.value.pveVersion)
                assertEquals("6.8.12-4-pve", onlineNode.value.kernelVersion)
                assertEquals(listOf(0.10, 0.20, 0.30), onlineNode.value.loadAverage)

                val offlineNode = assertIs<AiInventoryResult.Ok<AiNodeDetail>>(svc.nodeStatus(conn, "pve-2"))
                assertEquals(false, offlineNode.value.online)
                assertNull(offlineNode.value.pveVersion)

                val vm = assertIs<AiInventoryResult.Ok<AiGuestDetail>>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1"))
                assertEquals("web-01", vm.value.name)
                assertNull(vm.value.diskUsedBytes)
                assertEquals("started", vm.value.haState)

                val ct = assertIs<AiInventoryResult.Ok<AiGuestDetail>>(svc.guestStatus(conn, AiGuestKind.Lxc, 101, "pve-1"))
                assertEquals(2048L, ct.value.diskUsedBytes)

                val allText = listOf(nodes, guests, onlineNode, offlineNode, vm, ct).joinToString()
                val plantedValues = listOf(
                    "node-secret", "10.0.0.10", "10.0.0.11", "vm-note", "secret-node-status",
                    "10.0.0.12", "secret-tag", "secret-guest-note", "10.0.0.20", secret,
                )
                for (planted in plantedValues) {
                    assertFalse(allText.contains(planted), "Planted value leaked: $planted")
                }
            }
            assertEquals(
                listOf(
                    "/api2/json/cluster/resources",
                    "/api2/json/cluster/resources",
                    "/api2/json/cluster/resources",
                    "/api2/json/nodes/pve-1/status",
                    "/api2/json/cluster/resources",
                    "/api2/json/cluster/resources",
                    "/api2/json/nodes/pve-1/qemu/100/status/current",
                    "/api2/json/cluster/resources",
                    "/api2/json/nodes/pve-1/lxc/101/status/current",
                ),
                seen.map { it.target },
            )
            assertTrue(seen.all { it.method == "GET" })
            assertTrue(seen.all { it.authorization == "PVEAPIToken=fixture@pve!ai=$secret" })
            assertTrue(seen.none { it.target.contains(secret) })
        }
    }

    @Test fun pdmOperationsUseExactGetPathsSeparateSameVmidAndNameMissingRemotes() = runBlocking {
        withServer(::pdmFixture) { address, pin, seen ->
            connection(address, pin, PDM_KIND).use { conn ->
                val svc = service()
                val nodes = assertIs<AiInventoryResult.Ok<AiNodeList>>(svc.nodes(conn))
                assertEquals(
                    listOf("site-a" to "pve-1", "site-a" to "pve-off", "site-b" to "pve-1"),
                    nodes.value.nodes.map { it.remote to it.name },
                )
                assertEquals(listOf("site-down"), nodes.value.missingRemotes)

                val guests = assertIs<AiInventoryResult.Ok<AiGuestList>>(svc.guests(conn))
                assertEquals(
                    listOf("site-a" to "alpha-vm", "site-a" to "alpha-ct", "site-b" to "beta-vm"),
                    guests.value.guests.map { it.remote to it.name },
                )
                assertEquals(listOf("site-down"), guests.value.missingRemotes)

                val nodeDetail = assertIs<AiInventoryResult.Ok<AiNodeDetail>>(svc.nodeStatus(conn, "pve-1", "site-a"))
                assertEquals("site-a", nodeDetail.value.remote)
                assertEquals("pve-manager/8.3.2/sitea", nodeDetail.value.pveVersion)

                val offlineDetail = assertIs<AiInventoryResult.Ok<AiNodeDetail>>(svc.nodeStatus(conn, "pve-off", "site-a"))
                assertEquals(false, offlineDetail.value.online)
                assertNull(offlineDetail.value.rootUsedBytes)

                // Same VMID 100 on two PDM remotes never mixes.
                val vmA = assertIs<AiInventoryResult.Ok<AiGuestDetail>>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1", "site-a"))
                val vmB = assertIs<AiInventoryResult.Ok<AiGuestDetail>>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1", "site-b"))
                val ctA = assertIs<AiInventoryResult.Ok<AiGuestDetail>>(svc.guestStatus(conn, AiGuestKind.Lxc, 101, "pve-1", "site-a"))
                assertEquals("alpha-vm", vmA.value.name)
                assertEquals("site-a", vmA.value.remote)
                assertEquals("beta-vm", vmB.value.name)
                assertEquals("site-b", vmB.value.remote)
                assertEquals(1024L, ctA.value.diskUsedBytes)

                // Targeting an unreachable PDM remote returns SERVER_UNREACHABLE without calling status.
                val downNode = assertIs<AiInventoryResult.Failed>(svc.nodeStatus(conn, "pve-1", "site-down"))
                assertEquals(AiInventoryFailure.SERVER_UNREACHABLE, downNode.failure)
                val downGuest = assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1", "site-down"))
                assertEquals(AiInventoryFailure.SERVER_UNREACHABLE, downGuest.failure)

                val allText = listOf(nodes, guests, nodeDetail, offlineDetail, vmA, vmB, ctA, downNode, downGuest).joinToString()
                for (leaked in listOf("192.168.50.9", secret, "a-tag", "a-secret")) {
                    assertFalse(allText.contains(leaked), "Planted value leaked: $leaked")
                }
            }
            assertEquals(
                listOf(
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/pve/remotes/site-a/nodes/pve-1/status",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/pve/remotes/site-a/qemu/100/status?node=pve-1",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/pve/remotes/site-b/qemu/100/status?node=pve-1",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/pve/remotes/site-a/lxc/101/status?node=pve-1",
                    "/api2/json/resources/list?max-age=0",
                    "/api2/json/resources/list?max-age=0",
                ),
                seen.map { it.target },
            )
            assertTrue(seen.all { it.method == "GET" })
            assertTrue(seen.all { it.authorization == "PDMAPIToken=fixture@pdm!ai:$secret" })
            assertTrue(seen.none { it.target.contains("/version") || it.target.contains("/remotes/remote") })
        }
    }

    @Test fun missingOrMismatchedIdentityReturnsNotFound() = runBlocking {
        withServer({ req ->
            when (req.target) {
                "/api2/json/cluster/resources" -> pveFixture(req)
                "/api2/json/nodes/pve-1/qemu/100/status/current" ->
                    Reply(body = """{"data":{"vmid":999,"name":"wrong","status":"running"}}""")
                "/api2/json/nodes/pve-1/status" ->
                    Reply(body = """{"data":{"node":"other-node","uptime":10}}""")
                else -> Reply(404)
            }
        }) { address, pin, seen ->
            connection(address, pin, DIRECT_PVE_KIND).use { conn ->
                val svc = service()
                // Node not in connection -> NOT_FOUND, no status call.
                assertEquals(
                    AiInventoryFailure.NOT_FOUND,
                    assertIs<AiInventoryResult.Failed>(svc.nodeStatus(conn, "no-such-node")).failure,
                )
                // Wrong kind for VMID 100 (it is qemu, not lxc) -> NOT_FOUND, no status call.
                assertEquals(
                    AiInventoryFailure.NOT_FOUND,
                    assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Lxc, 100, "pve-1")).failure,
                )
                // Wrong node for VMID 100 (it is on pve-1, not pve-2) -> NOT_FOUND, no status call.
                assertEquals(
                    AiInventoryFailure.NOT_FOUND,
                    assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-2")).failure,
                )
                // Server answers with wrong vmid (999 instead of 100) -> NOT_FOUND.
                assertEquals(
                    AiInventoryFailure.NOT_FOUND,
                    assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1")).failure,
                )
                // Server answers with wrong node identity -> NOT_FOUND.
                assertEquals(
                    AiInventoryFailure.NOT_FOUND,
                    assertIs<AiInventoryResult.Failed>(svc.nodeStatus(conn, "pve-1")).failure,
                )
            }
            assertTrue(seen.none { it.target.contains("no-such-node") })
            assertTrue(seen.none { it.target.contains("/lxc/100/") })
            assertTrue(seen.none { it.target.contains("/nodes/pve-2/") })
        }
    }

    @Test fun wrongPinAndUnpinnedSelfSignedStopBeforeTokenIsSent() = runBlocking {
        withServer(::pveFixture) { address, _, seen ->
            val svc = service()
            for (kind in listOf(DIRECT_PVE_KIND, PDM_KIND)) {
                for (badPin in listOf("00".repeat(32), "")) {
                    connection(address, badPin, kind).use { conn ->
                        val remote = if (kind == PDM_KIND) "site-a" else null
                        assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodes(conn)).failure)
                        assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.guests(conn)).failure)
                        assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(conn, "pve-1", remote)).failure)
                        assertEquals(
                            AiInventoryFailure.REFUSED,
                            assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1", remote)).failure,
                        )
                    }
                }
            }
            assertTrue(seen.isEmpty(), "Wrong or missing pin must stop TLS handshake before sending the token")
        }
    }

    @Test fun hostilePathSegmentsBadRemotePresenceAndPasswordLoginsAreRefusedBeforeHttp() = runBlocking {
        withServer(::pveFixture) { address, pin, seen ->
            val svc = service()
            val badSegments = listOf("..", ".", "a/b", "a%2Fb", "a%2e%2e", "a..b", "bad name", "bad\nline", "")
            connection(address, pin, DIRECT_PVE_KIND).use { pve ->
                for (seg in badSegments) {
                    assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(pve, seg)).failure)
                    assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.guestStatus(pve, AiGuestKind.Qemu, 100, seg)).failure)
                }
                // Non-null remote on direct PVE, out-of-range vmid -> refused before HTTP.
                assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(pve, "pve-1", "site-a")).failure)
                assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.guestStatus(pve, AiGuestKind.Qemu, 99, "pve-1")).failure)
                assertEquals(
                    AiInventoryFailure.REFUSED,
                    assertIs<AiInventoryResult.Failed>(svc.guestStatus(pve, AiGuestKind.Qemu, 1_000_000_000, "pve-1")).failure,
                )
            }
            connection(address, pin, PDM_KIND).use { pdm ->
                for (seg in badSegments) {
                    assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(pdm, seg, "site-a")).failure)
                    assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(pdm, "pve-1", seg)).failure)
                    assertEquals(
                        AiInventoryFailure.REFUSED,
                        assertIs<AiInventoryResult.Failed>(svc.guestStatus(pdm, AiGuestKind.Qemu, 100, "pve-1", seg)).failure,
                    )
                    assertEquals(
                        AiInventoryFailure.REFUSED,
                        assertIs<AiInventoryResult.Failed>(svc.guestStatus(pdm, AiGuestKind.Qemu, 100, seg, "site-a")).failure,
                    )
                }
                // Missing remote on PDM -> refused before HTTP.
                assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodeStatus(pdm, "pve-1", null)).failure)
                assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.guestStatus(pdm, AiGuestKind.Qemu, 100, "pve-1", null)).failure)
            }
            // Password login and closed connection -> refused before HTTP.
            Connection(address, "root@pam", secret, pin, DIRECT_PVE_KIND).use { pw ->
                assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodes(pw)).failure)
            }
            val closed = connection(address, pin, DIRECT_PVE_KIND)
            closed.close()
            assertEquals(AiInventoryFailure.REFUSED, assertIs<AiInventoryResult.Failed>(svc.nodes(closed)).failure)

            // ProxmoxTransport.pdm also enforces the strict allow-list before HTTP.
            val transport = ProxmoxTransport()
            for (badPath in listOf(
                "/api2/json/pve/remotes/site-a/qemu/100/config",
                "/api2/json/pve/remotes/../nodes/pve-1/status",
                "/api2/json/pve/remotes/site%2Fa/nodes/pve-1/status",
                "/api2/json/pve/remotes/site-a/nodes/pve-1/status?x=1",
            )) {
                assertFailsWith<IllegalArgumentException>(badPath) {
                    transport.pdm(address, "fixture@pdm!ai", secret, pin, badPath)
                }
            }
            assertTrue(seen.isEmpty(), "All invalid inputs must stop before any HTTP request")
        }
    }

    @Test fun hostileNamesStayInsideTheirFieldAndOversizedOrMalformedAnswersFailCleanly() = runBlocking {
        val hostileName = "vm\n\"injected\":true\u202E\u200B\u0000\u001B[31m" + "x".repeat(120)
        val encodedHostile = kotlinx.serialization.json.JsonPrimitive(hostileName)
        withServer({ req ->
            when (req.target) {
                "/api2/json/cluster/resources" -> Reply(
                    body = """{"data":[{"type":"node","node":"pve-1","status":"online"},""" +
                        """{"type":"qemu","vmid":100,"name":$encodedHostile,"node":"pve-1","status":"running"}]}""",
                )
                "/api2/json/nodes/pve-1/status" ->
                    // Exceeds ANSWER_LIMIT_DEFAULT (4 MiB) by 1 byte.
                    Reply(body = """{"data":{"pveversion":"${"a".repeat(ANSWER_LIMIT_DEFAULT + 1)}"}}""")
                "/api2/json/nodes/pve-1/qemu/100/status/current" ->
                    Reply(body = "{not valid json")
                else -> Reply(404)
            }
        }) { address, pin, _ ->
            connection(address, pin, DIRECT_PVE_KIND).use { conn ->
                val svc = service()
                val guests = assertIs<AiInventoryResult.Ok<AiGuestList>>(svc.guests(conn))
                val name = guests.value.guests.single().name!!
                assertEquals(AI_NAME_MAX_LENGTH, name.length)
                assertTrue(name.none { it.isISOControl() || it == '\u202E' || it == '\u200B' })
                assertTrue(name.startsWith("vm\"injected\":true[31m"))

                val oversized = assertIs<AiInventoryResult.Failed>(svc.nodeStatus(conn, "pve-1"))
                assertEquals(AiInventoryFailure.ANSWER_NOT_UNDERSTOOD, oversized.failure)

                val malformed = assertIs<AiInventoryResult.Failed>(svc.guestStatus(conn, AiGuestKind.Qemu, 100, "pve-1"))
                assertEquals(AiInventoryFailure.ANSWER_NOT_UNDERSTOOD, malformed.failure)
            }
        }
    }

    @Test fun fixedFailureMappingNeverLeaksUrlTokenOrExceptionText() = runBlocking {
        val svc = service(readTimeoutMs = 500)
        val cases = listOf(
            401 to AiInventoryFailure.REFUSED,
            403 to AiInventoryFailure.REFUSED,
            400 to AiInventoryFailure.REFUSED,
            302 to AiInventoryFailure.REFUSED,
            404 to AiInventoryFailure.NOT_FOUND,
            500 to AiInventoryFailure.SERVER_UNREACHABLE,
            503 to AiInventoryFailure.SERVER_UNREACHABLE,
        )
        for ((status, expected) in cases) {
            withServer({ Reply(status, location = "https://127.0.0.1:1/stolen") }) { address, pin, seen ->
                connection(address, pin, DIRECT_PVE_KIND).use { conn ->
                    val result = assertIs<AiInventoryResult.Failed>(svc.nodes(conn))
                    assertEquals(expected, result.failure, "HTTP $status")
                    val text = result.toString() + " " + result.failure.summary
                    assertFalse(text.contains("127.0.0.1"))
                    assertFalse(text.contains("fixture@pve!ai"))
                    assertFalse(text.contains(secret))
                    assertFalse(text.contains("Exception"))
                }
                assertTrue(seen.none { it.target.contains("stolen") })
            }
        }

        // Closed local port -> SERVER_UNREACHABLE with no address/exception leakage.
        val closedPort = ServerSocket(0).use { it.localPort }
        val unreachableAddr = "https://127.0.0.1:$closedPort"
        connection(unreachableAddr, Tls.pin, DIRECT_PVE_KIND).use { conn ->
            val failed = assertIs<AiInventoryResult.Failed>(svc.nodes(conn))
            assertEquals(AiInventoryFailure.SERVER_UNREACHABLE, failed.failure)
            assertFalse(failed.toString().contains(closedPort.toString()))
            assertFalse(failed.failure.summary.contains("127.0.0.1"))
        }
    }

    @Test fun coroutineCancellationStopsWaitingPromptlyAndNeverBecomesAResult() = runBlocking {
        val requestArrived = CompletableDeferred<Unit>()
        val releaseServer = CountDownLatch(1)
        withServer({
            requestArrived.complete(Unit)
            releaseServer.await(15, TimeUnit.SECONDS)
            Reply(body = """{"data":[]}""")
        }) { address, pin, seen ->
            connection(address, pin, DIRECT_PVE_KIND).use { conn ->
                val svc = service(readTimeoutMs = 15_000)
                val outcome = AtomicReference<Any?>()
                val job = launch(Dispatchers.Default) {
                    try {
                        outcome.set(svc.nodes(conn))
                    } catch (cancelled: CancellationException) {
                        outcome.set(cancelled)
                        throw cancelled
                    }
                }
                withTimeout(5_000) { requestArrived.await() }
                val cancelStartedAt = System.nanoTime()
                job.cancelAndJoin()
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartedAt)
                releaseServer.countDown()

                assertIs<CancellationException>(outcome.get())
                assertTrue(elapsedMs < 3_000L, "Expected prompt cancellation, took ${elapsedMs}ms")

                // Pre-cancelled coroutine throws CancellationException before sending any request.
                val beforeCount = seen.size
                val deferred = async {
                    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                    svc.nodes(conn)
                }
                assertFailsWith<CancellationException> { deferred.await() }
                assertEquals(beforeCount, seen.size)
            }
        }
    }

    @Test fun serviceInterfaceCanBeFaked() = runBlocking {
        val fake = object : AiInventoryService {
            override suspend fun nodes(connection: Connection) = AiInventoryResult.Ok(
                AiNodeList(listOf(AiNodeSummary("fake-node", null, true, 12.0, 100L, 1000L, 60L)), 0),
                fixedNow,
            )

            override suspend fun guests(connection: Connection, filters: AiGuestFilters) = AiInventoryResult.Ok(
                AiGuestList(emptyList(), 0),
                fixedNow,
            )

            override suspend fun nodeStatus(connection: Connection, node: String, remote: String?) =
                AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)

            override suspend fun guestStatus(
                connection: Connection,
                kind: AiGuestKind,
                vmid: Int,
                node: String,
                remote: String?,
            ) = AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
        }
        connection("https://pve.example.test:8006", Tls.pin).use { conn ->
            val result = assertIs<AiInventoryResult.Ok<AiNodeList>>(fake.nodes(conn))
            assertEquals("fake-node", result.value.nodes.single().name)
            assertEquals(AiInventoryFailure.NOT_FOUND, assertIs<AiInventoryResult.Failed>(fake.nodeStatus(conn, "x")).failure)
        }
    }
}
