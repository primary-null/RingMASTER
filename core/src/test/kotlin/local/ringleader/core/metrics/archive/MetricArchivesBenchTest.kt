package local.ringleader.core.metrics.archive

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricTarget

/**
 * Scale check: 50 guests x 14 keys x 48 hours at 10 s (12.1M samples + 1 min & 15 min rollups).
 * Measures disk usage and 30-min / 7-day read latency and asserts sane bounds.
 */
class MetricArchivesBenchTest {
    @Test fun fiftyGuestsFourteenKeysFortyEightHoursBenchmark() = runTest(timeout = 60.seconds) {
        val root = Files.createTempDirectory("archive-bench")
        try {
            val server = "https://192.0.2.99:8006"
            val guestCount = 50
            val metrics = listOf(
                Metric.Cpu, Metric.CpuCores, Metric.CpuWait,
                Metric.MemoryUsed, Metric.MemoryTotal, Metric.MemoryHost,
                Metric.NetIn, Metric.NetOut,
                Metric.DiskRead, Metric.DiskWrite,
                Metric.DiskReadOps, Metric.DiskWriteOps,
                Metric.DiskUsed, Metric.DiskTotal,
            )
            val keys = ArrayList<MetricKey>(guestCount * metrics.size)
            for (g in 0 until guestCount) {
                val res = ResourceId(server, "", "VM", 100 + g)
                val target = MetricTarget.Guest(res)
                for (m in metrics) keys.add(MetricKey(target, m))
            }

            val startSec = 1_760_000_400.0 // aligned UTC timestamp
            val hours = 48
            val ticksPerHour = 360 // 10 s steps
            val endSec = startSec + hours * 3600.0
            var now = endSec

            val genStartNs = System.nanoTime()
            MetricArchives(
                root = root,
                clock = { now },
                limitBytes = 500L * ARCHIVE_MB,
                queueCapacity = 2048,
            ).use { archives ->
                archives.open(server).use { a ->
                    // Generate 48 hours of 10 s samples directly, flushing each hour to keep queue lossless and RAM low.
                    for (h in 0 until hours) {
                        for (tick in 0 until ticksPerHour) {
                            val t = startSec + (h * ticksPerHour + tick) * 10.0
                            val batch = ArrayList<MetricPoint>(keys.size)
                            val wave = ((h * 31 + tick) % 100) / 100.0
                            for (idx in keys.indices) {
                                batch.add(MetricPoint(keys[idx], t, wave + (idx % 7) * 0.05))
                            }
                            a.append(batch)
                        }
                        archives.flush()
                    }
                }
            }
            val genMs = (System.nanoTime() - genStartNs) / 1_000_000L
            val diskBytes = scanArchiveUsage(root)
            val diskMb = diskBytes / (1024.0 * 1024.0)

            // Reopen fresh to measure cold (index build) and warm (indexed) reads.
            val probeKey = keys[keys.size / 2]
            MetricArchives(root, clock = { now }, limitBytes = 500L * ARCHIVE_MB).use { archives ->
                archives.open(server).use { a ->
                    val cold30Start = System.nanoTime()
                    val band30Cold = a.read(probeKey, endSec - 1800.0, endSec)
                    val cold30Ms = (System.nanoTime() - cold30Start) / 1_000_000L

                    val warm30Start = System.nanoTime()
                    val band30Warm = a.read(probeKey, endSec - 1800.0, endSec)
                    val warm30Ms = (System.nanoTime() - warm30Start) / 1_000_000L

                    val cold7dStart = System.nanoTime()
                    val band7dCold = a.read(probeKey, endSec - 7 * 86_400.0, endSec)
                    val cold7dMs = (System.nanoTime() - cold7dStart) / 1_000_000L

                    val warm7dStart = System.nanoTime()
                    val band7dWarm = a.read(probeKey, endSec - 7 * 86_400.0, endSec)
                    val warm7dMs = (System.nanoTime() - warm7dStart) / 1_000_000L

                    println(
                        "ARCHIVE_BENCH: 50x14x48h write=${genMs}ms disk=%.2fMB "
                            .format(diskMb) +
                            "read30m(cold=${cold30Ms}ms,warm=${warm30Ms}ms,pts=${band30Warm?.size}) " +
                            "read7d(cold=${cold7dMs}ms,warm=${warm7dMs}ms,pts=${band7dWarm?.size})",
                    )

                    assertNotNull(band30Cold)
                    assertNotNull(band30Warm)
                    assertTrue(band30Warm.size in 175..185, "Expected ~180 10s samples in 30 min, got ${band30Warm.size}")
                    assertNotNull(band7dCold)
                    assertNotNull(band7dWarm)
                    assertTrue(band7dWarm.size in 185..200, "Expected ~192 15m samples in 48h of 7d window, got ${band7dWarm.size}")

                    assertTrue(diskBytes in (30L * ARCHIVE_MB)..(200L * ARCHIVE_MB), "Disk usage %.2f MB out of sane bounds".format(diskMb))
                    assertTrue(cold30Ms < 5_000L, "Cold 30-min read took ${cold30Ms}ms")
                    assertTrue(warm30Ms < 500L, "Warm 30-min read took ${warm30Ms}ms")
                    assertTrue(cold7dMs < 3_000L, "Cold 7-day read took ${cold7dMs}ms")
                    assertTrue(warm7dMs < 500L, "Warm 7-day read took ${warm7dMs}ms")
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
