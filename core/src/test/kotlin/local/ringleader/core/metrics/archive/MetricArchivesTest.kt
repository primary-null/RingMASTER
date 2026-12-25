package local.ringleader.core.metrics.archive

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricTarget

class MetricArchivesTest {
    private fun tempRoot(prefix: String): Path = Files.createTempDirectory(prefix)

    @Test fun roundTripEveryResolutionEveryTargetAndRestart() = runTest {
        val root = tempRoot("archive-rt")
        try {
            val server = "https://192.0.2.10:8006"
            val t0 = 1_760_000_400.0 // aligned to 15 min boundary
            var now = t0 + 900.0
            val nodeKey = MetricKey(MetricTarget.Node("pve-a"), Metric.Cpu)
            val guestKey = MetricKey(MetricTarget.Guest(ResourceId(server, "", "VM", 100)), Metric.MemoryUsed)
            val storageKey = MetricKey(MetricTarget.Storage("pve-a", "local-zfs"), Metric.DiskUsed)
            val backupKey = MetricKey(MetricTarget.Backup("pbs-a", "store-1"), Metric.DiskTotal)
            val allKeys = listOf(nodeKey, guestKey, storageKey, backupKey)

            MetricArchives(root, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    val batch = ArrayList<MetricPoint>()
                    for (step in 0 until 60) {
                        val t = t0 + step * 10.0
                        val v = 10.0 + step.toDouble()
                        for (k in allKeys) batch.add(MetricPoint(k, t, v))
                    }
                    a.append(batch)
                    // Visible from write buffers before explicit flush.
                    val buffered = a.read(nodeKey, t0, t0 + 600.0)
                    assertNotNull(buffered)
                    assertEquals(60, buffered.size)
                    assertEquals(10.0, buffered.avg.first(), 1e-3)
                    assertEquals(69.0, buffered.avg.last(), 1e-3)
                }
            }

            // Reopen after restart and read all three resolutions.
            MetricArchives(root, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    for (k in allKeys) {
                        // <= 6h -> 10 s resolution
                        val fine = a.read(k, t0, t0 + 3600.0)
                        assertNotNull(fine, "Expected 10s band for $k")
                        assertEquals(60, fine.size)
                        assertNull(fine.min)
                        assertNull(fine.max)
                        assertEquals(MetricSource.Archive, fine.stretches.single().source)
                        assertEquals(10.0, fine.stretches.single().step, 1e-6)

                        // <= 4d -> 1 min resolution with min/max
                        val medium = a.read(k, t0, t0 + 2 * 86_400.0)
                        assertNotNull(medium, "Expected 1m band for $k")
                        assertEquals(10, medium.size)
                        assertNotNull(medium.min)
                        assertNotNull(medium.max)
                        assertEquals(10.0, medium.min[0], 1e-3)
                        assertEquals(15.0, medium.max[0], 1e-3)
                        assertEquals(12.5, medium.avg[0], 1e-3)
                        assertEquals(60.0, medium.stretches.single().step, 1e-6)

                        // > 4d -> 15 min resolution with min/max
                        val coarse = a.read(k, t0, t0 + 10 * 86_400.0)
                        assertNotNull(coarse, "Expected 15m band for $k")
                        assertEquals(1, coarse.size)
                        assertEquals(10.0, coarse.min!![0], 1e-3)
                        assertEquals(69.0, coarse.max!![0], 1e-3)
                        assertEquals(39.5, coarse.avg[0], 1e-2)
                        assertEquals(900.0, coarse.stretches.single().step, 1e-6)
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun twoServersWithSameVmIdStayApartAndShareRefCountedWriter() = runTest {
        val root = tempRoot("archive-servers")
        try {
            val s1 = "https://192.0.2.10:8006"
            val s2 = "https://192.0.2.20:8006"
            val t0 = 1_760_000_000.0
            val k1 = MetricKey(MetricTarget.Guest(ResourceId(s1, "", "VM", 100)), Metric.Cpu)
            val k2 = MetricKey(MetricTarget.Guest(ResourceId(s2, "", "VM", 100)), Metric.Cpu)

            MetricArchives(root, clock = { t0 + 60.0 }).use { archives ->
                val h1a = archives.open(s1)
                val h1b = archives.open(s1)
                val h2 = archives.open(s2)

                h1a.append(listOf(MetricPoint(k1, t0, 0.11)))
                h1a.close()
                // h1b still holds the shared writer open.
                h1b.append(listOf(MetricPoint(k1, t0 + 10.0, 0.22)))
                h2.append(listOf(MetricPoint(k2, t0, 0.88)))
                archives.flush()

                val b1 = h1b.read(k1, t0 - 10.0, t0 + 30.0)
                val b2 = h2.read(k2, t0 - 10.0, t0 + 30.0)
                assertNotNull(b1)
                assertNotNull(b2)
                assertEquals(2, b1.size)
                assertEquals(0.11, b1.avg[0], 1e-3)
                assertEquals(0.22, b1.avg[1], 1e-3)
                assertEquals(1, b2.size)
                assertEquals(0.88, b2.avg[0], 1e-3)
                // Cross-server keys never leak.
                assertNull(h1b.read(k2, t0 - 10.0, t0 + 30.0))
                assertNull(h2.read(k1, t0 - 10.0, t0 + 30.0))

                h1b.close()
                h2.close()
            }
            // Folder names are 32-char hashes, never server addresses.
            val names = Files.list(root).use { s -> s.map { it.fileName.toString() }.toList() }
            assertEquals(2, names.size)
            assertTrue(names.all { isServerFolderName(it) })
            assertTrue(names.none { "192.0.2" in it })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun secondProcessLockEntersReadOnlyWithoutProblem() = runTest {
        val root = tempRoot("archive-lock")
        try {
            val server = "https://192.0.2.33:8006"
            val key = MetricKey(MetricTarget.Node("pve-lock"), Metric.Cpu)
            val t0 = 1_760_000_000.0

            // Seed one sample and close so lock is released.
            MetricArchives(root, clock = { t0 + 60.0 }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.42)))
                    archives.flush()
                }
            }

            // Simulate another process holding the server folder's lock file.
            val lockFile = root.resolve(serverFolderName(server)).resolve(LOCK_FILE_NAME)
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { holder ->
                val heldLock = holder.tryLock()
                assertNotNull(heldLock)
                try {
                    MetricArchives(root, clock = { t0 + 120.0 }).use { archives ->
                        archives.open(server).use { a ->
                            a.append(listOf(MetricPoint(key, t0 + 10.0, 0.99)))
                            archives.flush()
                            val band = a.read(key, t0 - 10.0, t0 + 60.0)
                            assertNotNull(band)
                            assertEquals(1, band.size, "Appends without lock must be dropped silently")
                            assertEquals(0.42, band.avg[0], 1e-3)
                        }
                        assertNull(archives.problem.value, "Lock held by another process must not set a problem")
                    }
                } finally {
                    heldLock.release()
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun diskWriteFailureSetsProblemAndContinuesWithoutThrowing() = runTest {
        val root = tempRoot("archive-iofail")
        try {
            val server = "https://192.0.2.44:8006"
            val key = MetricKey(MetricTarget.Node("pve-fail"), Metric.Cpu)
            val t0 = 1_760_000_000.0

            // Block server folder creation portably on Windows and Linux (even as root) with a regular file.
            val blocker = root.resolve(serverFolderName(server))
            Files.writeString(blocker, "not-a-directory")

            MetricArchives(root, clock = { t0 + 10.0 }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.5)))
                    archives.flush()
                    assertNull(a.read(key, t0 - 10.0, t0 + 60.0))
                }
                val prob = archives.problem.value
                assertNotNull(prob, "Expected plain problem sentence on disk write failure")
                assertFalse("192.0.2.44" in prob, "Problem message must not contain server address")
                assertFalse("pve-fail" in prob, "Problem message must not contain node name")
            }

            // Once fixed, next open works again.
            Files.delete(blocker)
            MetricArchives(root, clock = { t0 + 20.0 }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.75)))
                    archives.flush()
                    val band = a.read(key, t0 - 10.0, t0 + 60.0)
                    assertNotNull(band)
                    assertEquals(0.75, band.avg[0], 1e-3)
                }
                assertNull(archives.problem.value)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun thinning2sSamplesDuplicatesLateOutOfOrderAndFilters() = runTest {
        val root = tempRoot("archive-thin")
        try {
            val server = "https://192.0.2.50:8006"
            val key = MetricKey(MetricTarget.Node("pve-thin"), Metric.Cpu)
            val insideKey = MetricKey(MetricTarget.Inside(MetricTarget.Node("pve-thin")), Metric.Temperature, "core0")
            val t0 = 1_760_000_400.0 // aligned
            val now = t0 + 100.0

            MetricArchives(root, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    // Five 2 s samples in [t0, t0 + 10) -> mean 30.0, min 10.0, max 50.0.
                    a.append(
                        listOf(
                            MetricPoint(key, t0 + 0.0, 10.0),
                            MetricPoint(key, t0 + 2.0, 20.0),
                            MetricPoint(key, t0 + 4.0, 30.0),
                            MetricPoint(key, t0 + 6.0, 40.0),
                            MetricPoint(key, t0 + 8.0, 50.0),
                            // Inside points must be ignored.
                            MetricPoint(insideKey, t0, 62.0),
                            // Non-finite and > 10 min future points must be ignored.
                            MetricPoint(key, t0 + 10.0, Double.NaN),
                            MetricPoint(key, t0 + 10.0, Double.POSITIVE_INFINITY),
                            MetricPoint(key, now + 601.0, 99.0),
                        ),
                    )
                    // Exact duplicate timestamp replaces rather than averaging.
                    a.append(listOf(MetricPoint(key, t0 + 20.0, 100.0)))
                    a.append(listOf(MetricPoint(key, t0 + 20.0, 200.0)))
                    archives.flush()

                    // Late out-of-order sample arriving after flush for t0 + 10.0.
                    a.append(listOf(MetricPoint(key, t0 + 10.0, 70.0)))
                    archives.flush()

                    assertNull(a.read(insideKey, t0 - 10.0, now + 1000.0))

                    val fine = a.read(key, t0, now + 1000.0)
                    assertNotNull(fine)
                    assertEquals(3, fine.size, "Expected 3 10s slots (t0, t0+10, t0+20)")
                    assertEquals(30.0, fine.avg[0], 1e-3)
                    assertEquals(70.0, fine.avg[1], 1e-3)
                    assertEquals(200.0, fine.avg[2], 1e-3)
                    assertTrue(fine.times[0] < fine.times[1] && fine.times[1] < fine.times[2])

                    val medium = a.read(key, t0, t0 + 2 * 86_400.0)
                    assertNotNull(medium)
                    assertEquals(1, medium.size)
                    // Min/max reflect raw samples (10..200).
                    assertEquals(10.0, medium.min!![0], 1e-3)
                    assertEquals(200.0, medium.max!![0], 1e-3)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun retentionAndSizeLimitAcrossServersRespectOrderAndActiveFile() = runTest {
        val root = tempRoot("archive-retain")
        try {
            val s1 = "https://192.0.2.61:8006"
            val s2 = "https://192.0.2.62:8006"
            val k1 = MetricKey(MetricTarget.Node("n1"), Metric.Cpu)
            val k2 = MetricKey(MetricTarget.Node("n2"), Metric.Cpu)
            val day1 = 1_759_276_800.0 // 2025-10-01 00:00:00 UTC
            var now = day1 + 3600.0

            MetricArchives(root, clock = { now }, limitBytes = 100L * ARCHIVE_MB).use { archives ->
                val a1 = archives.open(s1)
                val a2 = archives.open(s2)
                // Write 3 UTC days of data (Day 1, Day 2, Day 3).
                for (day in 0 until 3) {
                    val base = day1 + day * 86_400.0
                    now = base + 3600.0
                    val pts1 = (0 until 120).map { i -> MetricPoint(k1, base + i * 10.0, 0.2 + day * 0.1) }
                    val pts2 = (0 until 120).map { i -> MetricPoint(k2, base + i * 10.0, 0.5 + day * 0.1) }
                    a1.append(pts1)
                    a2.append(pts2)
                    archives.flush()
                }

                // Advance to Day 5 -> Day 1 and Day 2 10s segments are past 48h retention; 1m & 15m remain.
                now = day1 + 4 * 86_400.0 + 3600.0
                archives.flush()

                val dir1 = root.resolve(serverFolderName(s1))
                assertFalse(Files.exists(dir1.resolve("10s-2025-10-01.rma")), "Day 1 10s segment should be expired")
                assertFalse(Files.exists(dir1.resolve("10s-2025-10-02.rma")), "Day 2 10s segment should be expired")
                assertTrue(Files.exists(dir1.resolve("1m-2025-10-01.rma")), "Day 1 1m segment should still be kept")
                assertTrue(Files.exists(dir1.resolve("15m-2025-10.rma")), "Month 15m segment should still be kept")

                // Write a fresh active Day 5 sample so Day 5's 10s file is the active write file.
                a1.append(listOf(MetricPoint(k1, now - 10.0, 0.9)))
                archives.flush()
                val active10s = dir1.resolve("10s-2025-10-05.rma")
                assertTrue(Files.exists(active10s))

                // Drop limit very low: the old files go first, then the ones being written, until the rest fits.
                archives.setLimit(500L)
                archives.flush()
                assertTrue(scanArchiveUsage(root) <= 500L, "The limit counts the files being written")
                assertFalse(Files.exists(dir1.resolve("10s-2025-10-03.rma")), "Old 10s segment should be pruned by size limit")
                assertFalse(Files.exists(dir1.resolve("1m-2025-10-01.rma")), "Old 1m segment should be pruned by size limit")

                // Writing goes on in a new file.
                a1.append(listOf(MetricPoint(k1, now, 0.7)))
                now += 10.0
                archives.flush()
                assertEquals(0.7, assertNotNull(a1.read(k1, now - 60.0, now)).avg.last(), 1e-3)

                a1.close()
                a2.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun deleteAllLeavesForeignFilesAloneAndWritersStartFresh() = runTest {
        val root = tempRoot("archive-delete")
        try {
            val server = "https://192.0.2.70:8006"
            val key = MetricKey(MetricTarget.Node("pve-del"), Metric.Cpu)
            val t0 = 1_760_000_000.0
            val now = t0 + 60.0

            MetricArchives(root, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.33)))
                    archives.flush()
                    assertTrue(archives.usage.value > 0L)

                    val foreignInServer = root.resolve(serverFolderName(server)).resolve("keep-me.txt")
                    val foreignInRoot = root.resolve("readme.txt")
                    Files.writeString(foreignInServer, "user data")
                    Files.writeString(foreignInRoot, "top level")

                    archives.deleteAll()
                    assertEquals(0L, archives.usage.value)
                    assertTrue(Files.exists(foreignInServer), "Foreign file in server folder must survive deleteAll")
                    assertTrue(Files.exists(foreignInRoot), "Foreign file in root must survive deleteAll")
                    assertNull(a.read(key, t0 - 10.0, t0 + 60.0))

                    // Writer starts fresh immediately after deleteAll.
                    a.append(listOf(MetricPoint(key, t0 + 10.0, 0.77)))
                    archives.flush()
                    val band = a.read(key, t0, t0 + 60.0)
                    assertNotNull(band)
                    assertEquals(1, band.size)
                    assertEquals(0.77, band.avg[0], 1e-3)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun fallbackLayeringGapsAnd6000PointCap() = runTest {
        val root = tempRoot("archive-read-rules")
        try {
            val server = "https://192.0.2.80:8006"
            val key = MetricKey(MetricTarget.Node("pve-layer"), Metric.Cpu)
            val t0 = 1_759_276_800.0 // 2025-10-01 00:00:00 UTC

            // Test gap insertion (> 2.5 steps) and coarser fallback when 10s segment is deleted.
            MetricArchives(root, clock = { t0 + 7200.0 }).use { archives ->
                archives.open(server).use { a ->
                    val pts = ArrayList<MetricPoint>()
                    // 00:00..00:10 (60 samples), then 10 min gap, then 00:20..00:30 (60 samples).
                    for (i in 0 until 60) pts.add(MetricPoint(key, t0 + i * 10.0, 0.2))
                    for (i in 120 until 180) pts.add(MetricPoint(key, t0 + i * 10.0, 0.8))
                    a.append(pts)
                    archives.flush()

                    val withGap = a.read(key, t0, t0 + 2000.0)
                    assertNotNull(withGap)
                    assertTrue(withGap.avg.any { it.isNaN() }, "Expected NaN gap between runs > 2.5 steps apart")
                }
            }

            // Delete 10s file -> short 1-hour read must transparently fall back to 1m data.
            val dir = root.resolve(serverFolderName(server))
            Files.deleteIfExists(dir.resolve("10s-2025-10-01.rma"))
            MetricArchives(root, clock = { t0 + 7200.0 }).use { archives ->
                archives.open(server).use { a ->
                    val fallback = a.read(key, t0, t0 + 2000.0)
                    assertNotNull(fallback, "Expected fallback to 1m when 10s segment is missing")
                    assertEquals(60.0, fallback.stretches.first().step, 1e-6)
                    assertEquals(MetricSource.Archive, fallback.stretches.first().source)
                }
            }

            // Test 6000-point cap on a 90-day 15m series (8,640 raw points -> downsampled <= 6000).
            val root90 = tempRoot("archive-cap")
            try {
                val end = t0 + 90 * 86_400.0
                MetricArchives(root90, clock = { end }).use { archives ->
                    archives.open(server).use { a ->
                        val pts = (0 until 8640).map { i -> MetricPoint(key, t0 + i * 900.0, (i % 100) / 100.0) }
                        a.append(pts)
                        archives.flush()
                        val band = a.read(key, t0, end)
                        assertNotNull(band)
                        assertTrue(band.size <= MAX_READ_POINTS, "Band size ${band.size} exceeded $MAX_READ_POINTS")
                        assertTrue(band.size >= 1000, "Downsampled 90-day band should stay detailed, got ${band.size}")
                    }
                }
            } finally {
                root90.toFile().deleteRecursively()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun aFileCutBeforeItsHeaderIsStartedAgain() = runTest {
        val root = tempRoot("archive-cut")
        try {
            val t0 = 1_760_000_400.0
            val key = MetricKey(MetricTarget.Node("pve-a"), Metric.Cpu)
            // Written by one run and read by the next, so what is read came from the file.
            suspend fun session(from: Double): Int? {
                MetricArchives(root, clock = { from + 60.0 }).use { archives ->
                    archives.open("s").use { a -> a.append((0 until 6).map { MetricPoint(key, from + it * 10.0, it.toDouble()) }) }
                }
                return MetricArchives(root, clock = { from + 60.0 }).use { archives ->
                    archives.open("s").use { a -> a.read(key, from, from + 55.0)?.size }
                }
            }
            assertEquals(6, session(t0))
            val segments = Files.walk(root).use { s -> s.filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("10s-") }.toList() }
            assertEquals(1, segments.size, segments.toString())
            for (length in 0L..7L) {
                FileChannel.open(segments.single(), StandardOpenOption.WRITE).use { it.truncate(length) }
                assertEquals(6, session(t0 + 600.0 * (length + 1)), "cut to $length bytes")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun prepareForWipeAndSetEnabledAndBoundedQueue() = runTest {
        val root = tempRoot("archive-wipe")
        try {
            val server = "https://192.0.2.90:8006"
            val key = MetricKey(MetricTarget.Node("pve-wipe"), Metric.Cpu)
            val t0 = 1_760_000_000.0

            MetricArchives(root, clock = { t0 + 60.0 }, queueCapacity = 1).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.5)))
                    archives.flush()
                    assertTrue(archives.usage.value > 0L)

                    archives.setEnabled(false)
                    a.append(listOf(MetricPoint(key, t0 + 10.0, 0.9)))
                    archives.flush()
                    val band = a.read(key, t0 - 10.0, t0 + 60.0)
                    assertNotNull(band)
                    assertEquals(1, band.size, "Appends while disabled must be ignored")

                    // prepareForWipe releases every file handle so the folder can be deleted cleanly.
                    archives.prepareForWipe()
                    assertTrue(root.toFile().deleteRecursively(), "Root folder must be deletable after prepareForWipe")
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
