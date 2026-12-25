package local.ringleader.core.metrics.archive

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricTarget

/** What the archive does over time: when it writes, how it stays under its limit, and samples that are read twice. */
class MetricArchivesUpkeepTest {
    private val server = "https://192.0.2.10:8006"
    private val key = MetricKey(MetricTarget.Node("node-a"), Metric.Cpu)
    private val t0 = 1_760_000_400.0                         // the start of a quarter of an hour
    private val days = 5 * 86_400.0                          // a span that is answered from the 15 min rows

    private fun folder(body: suspend (Path) -> Unit) = runTest {
        val root = Files.createTempDirectory("archive-upkeep")
        try { body(root) } finally { root.toFile().deleteRecursively() }
    }

    private fun samples(from: Double, until: Double, of: MetricKey = key, value: (Double) -> Double) =
        generateSequence(from) { it + 10 }.takeWhile { it < until }.map { MetricPoint(of, it, value(it)) }.toList()

    /** One run of the app: opens the archive, appends each batch, reads and closes. */
    private suspend fun session(root: Path, now: Double, vararg batches: List<MetricPoint>, read: suspend (OpenArchive) -> Unit = {}) {
        MetricArchives(root, clock = { now }).use { archives ->
            archives.open(server).use { a -> batches.forEach(a::append); read(a) }
        }
    }

    private fun MetricBand?.single(avg: Double, min: Double, max: Double) {
        val band = assertNotNull(this)
        assertEquals(1, band.size)
        assertEquals(avg, band.avg[0], 1e-3); assertEquals(min, band.min!![0], 1e-3); assertEquals(max, band.max!![0], 1e-3)
    }

    @Test fun aSlotIsWrittenOnceAndOnlyWhenItHasEnded() = folder { root ->
        var now = t0
        MetricArchives(root, clock = { now }).use { archives ->
            val a = archives.open(server)
            val file = root.resolve(serverFolderName(server)).resolve(ArchiveResolution.Coarse15m.segmentFileName((t0 * 1000).toLong()))
            fun rows(): Int {
                val all = SampleList(hasMinMax = true)
                val index = scanSegmentFile(file, ArchiveResolution.Coarse15m, now)
                readIndexedKeySamples(file, ArchiveResolution.Coarse15m, index, 1, 0, Long.MAX_VALUE, all)
                return all.size
            }
            for (part in 0 until 3) {
                a.append(samples(t0 + part * 300, t0 + (part + 1) * 300) { it - t0 })
                now = t0 + (part + 1) * 300 - 5
                archives.flush()
                assertFalse(Files.exists(file), "the quarter of an hour is not over")
                assertEquals(1, a.read(key, t0, t0 + days)?.size, "it is drawn all the same")
            }
            now = t0 + 901
            archives.flush(); archives.flush()
            assertEquals(1, rows())
            a.append(samples(t0 + 900, t0 + 960) { 5.0 })
        }
        session(root, t0 + 2000) { a -> assertEquals(2, a.read(key, t0, t0 + days)?.size, "closing writes what is unfinished") }
    }

    @Test fun theLimitCountsTheFilesBeingWritten() = folder { root ->
        var now = t0 + 3600
        MetricArchives(root, clock = { now }, limitBytes = 3_000L).use { archives ->
            val a = archives.open(server)
            a.append(samples(t0, t0 + 3600) { it - t0 })
            archives.flush()
            assertTrue(scanArchiveUsage(root) <= 3_000L, "${scanArchiveUsage(root)} bytes")
            assertEquals(scanArchiveUsage(root), archives.usage.value)
            assertNotNull(a.read(key, t0, t0 + days), "the coarse rows are kept the longest")
            a.append(samples(t0 + 3600, t0 + 3660) { 7.0 })
            now += 60
            archives.flush()
            assertEquals(6, a.read(key, t0 + 3600, t0 + 3659)?.size, "writing goes on")
            assertNull(archives.problem.value)
        }
    }

    @Test fun theLimitCountsTheDictionaries() = folder { root ->
        val now = t0 + 60
        val other = MetricKey(MetricTarget.Node("node-b"), Metric.Cpu)
        MetricArchives(root, clock = { now }).use { archives ->
            archives.open("https://192.0.2.11:8006").use { it.append(samples(t0, t0 + 60) { 1.0 }) }
            val a = archives.open(server)
            a.append(samples(t0, t0 + 60) { 1.0 })
            archives.flush()
            archives.setLimit(10L)
            archives.flush()
            assertEquals(0L, scanArchiveUsage(root))
            // Numbers start again, and nobody gets the values of another.
            archives.setLimit(ARCHIVE_MB)
            a.append(samples(t0, t0 + 60, other) { 2.0 }); a.append(samples(t0, t0 + 60) { 3.0 })
            archives.flush()
        }
        session(root, now) { a ->
            assertEquals(setOf(2.0), a.read(other, t0, now)?.avg?.toSet())
            assertEquals(setOf(3.0), a.read(key, t0, now)?.avg?.toSet())
        }
    }

    @Test fun timeThatIsReadTwiceCountsOnce() = folder { root ->
        val value = { t: Double -> if (t < t0 + 600) 0.0 else 90.0 }
        // As after connecting: the last five minutes, then the last half hour with the same five minutes in it.
        session(root, t0 + 900, samples(t0 + 600, t0 + 900, value = value), samples(t0, t0 + 900, value = value)) { a ->
            a.read(key, t0, t0 + days).single(30.0, 0.0, 90.0)
        }
        session(root, t0 + 910) { a -> a.read(key, t0, t0 + days).single(30.0, 0.0, 90.0) }
    }

    @Test fun aSlotThatTwoSessionsSawIsJoined() = folder { root ->
        session(root, t0 + 300, samples(t0, t0 + 300) { 0.0 })
        session(root, t0 + 630, samples(t0 + 330, t0 + 630) { 90.0 }) { a -> a.read(key, t0, t0 + days).single(45.0, 0.0, 90.0) }
        session(root, t0 + 640) { a -> a.read(key, t0, t0 + days).single(45.0, 0.0, 90.0) }
        // A third one reads the same time again from the server, and a little more.
        session(root, t0 + 900, samples(t0 + 330, t0 + 930) { if (it < t0 + 630) 90.0 else 60.0 })
        // 30 slots at 0, 30 at 90 and 30 at 60, of which the last three lie in the next quarter of an hour.
        session(root, t0 + 940) { a ->
            val band = assertNotNull(a.read(key, t0, t0 + 899 + days))
            assertEquals((30 * 90.0 + 27 * 60.0) / 87, band.avg[0], 1e-3)
        }
        // The part of a minute, which the first run left unfinished.
        session(root, t0 + 86_400 + 30, samples(t0 + 86_400, t0 + 86_430) { 10.0 })
        session(root, t0 + 86_400 + 60, samples(t0 + 86_430, t0 + 86_460) { 20.0 })
        session(root, t0 + 86_470) { a -> assertEquals(15.0, assertNotNull(a.read(key, t0 + 86_400, t0 + 3 * 86_400)).avg[0], 1e-3) }
    }

    @Test fun aRollupFileInTheFirstFormIsStartedAgain() = folder { root ->
        val dir = Files.createDirectories(root.resolve(serverFolderName(server)))
        val file = dir.resolve(ArchiveResolution.Coarse15m.segmentFileName((t0 * 1000).toLong()))
        Files.write(file, "RMAS".toByteArray() + byteArrayOf(0, 1, ArchiveResolution.Coarse15m.code, 0) + ByteArray(40) { 7 })
        session(root, t0 + 900) { a -> assertNull(a.read(key, t0, t0 + days)) }
        session(root, t0 + 900, samples(t0, t0 + 900) { 4.0 })
        session(root, t0 + 910) { a -> a.read(key, t0, t0 + days).single(4.0, 4.0, 4.0) }
    }

    @Test fun aServerOpenedAgainAtOnceIsStillWritten() = folder { root ->
        val gate = CountDownLatch(1)
        // The archive's own thread stands still until both sessions are in its queue.
        val clock = { if (Thread.currentThread().name == "ringmaster-metric-archive") gate.await(); t0 + 60 }
        MetricArchives(root, clock = clock).use { archives ->
            val first = archives.open(server)
            first.append(samples(t0, t0 + 30) { 1.0 })
            first.close()
            val second = archives.open(server)
            second.append(samples(t0 + 30, t0 + 50) { 2.0 })
            gate.countDown()
            archives.flush()
            second.append(samples(t0 + 50, t0 + 60) { 3.0 })
            assertEquals(listOf(1.0, 1.0, 1.0, 2.0, 2.0, 3.0), second.read(key, t0, t0 + 60)?.avg?.toList())
        }
        session(root, t0 + 60) { a -> assertEquals(6, a.read(key, t0, t0 + 60)?.size) }
    }

    @Test fun samplesAreJudgedByTheServersClock() = folder { root ->
        MetricArchives(root, clock = { t0 }).use { archives ->
            archives.open(server).use { a ->
                a.append(samples(t0 + 3500, t0 + 3600) { 1.0 })
                assertNull(a.read(key, t0 + 3000, t0 + 4000), "an hour ahead of a server with our clock is a mistake")
                a.serverAhead(3600.0)
                a.append(samples(t0 + 3500, t0 + 3600) { 1.0 })
                a.append(samples(t0 + 4300, t0 + 4310) { 1.0 })
                assertEquals(10, a.read(key, t0 + 3000, t0 + 5000)?.size)
            }
        }
    }

    @Test fun aFullDictionaryTakesNoNewKeysAndNeverReusesANumber() = folder { root ->
        val file = root.resolve(DICT_FILE_NAME)
        fun name(i: Int) = MetricKey(MetricTarget.Node("node-$i"), Metric.Cpu)
        val given = HashMap<MetricKey, Int>()
        val dictionary = ArchiveDictionary(file, maxBytes = 2_000)
        for (i in 0 until 200) {
            dictionary.getOrAssign(name(i))?.let { given[name(i)] = it }
            if (i % 3 == 0) dictionary.flushPending()
        }
        dictionary.flushPending(); dictionary.close()
        assertTrue(given.size in 20..100, "${given.size}")
        assertTrue(Files.size(file) <= 2_000)
        val again = ArchiveDictionary(file, maxBytes = 2_000)
        assertEquals<Map<MetricKey, Int?>>(given, given.keys.associateWith { again.idOf(it) })
        assertNull(again.getOrAssign(name(500)))
        again.close()
    }
}
