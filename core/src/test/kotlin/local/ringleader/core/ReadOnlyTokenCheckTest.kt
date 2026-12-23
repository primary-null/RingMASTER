package local.ringleader.core

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure parser and local HTTPS transport checks for strict read-only API token validation.
 * Bodies are handwritten fixtures matching `GET /api2/json/access/permissions` for PVE and PDM.
 */
class ReadOnlyTokenCheckTest {
    private class Seen(val method: String, val target: String, val authorization: String?)
    private class Reply(val status: Int = 200, val body: String = """{"data":{}}""", val location: String? = null)

    private object Tls {
        val pin: String
        val context: SSLContext

        init {
            val dir = Files.createTempDirectory("ringmaster-ro-token-tls")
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
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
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
        }
    }

    private val pveAuditorFields = PVE_READ_ONLY_PRIVILEGES.joinToString(",") { "\"$it\":1" }
    private val pveAuditorBody = """{"data":{"/":{$pveAuditorFields},"/access":{$pveAuditorFields},"/nodes":{$pveAuditorFields},""" +
        """"/pool":{$pveAuditorFields},"/sdn":{$pveAuditorFields},"/storage":{$pveAuditorFields},"/vms":{$pveAuditorFields}}}"""

    private val pdmAuditorFields = PDM_READ_ONLY_PRIVILEGES.joinToString(",") { "\"$it\":true" }
    private val pdmAuditorBody = """{"data":{"/":{$pdmAuditorFields},"/access":{$pdmAuditorFields},"/resource":{$pdmAuditorFields}}}"""

    private val sentinelSecret = "fixture-super-secret-9f3a8c"
    private val pveTokenId = "ai-reader@pve!mcp-only"
    private val pdmTokenId = "ai-reader@pdm!mcp-only"

    private fun assertPlainOneSentence(result: ReadOnlyTokenCheck, vararg forbidden: String) {
        val text = readOnlyTokenMessage(result)
        assertEquals(result.summary, text)
        assertTrue(text.isNotBlank(), "Message should not be blank")
        assertTrue(text.endsWith("."), "Message should end with a period: $text")
        assertFalse('\n' in text || '\r' in text, "Message should be one line: $text")
        assertFalse(". " in text, "Message should be one sentence: $text")
        assertFalse("https://" in text || "http://" in text, "Message must not contain a URL: $text")
        val combined = "$text\n$result"
        for (secret in forbidden) {
            assertFalse(secret in combined, "Result leaked sensitive text '$secret': $combined")
        }
    }

    // ---- pure function: allowed auditor roles ----

    @Test fun auditorRolesOfBothKindsPass() {
        val pve = checkReadOnlyPermissions(pveAuditorBody, DIRECT_PVE_KIND)
        assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, pve)
        assertTrue(pve.allowed)
        assertPlainOneSentence(pve)

        val pdm = checkReadOnlyPermissions(pdmAuditorBody, PDM_KIND)
        assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, pdm)
        assertTrue(pdm.allowed)
        assertPlainOneSentence(pdm)

        // Propagate 0, 1, false, and true are all valid flags for allowed privileges.
        val mixedPve = """{"data":{"/":{"VM.Audit":0,"Sys.Audit":1,"Datastore.Audit":false,"SDN.Audit":true},"/vms":{}}}"""
        assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, checkReadOnlyPermissions(mixedPve, DIRECT_PVE_KIND))

        val mixedPdm = """{"data":{"/":{"System.Audit":0,"Resource.Audit":1,"Access.Audit":false}}}"""
        assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, checkReadOnlyPermissions(mixedPdm, PDM_KIND))
    }

    // ---- pure function: extra privileges ----

    @Test fun everySingleExtraPvePrivilegeRefuses() {
        val extras = (PVE_PRIVILEGES - PVE_READ_ONLY_PRIVILEGES) + LEGACY_PRIVILEGES + PDM_READ_ONLY_PRIVILEGES
        assertTrue(extras.size >= 40)
        for (extra in extras) {
            val body = """{"data":{"/":{$pveAuditorFields,"$extra":1}}}"""
            val verdict = checkReadOnlyPermissions(body, DIRECT_PVE_KIND)
            val refused = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(verdict, "PVE should refuse $extra")
            assertFalse(refused.allowed)
            assertEquals(listOf(extra), refused.privileges)
            assertEquals(0, refused.omitted)
            assertPlainOneSentence(refused)
            assertTrue(extra in refused.summary)
        }
    }

    @Test fun everySingleExtraPdmPrivilegeRefuses() {
        val extras = listOf(
            "System.Modify",
            "Resource.Modify",
            "Access.Modify",
            "Remote.Audit",
            "Remote.Modify",
            "Realm.Allocate",
            "Permissions.Modify",
        ) + PVE_READ_ONLY_PRIVILEGES
        for (extra in extras) {
            val body = """{"data":{"/":{$pdmAuditorFields,"$extra":true}}}"""
            val verdict = checkReadOnlyPermissions(body, PDM_KIND)
            val refused = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(verdict, "PDM should refuse $extra")
            assertFalse(refused.allowed)
            assertEquals(listOf(extra), refused.privileges)
            assertEquals(0, refused.omitted)
            assertPlainOneSentence(refused)
            assertTrue(extra in refused.summary)
        }
    }

    @Test fun writePrivilegeOnDeepPathOrWithPropagateZeroRefuses() {
        val deepPve = """{"data":{"/":{$pveAuditorFields},"/nodes/pve1/qemu/100/snapshots/s1/deep/path":{"VM.PowerMgmt":0}}}"""
        val pveVerdict = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions(deepPve, DIRECT_PVE_KIND),
        )
        assertEquals(listOf("VM.PowerMgmt"), pveVerdict.privileges)
        assertPlainOneSentence(pveVerdict)

        val propZeroPve = """{"data":{"/":{"VM.Audit":1,"Sys.Modify":false}}}"""
        val propZeroVerdict = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions(propZeroPve, DIRECT_PVE_KIND),
        )
        assertEquals(listOf("Sys.Modify"), propZeroVerdict.privileges)

        val deepPdm = """{"data":{"/":{$pdmAuditorFields},"/resource/prod/node/pve1/qemu/100/extra":{"Resource.Modify":false}}}"""
        val pdmVerdict = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions(deepPdm, PDM_KIND),
        )
        assertEquals(listOf("Resource.Modify"), pdmVerdict.privileges)

        val propZeroPdm = """{"data":{"/":{"System.Audit":1,"Access.Modify":0}}}"""
        val pdmZeroVerdict = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions(propZeroPdm, PDM_KIND),
        )
        assertEquals(listOf("Access.Modify"), pdmZeroVerdict.privileges)
    }

    @Test fun unknownPrivilegesRefuseAndAreBoundedInCountAndLength() {
        // Names that parsePermissions would drop ("junk", "Admin") must still be refused here.
        for (unknown in listOf("junk", "Admin", "Future.Write", "vm.audit", "VM.audit", "system.audit")) {
            val body = """{"data":{"/":{"VM.Audit":1,"$unknown":1}}}"""
            val refused = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
                checkReadOnlyPermissions(body, DIRECT_PVE_KIND),
                "Unknown name '$unknown' must refuse",
            )
            assertEquals(listOf(unknown), refused.privileges)
        }

        // Count limit + deterministic sort + omitted count.
        val manyExtras = (1..12).joinToString(",") { "\"Extra.Priv%02d\":1".format(it) }
        val many = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions("""{"data":{"/":{"VM.Audit":1,$manyExtras}}}""", DIRECT_PVE_KIND),
        )
        assertEquals(READ_ONLY_MAX_OFFENDING_NAMES, many.privileges.size)
        assertEquals(12 - READ_ONLY_MAX_OFFENDING_NAMES, many.omitted)
        assertTrue("and 7 more" in many.summary)
        assertPlainOneSentence(many)

        // Length limit on an oversized unknown privilege name.
        val longName = "Future." + "a".repeat(200)
        val longVerdict = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
            checkReadOnlyPermissions("""{"data":{"/":{"VM.Audit":1,"$longName":1}}}""", DIRECT_PVE_KIND),
        )
        assertEquals(1, longVerdict.privileges.size)
        assertEquals(READ_ONLY_MAX_PRIVILEGE_LENGTH, longVerdict.privileges.single().length)
        assertTrue(longVerdict.privileges.single().endsWith("..."))
        assertPlainOneSentence(longVerdict)
    }

    // ---- pure function: empty, malformed, duplicate keys, unexpected types, oversized ----

    @Test fun emptyPermissionMapsRefuseAsNoPermissions() {
        for (kind in listOf(DIRECT_PVE_KIND, PDM_KIND)) {
            for (body in listOf("""{"data":{}}""", """{"data":{"/":{}}}""", """{"data":{"/":{},"\/vms":{}}}""")) {
                val verdict = checkReadOnlyPermissions(body, kind)
                assertEquals(ReadOnlyPermissionsVerdict.NoPermissions, verdict, "$kind $body")
                assertFalse(verdict.allowed)
                assertPlainOneSentence(verdict)
            }
        }
    }

    @Test fun quotedPropagateFlagsAreReadAndNeverHideAWritePrivilege() {
        for (flag in listOf("\"1\"", "\"0\"", "\"\"")) {
            val audit = """{"data":{"/":{"VM.Audit":$flag,"Sys.Audit":1}}}"""
            assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, checkReadOnlyPermissions(audit, DIRECT_PVE_KIND))
            val write = """{"data":{"/":{"VM.Audit":1},"/vms/100":{"VM.PowerMgmt":$flag}}}"""
            assertEquals(ReadOnlyPermissionsVerdict.ExcessPrivileges(listOf("VM.PowerMgmt")), checkReadOnlyPermissions(write, DIRECT_PVE_KIND))
        }
    }

    @Test fun malformedShapesDuplicateKeysAndUnexpectedValueTypesRefuse() {
        val invalidBodies = listOf(
            "",
            "   ",
            "not json",
            "{}",
            """{"data":[]}""",
            """{"data":null}""",
            """{"data":"ok"}""",
            """{"data":1}""",
            """{"data":{"/":[]}}""",
            """{"data":{"/":null}}""",
            """{"data":{"/":"VM.Audit"}}""",
            """{"data":{"/":{"VM.Audit":1}},"extra":1}""",
            """{"data":{"/":{"VM.Audit":1}}} trailing""",
            """{"data":{"/":{"VM.Audit":1,}}}""",
            """{"data":{"/":{"VM.Audit":1},}}""",
            """{"data":{"no-leading-slash":{"VM.Audit":1}}}""",
            """{"data":{"/":{"":1}}}""",
            """{"data":{"/":{"VM.Audit\nfake":1}}}""",
            """{"data":{"/":{"VM.Audit ":1}}}""",
            // Duplicate keys at every level, including unicode escapes and hidden write privileges.
            """{"data":{"/":{"VM.PowerMgmt":1}},"data":{"/":{"VM.Audit":1}}}""",
            """{"data":{"/":{"VM.PowerMgmt":1},"/":{"VM.Audit":1}}}""",
            """{"data":{"/":{"VM.PowerMgmt":1},"\u002f":{"VM.Audit":1}}}""",
            """{"data":{"/":{"VM.Audit":1,"VM.Audit":0}}}""",
            """{"data":{"/":{"VM.Audit":1,"VM.\u0041udit":1}}}""",
            // Unexpected propagate flag value types.
            """{"data":{"/":{"VM.Audit":"2"}}}""",
            """{"data":{"/":{"VM.Audit":"10"}}}""",
            """{"data":{"/":{"VM.Audit":"true"}}}""",
            """{"data":{"/":{"VM.Audit":null}}}""",
            """{"data":{"/":{"VM.Audit":2}}}""",
            """{"data":{"/":{"VM.Audit":-1}}}""",
            """{"data":{"/":{"VM.Audit":1.0}}}""",
            """{"data":{"/":{"VM.Audit":0.0}}}""",
            """{"data":{"/":{"VM.Audit":1e0}}}""",
            """{"data":{"/":{"VM.Audit":[]}}}""",
            """{"data":{"/":{"VM.Audit":{}}}}""",
            // Valid privilege alongside malformed sibling path must still be rejected.
            """{"data":{"/":{"VM.PowerMgmt":1},"/vms":"bad"}}""",
            // Non-JSON whitespace.
            "{\"data\":\u00A0{\"/\":{\"VM.Audit\":1}}}",
        )
        for (body in invalidBodies) {
            val verdict = checkReadOnlyPermissions(body, DIRECT_PVE_KIND)
            assertEquals(ReadOnlyPermissionsVerdict.InvalidAnswer, verdict, "Should refuse: $body")
            assertFalse(verdict.allowed)
            assertPlainOneSentence(verdict)
        }
        assertEquals(
            ReadOnlyPermissionsVerdict.InvalidAnswer,
            checkReadOnlyPermissions(pveAuditorBody, "unknownKind"),
        )
    }

    @Test fun oversizedBodiesAndCountsRefuse() {
        val oversized = "{\"data\":{\"/\":{\"VM.Audit\":1}}" + " ".repeat(READ_ONLY_PERMISSIONS_MAX_BYTES) + "}"
        assertEquals(
            ReadOnlyPermissionsVerdict.InvalidAnswer,
            checkReadOnlyPermissions(oversized, DIRECT_PVE_KIND),
        )

        val tooManyPaths = (1..(READ_ONLY_MAX_PATHS + 1)).joinToString(",") { "\"/vms/$it\":{\"VM.Audit\":0}" }
        assertEquals(
            ReadOnlyPermissionsVerdict.InvalidAnswer,
            checkReadOnlyPermissions("""{"data":{$tooManyPaths}}""", DIRECT_PVE_KIND),
        )

        val tooManyPrivs = (1..(READ_ONLY_MAX_PRIVILEGES_PER_PATH + 1)).joinToString(",") { "\"P.$it\":1" }
        assertEquals(
            ReadOnlyPermissionsVerdict.InvalidAnswer,
            checkReadOnlyPermissions("""{"data":{"/":{$tooManyPrivs}}}""", DIRECT_PVE_KIND),
        )
    }

    // ---- gateway: local HTTPS transport checks ----

    @Test fun aStalledServerDoesNotHoldUpACancelledCheck() = runBlocking {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            Connection("https://127.0.0.1:${silent.localPort}", pveTokenId, sentinelSecret, "a".repeat(64), DIRECT_PVE_KIND).use { connection ->
                val started = System.nanoTime()
                val result = kotlinx.coroutines.withTimeoutOrNull(200) { LiveReadOnlyTokenGateway().check(connection) }
                assertEquals(null, result)
                assertTrue(System.nanoTime() - started < 5_000_000_000L)
            }
        }
    }

    @Test fun gatewaySendsExactlyOneGetForPveAndPdmAuditorTokens() = runBlocking {
        withServer({ Reply(body = pveAuditorBody) }) { address, pin, seen ->
            Connection(address, pveTokenId, sentinelSecret, pin, DIRECT_PVE_KIND).use { connection ->
                val result = LiveReadOnlyTokenGateway().check(connection)
                assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, result)
                assertTrue(result.allowed)
                assertPlainOneSentence(result, sentinelSecret, pveTokenId, address)
            }
            assertEquals(1, seen.size)
            assertEquals("GET", seen.single().method)
            assertEquals(PERMISSIONS_PATH, seen.single().target)
            assertEquals("PVEAPIToken=$pveTokenId=$sentinelSecret", seen.single().authorization)
        }

        withServer({ Reply(body = pdmAuditorBody) }) { address, pin, seen ->
            Connection(address, pdmTokenId, sentinelSecret, pin, PDM_KIND).use { connection ->
                val result = LiveReadOnlyTokenGateway().check(connection)
                assertEquals(ReadOnlyPermissionsVerdict.ReadOnly, result)
                assertTrue(result.allowed)
                assertPlainOneSentence(result, sentinelSecret, pdmTokenId, address)
            }
            assertEquals(1, seen.size)
            assertEquals("GET", seen.single().method)
            assertEquals(PERMISSIONS_PATH, seen.single().target)
            assertEquals("PDMAPIToken=$pdmTokenId:$sentinelSecret", seen.single().authorization)
        }
    }

    @Test fun gatewayRefusesExtraPrivilegeEmptyMalformedAndOversizedBodies() = runBlocking {
        withServer({ Reply(body = """{"data":{"/":{$pveAuditorFields},"/vms/100":{"VM.PowerMgmt":0}}}""") }) { address, pin, seen ->
            Connection(address, pveTokenId, sentinelSecret, pin, DIRECT_PVE_KIND).use { connection ->
                val result = assertIs<ReadOnlyPermissionsVerdict.ExcessPrivileges>(
                    LiveReadOnlyTokenGateway().check(connection),
                )
                assertEquals(listOf("VM.PowerMgmt"), result.privileges)
                assertPlainOneSentence(result, sentinelSecret, pveTokenId, address)
            }
            assertEquals(listOf("GET" to PERMISSIONS_PATH), seen.map { it.method to it.target })
        }

        withServer({ Reply(body = """{"data":{}}""") }) { address, pin, _ ->
            Connection(address, pdmTokenId, sentinelSecret, pin, PDM_KIND).use { connection ->
                val result = LiveReadOnlyTokenGateway().check(connection)
                assertEquals(ReadOnlyPermissionsVerdict.NoPermissions, result)
                assertPlainOneSentence(result, sentinelSecret, pdmTokenId, address)
            }
        }

        val deep = "[".repeat(JSON_DEPTH_LIMIT + 4) + "]".repeat(JSON_DEPTH_LIMIT + 4)
        val tooLarge = " ".repeat(ANSWER_LIMIT_LARGE + 1)
        for (badBody in listOf("not-json", deep, tooLarge)) {
            withServer({ Reply(body = badBody) }) { address, pin, _ ->
                Connection(address, pveTokenId, sentinelSecret, pin, DIRECT_PVE_KIND).use { connection ->
                    val result = LiveReadOnlyTokenGateway().check(connection)
                    assertEquals(ReadOnlyPermissionsVerdict.InvalidAnswer, result)
                    assertPlainOneSentence(result, sentinelSecret, pveTokenId, address)
                }
            }
        }
    }

    @Test fun wrongCertificatePinStopsBeforeAnyTokenIsSent() = runBlocking {
        withServer({ Reply(body = pveAuditorBody) }) { address, _, seen ->
            for (kind in listOf(DIRECT_PVE_KIND, PDM_KIND)) {
                val tokenId = if (kind == PDM_KIND) pdmTokenId else pveTokenId
                for (badPin in listOf("00".repeat(32), "")) {
                    Connection(address, tokenId, sentinelSecret, badPin, kind).use { connection ->
                        val result = assertIs<ReadOnlyTokenCheck.CouldNotCheck>(
                            LiveReadOnlyTokenGateway().check(connection),
                            "kind=$kind pin=$badPin",
                        )
                        assertFalse(result.allowed)
                        assertEquals(ReadOnlyCheckFailure.Certificate, result.reason)
                        assertPlainOneSentence(result, sentinelSecret, tokenId, address)
                    }
                }
            }
            assertTrue(seen.isEmpty(), "Wrong or unpinned certificate must send no HTTP request or token")
        }
    }

    @Test fun passwordSignInSendsNothing() = runBlocking {
        withServer({ Reply(body = pveAuditorBody) }) { address, pin, seen ->
            Connection(address, "root@pam", sentinelSecret, pin, DIRECT_PVE_KIND).use { connection ->
                val result = LiveReadOnlyTokenGateway().check(connection)
                assertEquals(ReadOnlyTokenCheck.PasswordLoginNotAllowed, result)
                assertFalse(result.allowed)
                assertPlainOneSentence(result, sentinelSecret, "root@pam", address)
            }
            assertTrue(seen.isEmpty(), "Password sign-in must send no request at all")
        }
    }

    @Test fun httpSignInTimeoutAndNetworkFailuresReturnCouldNotCheckWithoutSecrets() = runBlocking {
        val statuses = listOf(
            401 to ReadOnlyCheckFailure.SignIn,
            403 to ReadOnlyCheckFailure.PermissionDenied,
            404 to ReadOnlyCheckFailure.NotSupported,
            302 to ReadOnlyCheckFailure.HttpError,
            400 to ReadOnlyCheckFailure.HttpError,
            500 to ReadOnlyCheckFailure.HttpError,
        )
        for ((status, expectedReason) in statuses) {
            withServer({ Reply(status = status, body = sentinelSecret, location = "https://127.0.0.1:1/stolen") }) { address, pin, seen ->
                for (kind in listOf(DIRECT_PVE_KIND, PDM_KIND)) {
                    val tokenId = if (kind == PDM_KIND) pdmTokenId else pveTokenId
                    Connection(address, tokenId, sentinelSecret, pin, kind).use { connection ->
                        val result = assertIs<ReadOnlyTokenCheck.CouldNotCheck>(
                            LiveReadOnlyTokenGateway().check(connection),
                            "status=$status kind=$kind",
                        )
                        assertFalse(result.allowed)
                        assertEquals(expectedReason, result.reason, "status=$status kind=$kind")
                        assertPlainOneSentence(result, sentinelSecret, tokenId, address)
                    }
                }
                assertTrue(seen.none { it.target.endsWith("/stolen") }, "Redirect must never be followed")
            }
        }

        // Read timeout -> CouldNotCheck(Network).
        withServer({ Thread.sleep(1_200); Reply(body = pveAuditorBody) }) { address, pin, _ ->
            Connection(address, pveTokenId, sentinelSecret, pin, DIRECT_PVE_KIND).use { connection ->
                val result = assertIs<ReadOnlyTokenCheck.CouldNotCheck>(
                    LiveReadOnlyTokenGateway(connectTimeoutMs = 1_000, readTimeoutMs = 250).check(connection),
                )
                assertEquals(ReadOnlyCheckFailure.Network, result.reason)
                assertPlainOneSentence(result, sentinelSecret, pveTokenId, address)
            }
        }

        // Refused port -> CouldNotCheck(Network).
        val closedPort = ServerSocket(0).use { it.localPort }
        val deadAddress = "https://127.0.0.1:$closedPort"
        Connection(deadAddress, pveTokenId, sentinelSecret, Tls.pin, DIRECT_PVE_KIND).use { connection ->
            val result = assertIs<ReadOnlyTokenCheck.CouldNotCheck>(
                LiveReadOnlyTokenGateway(connectTimeoutMs = 1_000, readTimeoutMs = 1_000).check(connection),
            )
            assertEquals(ReadOnlyCheckFailure.Network, result.reason)
            assertPlainOneSentence(result, sentinelSecret, pveTokenId, deadAddress)
        }

        // Closed connection -> CouldNotCheck(Closed), sends nothing.
        withServer({ Reply(body = pveAuditorBody) }) { address, pin, seen ->
            val connection = Connection(address, pveTokenId, sentinelSecret, pin, DIRECT_PVE_KIND)
            connection.close()
            val result = assertIs<ReadOnlyTokenCheck.CouldNotCheck>(
                LiveReadOnlyTokenGateway().check(connection),
            )
            assertEquals(ReadOnlyCheckFailure.Closed, result.reason)
            assertPlainOneSentence(result, sentinelSecret, pveTokenId, address)
            assertTrue(seen.isEmpty())
        }
    }
}
