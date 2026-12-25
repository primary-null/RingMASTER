package local.ringleader.core.metrics

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.ResourceId

@OptIn(ExperimentalCoroutinesApi::class)
class MetricReaderTest {
    private val now = 1_000_000_000.0                        // 2001-09-09 01:46:40 UTC
    private val guest = MetricTarget.Guest(ResourceId("https://example.test:8006", "", "VM", 100))
    private val cpu = MetricKey(guest, Metric.Cpu)
    private val disk = MetricKey(guest, Metric.DiskRead, "scsi0")
    private val store = MetricStore { now }
    private val asked = mutableListOf<String>()
    private var answer: suspend (String) -> InspectionSection<List<HistoryPoint>> = { InspectionSection(emptyList()) }

    private fun reader(archive: MetricArchive? = null) = MetricReader(store, ServerHistoryBands({ _, timeframe, cf ->
        asked += "$timeframe $cf"; answer(cf)
    }, { now }), { archive }, { now }) { ZoneOffset.UTC }

    private fun local(from: Double, to: Double, step: Double = 10.0, value: Double = 0.5, key: MetricKey = cpu) {
        val points = generateSequence(from) { it + step }.takeWhile { it <= to }.map { MetricPoint(key, it, value) }.toList()
        store.record(points, MetricSource.Export)
    }

    private fun rows(from: Double, to: Double, step: Double, value: (Double) -> Double? = { 0.1 }) =
        generateSequence(from) { it + step }.takeWhile { it <= to }.map { HistoryPoint(it, mapOf("cpu" to value(it))) }.toList()

    private suspend fun MetricReader.line(key: MetricKey, back: Double) = read(MetricRequest(listOf(key), now - back, now))
    private fun MetricBand.rising() = times.toList().zipWithNext().all { (a, b) -> a < b }
    private fun MetricBand.gaps() = avg.count { it.isNaN() }

    @Test fun memoryAloneAnswersWhatItCovers() = runTest {
        local(now - 1800, now - 5)
        val answer = reader().line(cpu, 900.0)
        val band = answer.bands.getValue(cpu)
        assertEquals(emptyList(), asked)
        assertTrue(band.times.first() >= now - 900)
        assertEquals(listOf(MetricSource.Export), band.stretches.map { it.source })
        assertNull(band.min); assertNull(band.max); assertNull(answer.note)
        assertFalse(answer.historyFailed)
    }

    @Test fun olderTimeComesFromTheServerWithoutOverlapOrGap() = runTest {
        local(now - 1805, now - 5)
        answer = { InspectionSection(rows(now - 4200, now, 60.0)) }
        val band = reader().line(cpu, 3600.0).bands.getValue(cpu)
        assertEquals(listOf("hour AVERAGE"), asked)
        assertTrue(band.rising())
        assertEquals(0, band.gaps())
        assertEquals(listOf(MetricSource.ServerHistory, MetricSource.Export), band.stretches.map { it.source })
        assertEquals(listOf(60.0, 10.0), band.stretches.map { it.step })
        val own = band.times.indices.filter { band.times[it] >= now - 1805 }
        assertTrue(own.all { band.avg[it] == 0.5 }, "local samples win where both exist")
        val last = band.times.filter { it < now - 1805 }.max()
        assertTrue(last + 60 <= now - 1805, "a row that reaches into local time is left out")
        assertTrue(band.times.first() >= now - 3600)
    }

    @Test fun aLocalGapIsFilledOnlyWhereTheServerKnowsMore() = runTest {
        local(now - 3600, now - 2400); local(now - 1200, now - 5)
        answer = { InspectionSection(rows(now - 4200, now, 60.0) { if (it < now - 1800) 0.1 else null }) }
        val band = reader().line(cpu, 3600.0).bands.getValue(cpu)
        assertTrue(band.rising())
        assertEquals(1, band.gaps())
        val gap = band.times[band.avg.indexOfFirst { it.isNaN() }]
        assertTrue(gap in now - 1860..now - 1200, "$gap")
        assertFalse(band.avg.any { it == 0.0 }, "nothing is invented")
        // The server has nothing either: the gap stays as it was.
        answer = { InspectionSection(rows(now - 4200, now, 60.0) { null }) }
        val still = reader().line(cpu, 3600.0).bands.getValue(cpu)
        assertEquals(1, still.gaps())
        assertTrue(still.avg.all { it.isNaN() || it == 0.5 })
    }

    @Test fun aLongRangeUsesBothConsolidations() = runTest {
        local(now - 1800, now - 5)
        answer = { cf -> InspectionSection(rows(now - 86_400, now, 1800.0) { if (cf == "MAX") 0.9 else 0.1 }) }
        val band = reader().line(cpu, 80_000.0).bands.getValue(cpu)
        assertEquals(listOf("day AVERAGE", "day MAX"), asked)
        assertEquals(0.9, assertNotNull(band.max).first())
        assertTrue(assertNotNull(band.max).last().isNaN(), "a single local sample has no highest")
        assertNull(band.min)
        assertEquals(0, band.gaps())
    }

    @Test fun aLongLineIsReducedAndKeepsItsPeaksAndGaps() = runTest {
        val points = (0 until 5000).filter { it !in 2000 until 2600 }.map { MetricPoint(cpu, now - 10_000 + it * 2, if (it == 1234) 1.0 else 0.2) }
        store.record(points, MetricSource.Live)
        val band = reader().line(cpu, 10_000.0).bands.getValue(cpu)
        assertTrue(band.size in 1000..1502, "${band.size}")
        assertTrue(band.rising())
        assertEquals(1, band.gaps())
        assertEquals(1.0, assertNotNull(band.max).filter { !it.isNaN() }.max())
        assertEquals(0.2, assertNotNull(band.min).filter { !it.isNaN() }.min())
        assertTrue(band.avg.filter { !it.isNaN() }.max() < 1.0)
        assertTrue(band.stretches.all { it.step > 6 }, "a point stands for several samples")
    }

    @Test fun aDiskHasNoServerHistoryAndTheNoteSaysSinceWhen() = runTest {
        local(now - 600, now - 5, key = disk)
        val answer = reader().line(disk, 3600.0)
        assertEquals(emptyList(), asked)
        assertTrue(assertNotNull(answer.note).contains("01:36"), answer.note)
        assertEquals(setOf(disk), answer.bands.keys)
        val none = reader().line(disk.copy(instance = "scsi1"), 3600.0)
        assertTrue(none.bands.isEmpty())
        assertTrue(assertNotNull(none.note).contains("none have been read yet"), none.note)
        assertNull(reader().line(disk, 500.0).note)
    }

    @Test fun manyKeysOfOneTargetShareOneRead() = runTest {
        answer = { InspectionSection(rows(now - 4200, now, 60.0)) }
        val keys = listOf(Metric.Cpu, Metric.MemoryUsed, Metric.NetIn, Metric.NetOut).map { MetricKey(guest, it) }
        val answer = reader().read(MetricRequest(keys, now - 3600, now))
        assertEquals(listOf("hour AVERAGE"), asked)
        assertEquals(setOf(cpu), answer.bands.keys, "a key without values has no entry")
    }

    @Test fun aFailedHistoryKeepsTheLocalPartAndSaysWhy() = runTest {
        local(now - 600, now - 5)
        answer = { InspectionSection(error = "Not permitted for this token") }
        val answer = reader().line(cpu, 3600.0)
        assertEquals("Older values are missing. Not permitted for this token", answer.note)
        assertTrue(answer.historyFailed)
        assertEquals(now - 600, answer.bands.getValue(cpu).times.first())
    }

    @Test fun theArchiveComesBeforeTheServer() = runTest {
        local(now - 600, now)
        val kept = object : MetricArchive {
            override fun append(points: List<MetricPoint>) = Unit
            override suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand {
                val times = DoubleArray(360) { now - 3600 + it * 10 }
                return MetricBand(times, DoubleArray(360) { 0.3 }, stretches = listOf(MetricStretch(times.first(), times.last(), 10.0, MetricSource.Archive)))
            }
        }
        val band = reader(kept).line(cpu, 3600.0).bands.getValue(cpu)
        assertEquals(emptyList(), asked)
        assertEquals(listOf(MetricSource.Archive, MetricSource.Export), band.stretches.map { it.source })
        assertEquals(0, band.gaps())
        assertEquals(361, band.size)
    }

    @Test fun anAnswerForAnEarlierSessionIsDropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); InspectionSection(rows(now - 4200, now, 60.0)) }
        val reader = reader()
        val pending = async { reader.line(cpu, 3600.0) }
        runCurrent()
        reader.clear()
        gate.complete(Unit)
        assertTrue(pending.await().bands.isEmpty())
    }

    @Test fun anEmptyRangeAsksNothing() = runTest {
        assertTrue(reader().read(MetricRequest(listOf(cpu), now, now - 10)).bands.isEmpty())
        assertEquals(emptyList(), asked)
    }

    @Test fun whatIsSavedIsNotReadAgainForEverySample() = runTest {
        var time = now
        var reads = 0
        val saved = object : MetricArchive {
            override fun append(points: List<MetricPoint>) = Unit
            override suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand {
                reads++
                val times = generateSequence(from) { it + 10 }.takeWhile { it <= now - 1000 }.toList().toDoubleArray()
                val stretch = MetricStretch(times.first(), times.last(), 10.0, MetricSource.Archive)
                return MetricBand(times, DoubleArray(times.size) { 0.3 }, stretches = listOf(stretch))
            }
        }
        val reader = MetricReader(store, ServerHistoryBands({ _, _, _ -> InspectionSection(emptyList()) }, { time }), { saved }, { time }) { ZoneOffset.UTC }
        suspend fun line() = reader.read(MetricRequest(listOf(cpu), time - 3600, time)).bands.getValue(cpu)
        line()
        repeat(10) { time += 2; local(time, time); assertEquals(time, line().times.last(), "the newest sample is there") }
        assertEquals(1, reads)
        assertTrue(line().times.first() >= time - 3600, "nothing from before the window")
        time += 20; line()
        assertEquals(2, reads)
        reader.clear(); line()
        assertEquals(3, reads, "another session has its own")
    }
}
