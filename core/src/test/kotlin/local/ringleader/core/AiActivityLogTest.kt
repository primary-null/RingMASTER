package local.ringleader.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.opentest4j.TestAbortedException

@OptIn(ExperimentalCoroutinesApi::class)
class AiActivityLogTest {
    private val profileId = UUID.fromString("11111111-1111-1111-1111-111111111111").toString()
    private val baseTime = Instant.parse("2026-12-13T10:00:00Z")

    @Test fun keepsNewest200EntriesOwnerOnlyAndSanitizesText() = inTempDir { dir ->
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        scope.runTest {
            val file = AiActivityStore.inDirectory(dir)
            val store = AiActivityStore(file)
            val log = AiActivityLog(store, backgroundScope, io = Dispatchers.Unconfined, coalesceMs = 500L)
            for (i in 1..225) {
                log.record(
                    clientName = "App\u0000\u202E-$i-" + "x".repeat(100),
                    tool = if (i % 2 == 0) "nodes" else "guests",
                    connectionId = profileId,
                    connectionLabel = "Lab\nPVE\u200B " + "y".repeat(100),
                    outcome = if (i == 225) AiActivityOutcome.Cancelled else AiActivityOutcome.Allowed,
                    time = baseTime.plusSeconds(i.toLong()),
                )
            }
            log.flush()

            val state = log.state.value
            assertEquals(AI_ACTIVITY_MAX_ENTRIES, state.entries.size)
            assertNull(state.writeProblem)
            assertEquals(baseTime.plusSeconds(225), state.entries.first().time)
            assertEquals(AiActivityOutcome.Cancelled, state.entries.first().outcome)
            assertEquals(baseTime.plusSeconds(26), state.entries.last().time)
            assertTrue(state.entries.all { it.clientName.length <= AI_NAME_MAX_LENGTH })
            assertTrue(state.entries.all { it.clientName.none { c -> c.isISOControl() || c == '\u202E' } })
            assertTrue(state.entries.all { (it.connectionLabel ?: "").length <= AI_NAME_MAX_LENGTH })
            assertTrue(state.entries.all { (it.connectionLabel ?: "").none { c -> c.isISOControl() || c == '\u200B' } })

            // Reload from disk and verify owner-only permissions and zero temp remnants.
            val reloaded = AiActivityStore(file).load()
            assertEquals(state.entries, reloaded)
            assertPrivateFile(file)
            val remnants = Files.list(dir).use { s -> s.filter { it.fileName.toString().startsWith(".ai-activity-") }.toList() }
            assertTrue(remnants.isEmpty())
        }
    }

    @Test fun longEmojiNamesAreKeptWithinTheLimitAndNeverFailACall() = inTempDir { dir ->
        runTest {
            val file = AiActivityStore.inDirectory(dir)
            val log = AiActivityLog(AiActivityStore(file), backgroundScope, io = Dispatchers.Unconfined)
            val emoji = "\uD83D\uDE80"
            log.record(emoji.repeat(300), "nodes", profileId, emoji.repeat(300), AiActivityOutcome.Allowed, baseTime)
            log.flush()
            val entry = AiActivityStore(file).load().single()
            assertEquals(emoji.repeat(AI_NAME_MAX_LENGTH), entry.clientName)
            assertEquals(emoji.repeat(AI_NAME_MAX_LENGTH), entry.connectionLabel)
        }
    }

    @Test fun burstOfCallsCoalescesIntoOneDiskWriteAndFlushPersistsEarly() = inTempDir { dir ->
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        scope.runTest {
            val file = AiActivityStore.inDirectory(dir)
            val writes = AtomicInteger(0)
            val store = AiActivityStore(file).apply { onWriteAttempt = { writes.incrementAndGet() } }
            val log = AiActivityLog(store, backgroundScope, io = Dispatchers.Unconfined, coalesceMs = 500L)

            repeat(40) { idx ->
                log.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed, baseTime.plusSeconds(idx.toLong()))
            }
            // Nothing written yet before the coalesce window elapses.
            runCurrent()
            assertEquals(0, writes.get())

            advanceTimeBy(500L)
            runCurrent()
            assertEquals(1, writes.get(), "A burst of 40 calls must coalesce into one disk write")
            assertEquals(40, AiActivityStore(file).load().size)

            // Another call + explicit flush persists immediately without waiting for the timer.
            log.record("Antigravity", "nodes", profileId, "Homelab", AiActivityOutcome.Refused, baseTime.plusSeconds(99))
            log.flush()
            assertEquals(2, writes.get())
            assertEquals(41, AiActivityStore(file).load().size)
        }
    }

    @Test fun clearAndFlushAndCloseAndShutdownForClearBehaveCleanly() = inTempDir { dir ->
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        scope.runTest {
            val file = AiActivityStore.inDirectory(dir)
            val log = AiActivityLog(AiActivityStore(file), backgroundScope, io = Dispatchers.Unconfined, coalesceMs = 500L)
            log.record("ChatGPT", "nodes", profileId, "Homelab", AiActivityOutcome.Allowed, baseTime)
            log.flush()
            assertEquals(1, AiActivityStore(file).load().size)

            log.clear()
            assertTrue(log.state.value.entries.isEmpty())
            assertTrue(AiActivityStore(file).load().isEmpty())

            // Pending entry flushed on normal quit (flushAndClose), then writer stops.
            log.record("Grok Build", "guests", profileId, "Homelab", AiActivityOutcome.TimedOut, baseTime.plusSeconds(5))
            log.flushAndClose(Duration.ofSeconds(2))
            assertEquals(1, AiActivityStore(file).load().size)
            assertEquals(AiActivityOutcome.TimedOut, AiActivityStore(file).load().single().outcome)

            // After close, further record calls do nothing.
            log.record("After", "connections", null, null, AiActivityOutcome.Allowed, baseTime.plusSeconds(10))
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, AiActivityStore(file).load().size)
        }

        // shutdownForClear cancels pending timer and prevents recreating a deleted file.
        val dispatcher2 = StandardTestDispatcher()
        val scope2 = TestScope(dispatcher2)
        scope2.runTest {
            val file2 = dir.resolve("clear-check.json")
            val log2 = AiActivityLog(AiActivityStore(file2), backgroundScope, io = Dispatchers.Unconfined, coalesceMs = 500L)
            log2.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed, baseTime)
            assertTrue(log2.shutdownForClear(Duration.ofSeconds(2)))
            Files.deleteIfExists(file2)
            advanceTimeBy(2_000L)
            runCurrent()
            log2.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed, baseTime.plusSeconds(1))
            log2.flush()
            assertFalse(Files.exists(file2), "Writer must never recreate ai-activity.json after shutdownForClear")
        }
    }

    @Test fun corruptOversizedAndNewerFilesStayUntouchedAndReportWriteProblem() = inTempDir { dir ->
        val badPayloads = listOf(
            "{not valid json",
            """{"version":1,"entries":[],"extra":true}""",
            """{"version":"1","entries":[]}""",
            """{"version":0,"entries":[]}""",
            """{"version":1,"entries":[],"entries":[]}""",
            """{"version":1,"entries":[{"time":"not-a-time","client":"A","tool":"connections","outcome":"allowed"}]}""",
            """{"version":1,"entries":[{"time":"2026-12-13T10:00:00Z","client":"A","tool":"delete_vm","outcome":"allowed"}]}""",
            """{"version":1,"entries":[{"time":"2026-12-13T10:00:00Z","client":"A","tool":"connections","outcome":"bogus"}]}""",
            """{"version":1,"entries":[{"time":"2026-12-13T10:00:00Z","client":"A","tool":"connections","outcome":"allowed","args":"secret"}]}""",
            """{"version":1,"entries":[{"time":"2026-12-13T10:00:00Z","client":"A","tool":"nodes","connectionId":"not-a-uuid","outcome":"allowed"}]}""",
        )
        for ((index, payload) in badPayloads.withIndex()) {
            val file = dir.resolve("bad-$index.json")
            Files.writeString(file, payload)
            val store = AiActivityStore(file)
            assertTrue(store.load().isEmpty(), "case $index")
            assertNotNull(store.blockedReason, "case $index")
            assertFailsWith<IllegalStateException> { store.save(emptyList()) }
            assertEquals(payload, Files.readString(file), "case $index must remain untouched")
        }

        val badUtf8 = dir.resolve("bad-utf8.json")
        Files.write(badUtf8, byteArrayOf(0xc3.toByte(), 0x28))
        val utf8Store = AiActivityStore(badUtf8)
        assertTrue(utf8Store.load().isEmpty())
        assertNotNull(utf8Store.blockedReason)

        val hugeFile = dir.resolve("huge.json")
        val huge = " ".repeat(AiActivityStore.MAX_BYTES + 16)
        Files.writeString(hugeFile, huge)
        val hugeStore = AiActivityStore(hugeFile)
        assertTrue(hugeStore.load().isEmpty())
        assertNotNull(hugeStore.blockedReason)
        assertFailsWith<IllegalStateException> { hugeStore.save(emptyList()) }
        assertEquals(huge.length.toLong(), Files.size(hugeFile))

        val futureFile = dir.resolve("future.json")
        val future = """{"version":2,"entries":[],"futureField":1}"""
        Files.writeString(futureFile, future)
        val dispatcher = StandardTestDispatcher()
        TestScope(dispatcher).runTest {
            val log = AiActivityLog(AiActivityStore(futureFile), backgroundScope, io = Dispatchers.Unconfined, coalesceMs = 0L)
            log.load()
            assertTrue(log.state.value.writeProblem.orEmpty().contains("newer RingMASTER"))
            log.record("ChatGPT", "connections", null, null, AiActivityOutcome.Allowed, baseTime)
            log.flush()
            assertTrue(log.state.value.writeProblem.orEmpty().contains("newer RingMASTER"))
            assertEquals(future, Files.readString(futureFile), "Newer file must remain untouched")
        }
    }

    @Test fun symlinkedFileAndDirectoryStayUntouched() = inTempDir { dir ->
        val targetFile = dir.resolve("target.json")
        val valid = """{"version":1,"entries":[]}"""
        Files.writeString(targetFile, valid)
        val linkedFile = symlink(dir.resolve(AI_ACTIVITY_FILE), targetFile)
        val linkedStore = AiActivityStore(linkedFile)
        assertTrue(linkedStore.load().isEmpty())
        assertNotNull(linkedStore.blockedReason)
        assertFailsWith<IllegalStateException> { linkedStore.save(emptyList()) }
        assertEquals(valid, Files.readString(targetFile))

        val targetDir = Files.createDirectory(dir.resolve("real-dir"))
        Files.writeString(targetDir.resolve(AI_ACTIVITY_FILE), valid)
        val linkedDir = symlink(dir.resolve("link-dir"), targetDir)
        val dirStore = AiActivityStore(linkedDir.resolve(AI_ACTIVITY_FILE))
        assertTrue(dirStore.load().isEmpty())
        assertNotNull(dirStore.blockedReason)
        assertFailsWith<IllegalStateException> { dirStore.save(emptyList()) }
        assertEquals(valid, Files.readString(targetDir.resolve(AI_ACTIVITY_FILE)))
    }

    @Test fun backupExclusionPredicateMatchesAiFilesAndTempsOnly() {
        assertTrue(isAiLocalConfigFile(AI_SHARING_FILE))
        assertTrue(isAiLocalConfigFile(AI_ACTIVITY_FILE))
        assertTrue(isAiLocalConfigFile(".ai-sharing-12345.tmp"))
        assertTrue(isAiLocalConfigFile(".ai-activity-12345.tmp"))
        assertFalse(isAiLocalConfigFile("profiles.json"))
        assertFalse(isAiLocalConfigFile("schedules.json"))
    }

    private fun assertPrivateFile(file: Path) {
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))
        } else {
            val acl = Files.getFileAttributeView(file, AclFileAttributeView::class.java, NOFOLLOW_LINKS).acl
            val entry = acl.single()
            val owner = Files.getOwner(file, NOFOLLOW_LINKS)
            val expected = if (owner is GroupPrincipal) {
                file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            } else owner
            assertEquals(expected, entry.principal())
            assertEquals(AclEntryType.ALLOW, entry.type())
        }
    }

    private fun symlink(link: Path, target: Path): Path = try {
        Files.createSymbolicLink(link, target)
    } catch (failure: IOException) {
        throw TestAbortedException("This filesystem or account cannot create symlinks", failure)
    } catch (failure: UnsupportedOperationException) {
        throw TestAbortedException("This filesystem does not support symlinks", failure)
    }

    @OptIn(ExperimentalPathApi::class)
    private fun inTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("rm-ai-act")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
