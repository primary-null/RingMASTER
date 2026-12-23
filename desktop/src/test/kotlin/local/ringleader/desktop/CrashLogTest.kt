package local.ringleader.desktop

import local.ringleader.core.Redact
import local.ringleader.core.ownerDirectoryPermissions
import local.ringleader.core.ownerFilePermissions
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CrashLogTest {
    @Test fun entryContainsContextStackFrameAndRedactsSecrets() = withTempDir { dir ->
        val at = Instant.parse("2026-12-23T01:02:03Z")
        val log = CrashLog(dir, version = "0.25.0", pid = 1001L, clock = { at }, startOf = { null })
        val err = IllegalStateException("failed with password=hunter2 and PVEAPIToken=user@pve!x=1234")
        log.record("ui-thread", err)

        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertTrue(text.contains("2026-12-23T01:02:03Z"), text)
        assertTrue(text.contains("RingMASTER 0.25.0"), text)
        assertTrue(text.contains("Thread: ui-thread"), text)
        assertTrue(text.contains("java.lang.IllegalStateException"), text)
        assertTrue(text.contains("CrashLogTest"), text)
        assertFalse(text.contains("hunter2"), "password must be masked")
        assertFalse(text.contains("1234"), "API token must be masked")
        assertTrue(text.contains(Redact.MASK), text)
    }

    @Test fun oversizedEntryIsCutKeepingStart() = withTempDir { dir ->
        val log = CrashLog(dir, version = "0.25.0", pid = 1002L, clock = { Instant.parse("2026-12-23T01:02:03Z") })
        val err = IllegalArgumentException("START-MARKER " + "x".repeat(50_000) + " END-MARKER")
        log.record("worker", err)

        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertTrue(text.length <= CrashLog.MAX_ENTRY_CHARS, "entry length was ${text.length}")
        assertTrue(text.contains("START-MARKER"), text)
        assertFalse(text.contains("END-MARKER"), "tail should have been cut")
        assertTrue(text.contains("cut"), text)
    }

    @Test fun floodGuardCapsSameFailureAtThreeAndStillWritesDifferentOnes() = withTempDir { dir ->
        val log = CrashLog(dir, version = "0.25.0", pid = 1003L, clock = { Instant.parse("2026-12-23T01:02:03Z") })
        val frameA = arrayOf(StackTraceElement("local.ringleader.desktop.Anim", "step", "Anim.kt", 42))
        val frameB = arrayOf(StackTraceElement("local.ringleader.desktop.Other", "run", "Other.kt", 17))
        repeat(10) { i ->
            val err = IllegalStateException("repeat-$i").apply { stackTrace = frameA }
            log.record("render", err)
        }
        val distinct = IllegalArgumentException("distinct-failure").apply { stackTrace = frameB }
        log.record("render", distinct)

        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        val repeatCount = Regex("repeat-\\d+").findAll(text).count()
        assertEquals(3, repeatCount, "expected 3 occurrences of repeated failure")
        assertTrue(text.contains("distinct-failure"), text)
    }

    @Test fun rotationBoundsTotalSizeAndKeepsNewestEntry() = withTempDir { dir ->
        var tick = Instant.parse("2026-12-23T01:00:00Z")
        val log = CrashLog(dir, version = "0.25.0", pid = 1004L, clock = { tick.also { tick = tick.plusSeconds(1) } })
        val payload = "A".repeat(20_000)
        repeat(30) { i ->
            val err = RuntimeException("entry-$i $payload").apply {
                stackTrace = arrayOf(StackTraceElement("local.ringleader.desktop.Rot", "m$i", "Rot.kt", i + 1))
            }
            log.record("main", err)
        }

        val current = dir.resolve(CrashLog.LOG_NAME)
        val previous = dir.resolve(CrashLog.OLD_LOG_NAME)
        assertTrue(Files.isRegularFile(current))
        assertTrue(Files.isRegularFile(previous))
        val currentSize = Files.size(current)
        val previousSize = Files.size(previous)
        assertTrue(currentSize <= CrashLog.MAX_LOG_BYTES, "crash.log size $currentSize exceeded limit")
        assertTrue(previousSize <= CrashLog.MAX_LOG_BYTES, "crash.old.log size $previousSize exceeded limit")
        assertTrue(Files.readString(current).contains("entry-29"), "newest entry should be in crash.log")
    }

    @Test fun beginAfterUncleanRunWritesOneEntryAndDeletesDeadMarker() = withTempDir { dir ->
        val t1 = Instant.parse("2026-12-23T01:00:00Z")
        val t2 = Instant.parse("2026-12-23T02:00:00Z")
        val first = CrashLog(dir, version = "0.24.0", pid = 2001L, clock = { t1 }, startOf = { if (it == 2001L) t1 else null })
        first.begin()
        assertTrue(Files.exists(dir.resolve("running-2001.marker")))

        val second = CrashLog(dir, version = "0.25.0", pid = 2002L, clock = { t2 }, startOf = { if (it == 2002L) t2 else null })
        second.begin()

        assertFalse(Files.exists(dir.resolve("running-2001.marker")))
        assertTrue(Files.exists(dir.resolve("running-2002.marker")))
        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertEquals(1, Regex("ended without closing").findAll(text).count(), text)
        assertTrue(text.contains("started 2026-12-23T01:00:00Z, version 0.24.0"), text)
    }

    @Test fun beginAfterCleanEndWritesNoEntry() = withTempDir { dir ->
        val t1 = Instant.parse("2026-12-23T01:00:00Z")
        val t2 = Instant.parse("2026-12-23T02:00:00Z")
        val first = CrashLog(dir, version = "0.25.0", pid = 2010L, clock = { t1 }, startOf = { if (it == 2010L) t1 else null })
        first.begin()
        first.end()
        assertFalse(Files.exists(dir.resolve("running-2010.marker")))

        val second = CrashLog(dir, version = "0.25.0", pid = 2011L, clock = { t2 }, startOf = { if (it == 2011L) t2 else null })
        second.begin()

        assertFalse(Files.exists(dir.resolve(CrashLog.LOG_NAME)))
        assertTrue(Files.exists(dir.resolve("running-2011.marker")))
    }

    @Test fun liveSecondCopyIsLeftAloneWhileReusedPidCountsAsEnded() = withTempDir { dir ->
        val startA = Instant.parse("2026-12-23T01:00:00Z")
        val startB = Instant.parse("2026-12-23T01:05:00Z")
        val startReused = Instant.parse("2026-12-23T03:00:00Z")

        val copyA = CrashLog(dir, version = "0.25.0", pid = 3001L, clock = { startA }, startOf = { if (it == 3001L) startA else null })
        copyA.begin()

        // Live second copy: pid 3001 still reports the same start time (within 2s tolerance).
        val copyB = CrashLog(
            dir,
            version = "0.25.0",
            pid = 3002L,
            clock = { startB },
            startOf = { id ->
                when (id) {
                    3001L -> startA.plusSeconds(1)
                    3002L -> startB
                    else -> null
                }
            },
        )
        copyB.begin()
        assertTrue(Files.exists(dir.resolve("running-3001.marker")), "live copy marker must stay")
        assertTrue(Files.exists(dir.resolve("running-3002.marker")))
        assertFalse(Files.exists(dir.resolve(CrashLog.LOG_NAME)))

        // Reused PID: pid 3001 now belongs to a newer process started much later, while 3002 is still alive.
        val copyC = CrashLog(
            dir,
            version = "0.25.0",
            pid = 3003L,
            clock = { startReused },
            startOf = { id ->
                when (id) {
                    3001L -> startReused
                    3002L -> startB
                    3003L -> startReused
                    else -> null
                }
            },
        )
        copyC.begin()
        assertFalse(Files.exists(dir.resolve("running-3001.marker")), "reused pid marker should be removed")
        assertTrue(Files.exists(dir.resolve("running-3002.marker")), "still-live copy marker must stay")
        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertEquals(1, Regex("ended without closing").findAll(text).count(), text)
    }

    @Test fun unknownStartMarkerIsAliveOnlyWhileProcessExists() = withTempDir { dir ->
        val t1 = Instant.parse("2026-12-23T01:00:00Z")
        val first = CrashLog(dir, version = "0.25.0", pid = 3100L, clock = { t1 }, startOf = { null })
        first.begin()

        val whileAlive = CrashLog(dir, version = "0.25.0", pid = 3101L, clock = { t1 }, startOf = { t1 })
        whileAlive.begin()
        assertTrue(Files.exists(dir.resolve("running-3100.marker")))
        assertFalse(Files.exists(dir.resolve(CrashLog.LOG_NAME)))
        whileAlive.end()

        val afterGone = CrashLog(dir, version = "0.25.0", pid = 3102L, clock = { t1 }, startOf = { if (it == 3102L) t1 else null })
        afterGone.begin()
        assertFalse(Files.exists(dir.resolve("running-3100.marker")))
        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertEquals(1, Regex("ended without closing").findAll(text).count(), text)
    }

    @Test fun malformedAndOversizedMarkersAreRemovedWithoutEntry() = withTempDir { dir ->
        val bad = dir.resolve("running-4001.marker")
        val huge = dir.resolve("running-4002.marker")
        val badName = dir.resolve("running-notapid.marker")
        Files.writeString(bad, "not valid marker data")
        Files.writeString(huge, "started=2026-12-23T01:00:00Z\nprocessStart=unknown\nversion=" + "v".repeat(5000))
        Files.writeString(badName, "started=2026-12-23T01:00:00Z\nprocessStart=unknown\nversion=1.0\n")

        val log = CrashLog(dir, version = "0.25.0", pid = 4003L, clock = { Instant.parse("2026-12-23T01:00:00Z") }, startOf = { null })
        log.begin()

        assertFalse(Files.exists(bad))
        assertFalse(Files.exists(huge))
        assertFalse(Files.exists(badName))
        assertFalse(Files.exists(dir.resolve(CrashLog.LOG_NAME)))
    }

    @Test fun aSettingsBackupLeavesRunMarkersOut() = withTempDir { dir ->
        Files.writeString(dir.resolve("profiles.json"), "{}")
        CrashLog(dir, version = "0.25.0", pid = 4100L, startOf = { null }).begin()
        val copy = assertNotNull(ConfigGuard(dir, "0.25.0", report = {}).backupNow("test"))
        assertTrue(Files.exists(copy.resolve("profiles.json")))
        assertFalse(Files.exists(copy.resolve("running-4100.marker")))
    }

    @Test fun endAfterWipeCreatesNothing() = withTempDir { root ->
        val dir = root.resolve("config")
        val log = CrashLog(dir, version = "0.25.0", pid = 5001L, clock = { Instant.parse("2026-12-23T01:00:00Z") }, startOf = { null })
        log.begin()
        assertTrue(Files.exists(dir.resolve("running-5001.marker")))

        // Wipe everything in the folder, then remove the folder itself too.
        Files.list(dir).use { s -> s.toList() }.forEach { Files.deleteIfExists(it) }
        log.end()
        assertTrue(Files.list(dir).use { it.count() } == 0L)

        Files.deleteIfExists(dir)
        log.end()
        assertFalse(Files.exists(dir))
    }

    @Test fun hostileThrowableAndUnwritableDirNeverThrow() = withTempDir { root ->
        val dir = root.resolve("ok")
        val log = CrashLog(dir, version = "0.25.0", pid = 6001L, clock = { Instant.parse("2026-12-23T01:00:00Z") })
        val broken = object : RuntimeException() {
            override val message: String get() = error("message getter exploded")
        }
        log.record("main", broken)
        val text = Files.readString(dir.resolve(CrashLog.LOG_NAME))
        assertTrue(text.contains("CrashLogTest"), text)

        // Regular file in place of the directory: nothing may throw.
        val notADir = Files.writeString(root.resolve("not-a-dir"), "plain file")
        val blocked = CrashLog(notADir, version = "0.25.0", pid = 6002L, clock = { Instant.parse("2026-12-23T01:00:00Z") })
        blocked.begin()
        blocked.record("main", RuntimeException("boom"))
        blocked.end()
        assertEquals("plain file", Files.readString(notADir))
    }

    @Test fun symbolicLinkAtCrashLogIsNotWrittenThrough() = withTempDir { root ->
        val dir = Files.createDirectories(root.resolve("config"))
        val outside = Files.writeString(root.resolve("outside.txt"), "untouched")
        val link = dir.resolve(CrashLog.LOG_NAME)
        val created = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
        assumeTrue(created, "symbolic links are not permitted on this platform")

        val log = CrashLog(dir, version = "0.25.0", pid = 7001L, clock = { Instant.parse("2026-12-23T01:00:00Z") })
        log.record("main", RuntimeException("should not follow link"))

        assertEquals("untouched", Files.readString(outside))
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test fun handlerChainsToPreviousAndInstallRestoresCleanly() = withTempDir { dir ->
        val log = CrashLog(dir, version = "0.25.0", pid = 8001L, clock = { Instant.parse("2026-12-23T01:00:00Z") })
        var seenThread: Thread? = null
        var seenError: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { t, e ->
            seenThread = t
            seenError = e
        }
        val err = IllegalStateException("chained-error")
        log.handler(previous).uncaughtException(Thread.currentThread(), err)

        assertEquals(Thread.currentThread(), seenThread)
        assertEquals(err, seenError)
        assertTrue(Files.readString(dir.resolve(CrashLog.LOG_NAME)).contains("chained-error"))

        // Also verify install() chains to the global default handler and restore it in finally.
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var globalCalled = false
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> globalCalled = true }
            log.install()
            val installed = Thread.getDefaultUncaughtExceptionHandler()
            assertNotNull(installed)
            installed.uncaughtException(Thread.currentThread(), IllegalArgumentException("installed-error"))
            assertTrue(globalCalled)
            assertTrue(Files.readString(dir.resolve(CrashLog.LOG_NAME)).contains("installed-error"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun filesAreOwnerOnlyOnPosix() = withTempDir { root ->
        val dir = root.resolve("config")
        assumeTrue(root.fileSystem.supportedFileAttributeViews().contains("posix"), "POSIX permissions not supported")

        val log = CrashLog(dir, version = "0.25.0", pid = 9001L, clock = { Instant.parse("2026-12-23T01:00:00Z") }, startOf = { null })
        log.begin()
        log.record("main", RuntimeException("perm-check"))

        assertEquals(ownerDirectoryPermissions(), Files.getPosixFilePermissions(dir))
        assertEquals(ownerFilePermissions(), Files.getPosixFilePermissions(dir.resolve("running-9001.marker")))
        assertEquals(ownerFilePermissions(), Files.getPosixFilePermissions(dir.resolve(CrashLog.LOG_NAME)))
    }

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("ringmaster-crash-")
        try {
            block(dir)
        } finally {
            if (Files.exists(dir)) {
                Files.walk(dir).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
