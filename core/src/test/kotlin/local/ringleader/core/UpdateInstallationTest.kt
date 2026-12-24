package local.ringleader.core

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*

class UpdateInstallationTest {
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val keys = listOf(Base64.getEncoder().encodeToString(key.public.encoded))
    private val data = ByteArray(1_048_576) { (it % 251).toByte() }
    private val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
    private val platform = "debian-13-amd64-deb"

    private fun offer(version: String = "2.0.0", hash: String = digest, target: String = platform): OfferedUpdate {
        val manifest = """
            {"schema":1,"channel":"stable","version":"$version","published":"2026-12-01T00:00:00Z","notes":"A test update.",
            "assets":[{"platform":"$target","url":"https://github.com/release/ringmaster.deb","sha256":"$hash","size":${data.size}}]}
        """.trimIndent().toByteArray()
        val signed = Signature.getInstance("Ed25519").apply { initSign(key.private); update(manifest) }.sign()
        val parsed = parseUpdateManifest(manifest)
        return OfferedUpdate(parsed, parsed.assets.single(), UpdateProof(manifest, Base64.getEncoder().encode(signed)))
    }

    private fun inCache(test: (Path, UpdatePackages) -> Unit) {
        val cache = Files.createTempDirectory("update test '")
        try { test(cache, UpdatePackages(cache, "1.0.0", platform, keys)) }
        finally { removeUpdateJob(cache) }
    }

    private class Transport(
        private val responder: (URI) -> PackageResponse,
        private val unstick: () -> Unit = {},
    ) : PackageTransport {
        val urls = mutableListOf<URI>()
        override fun open(uri: URI, userAgent: String): PackageResponse {
            assertEquals("RingMASTER/1.0.0", userAgent)
            urls += uri
            return responder(uri)
        }
        override fun abort() = unstick()
    }

    private fun body(bytes: ByteArray = data) = Transport({ PackageResponse(200, null, bytes.inputStream()) })

    @Test fun verifiesStreamsThenReopensAndReceiptsOnlyTheNewVersion() = inCache { cache, packages ->
        val reply = Transport({ uri ->
            if (uri.host == "github.com") PackageResponse(302, "https://release-assets.githubusercontent.com/update", InputStream.nullInputStream())
            else PackageResponse(200, null, data.inputStream())
        })
        val session = UpdateInstallation(packages, "1.0.0", reply)
        val downloaded = assertNotNull(session.download(offer()))
        assertEquals(UpdateInstallState.ReadyToRestart, session.state.value)
        assertContentEquals(data, Files.readAllBytes(downloaded.file))
        assertEquals(2, reply.urls.size)
        val finished = UpdateInstallation(packages, "1.0.0", body())
        var restarted = false
        assertTrue(finished.install(downloaded.record, {
            assertEquals(UpdateInstallState.Installing, finished.state.value)
            assertEquals(downloaded.file, it.file)
            UpdateInstallerResult.Installed
        }, { restarted = true; assertEquals(UpdateInstallState.Restarting, finished.state.value) }))
        assertTrue(restarted)
        assertEquals(UpdateInstallState.Done("2.0.0"), finished.state.value)
        assertFalse(Files.exists(downloaded.file))
        assertNull(packages.takeReceipt())
        val upgraded = UpdatePackages(cache, "2.0.0", platform, keys)
        assertEquals("A test update.", upgraded.takeReceipt()?.notes)
        assertNull(upgraded.takeReceipt())
    }

    @Test fun truncatedOversizedOrWrongHashLeavesNoPartialOrInstaller() = inCache { _, packages ->
        val attempts = listOf(
            Triple(body(data.copyOf(data.size - 1)), offer(), "size"),
            Triple(body(data.copyOf(data.size + 1)), offer(), "larger"),
            Triple(body(), offer(hash = "00".repeat(32)), "SHA-256"),
        )
        attempts.forEach { (transport, candidate, word) ->
            val session = UpdateInstallation(packages, "1.0.0", transport)
            assertNull(session.download(candidate))
            assertContains(assertIs<UpdateInstallState.Failed>(session.state.value).reason, word)
        }
        Files.list(packages.directory).use { assertEquals(0L, it.count()) }
    }

    @Test fun foreignRedirectIsNeverRequestedAndInsufficientSpaceNeverConnects() = inCache { _, packages ->
        val reply = Transport({ PackageResponse(307, "https://foreign.example/file", InputStream.nullInputStream()) })
        val session = UpdateInstallation(packages, "1.0.0", reply)
        assertNull(session.download(offer()))
        assertEquals(listOf("github.com"), reply.urls.map { it.host })
        assertContains(assertIs<UpdateInstallState.Failed>(session.state.value).reason, "allowed HTTPS")
        val unused = body()
        val full = UpdateInstallation(packages, "1.0.0", unused, usableSpace = { data.size.toLong() - 1 })
        assertNull(full.download(offer()))
        assertTrue(unused.urls.isEmpty())
        assertContains(assertIs<UpdateInstallState.Failed>(full.state.value).reason, "space")
    }

    @Test fun cancellationAndStallBothAbortABlockedRead() = inCache { _, packages ->
        for (cancelled in listOf(true, false)) {
            val blocked = CountDownLatch(1)
            val unblocked = CountDownLatch(1)
            val input = object : InputStream() {
                override fun read(): Int {
                    blocked.countDown()
                    if (!unblocked.await(6, TimeUnit.SECONDS)) error("Read was never aborted.")
                    throw IOException("Transport was closed.")
                }
            }
            val response = Transport({ PackageResponse(200, null, input) }, { unblocked.countDown() })
            val session = UpdateInstallation(packages, "1.0.0", response, stallMillis = if (cancelled) 5_000 else 500)
            val worker = thread(isDaemon = true) { session.download(offer()) }
            assertTrue(blocked.await(3, TimeUnit.SECONDS))
            if (cancelled) session.cancel()
            worker.join(3_000)
            assertFalse(worker.isAlive)
            if (cancelled) assertEquals(UpdateInstallState.Cancelled, session.state.value)
            else assertContains(assertIs<UpdateInstallState.Failed>(session.state.value).reason, "responding")
        }
        Files.list(packages.directory).use { assertEquals(0L, it.count()) }
    }

    @Test fun rejectsModifiedRecordWrongPlatformDowngradeAndSwappedPackage() = inCache { cache, packages ->
        val session = UpdateInstallation(packages, "1.0.0", body())
        val downloaded = assertNotNull(session.download(offer()))
        val newer = UpdatePackages(cache, "2.0.0", platform, keys)
        assertFailsWith<UpdateProblem> { newer.reopen(downloaded.record) }
        val wrongPlatform = UpdatePackages(cache, "1.0.0", "arch-x86_64-pkg", keys)
        assertFailsWith<UpdateProblem> { wrongPlatform.reopen(downloaded.record) }
        val record = Files.readAllBytes(downloaded.record)
        Files.write(downloaded.record, record.copyOf().also { it[it.lastIndex] = '!'.code.toByte() }, TRUNCATE_EXISTING)
        assertFalse(session.install(downloaded.record, { fail("A changed record started the installer") }))
        assertEquals(UpdateStep.Verify, assertIs<UpdateInstallState.Failed>(session.state.value).stage)
        Files.write(downloaded.record, record, TRUNCATE_EXISTING)
        Files.write(downloaded.file, data.copyOf().also { it[3] = 0 }, TRUNCATE_EXISTING)
        assertFalse(session.install(downloaded.record, { fail("A swapped package started the installer") }))
        assertContains(assertIs<UpdateInstallState.Failed>(session.state.value).reason, "changed")
        assertFalse(Files.exists(downloaded.file))
    }

    @Test fun installerFailureKeepsTheVerifiedPackageForRetryAndRebootDoesNotRelaunch() = inCache { _, packages ->
        val session = UpdateInstallation(packages, "1.0.0", body())
        val downloaded = assertNotNull(session.download(offer()))
        assertFalse(session.install(downloaded.record, { throw UpdateProblem("Installer is busy.") }))
        assertEquals(UpdateStep.Install, assertIs<UpdateInstallState.Failed>(session.state.value).stage)
        assertTrue(Files.isRegularFile(downloaded.file))
        assertTrue(session.install(downloaded.record, { UpdateInstallerResult.RebootRequired }, { fail("Restarted the app") }))
        assertEquals(UpdateInstallState.Done("2.0.0", rebootRequired = true), session.state.value)
    }
}
