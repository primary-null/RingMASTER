package local.ringleader.core.metrics

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import local.ringleader.core.ResourceId

class MetricStoreTest {
    private val guest = MetricTarget.Guest(ResourceId("https://example.test:8006", "", "VM", 100))
    private val cpu = MetricKey(guest, Metric.Cpu)
    private var now = 0.0
    private fun store(keep: Double = METRIC_KEEP_SECONDS, limit: Int = METRIC_POINT_LIMIT) = MetricStore(keep, limit) { now }

    private fun MetricStore.put(vararg times: Double, key: MetricKey = cpu, source: MetricSource = MetricSource.Export) =
        record(times.map { MetricPoint(key, it, it * 2) }, source)

    private fun MetricStore.all(key: MetricKey = cpu) = slice(key, 0.0, 1e12)
    private fun gaps(band: MetricBand) = band.avg.count { it.isNaN() }

    @Test fun samplesComeBackInOrderAndADuplicateTimeReplaces() {
        val store = store()
        store.put(10.0, 20.0, 40.0)
        store.put(30.0)                                      // late: put in its place
        store.record(listOf(MetricPoint(cpu, 20.0, 7.0)), MetricSource.Export)
        val band = store.all()
        assertContentEquals(doubleArrayOf(10.0, 20.0, 30.0, 40.0), band.times)
        assertContentEquals(doubleArrayOf(20.0, 7.0, 60.0, 80.0), band.avg)
        assertEquals(4, store.held)
        assertContentEquals(doubleArrayOf(20.0, 30.0), store.slice(cpu, 20.0, 30.0).times)
        assertEquals(0, store.slice(cpu, 21.0, 29.0).size)
        assertEquals(0, store.all(cpu.copy(metric = Metric.NetIn)).size)
    }

    @Test fun unusableValuesAreNotStored() {
        val store = store()
        val bad = listOf(MetricPoint(cpu, 10.0, Double.NaN), MetricPoint(cpu, Double.POSITIVE_INFINITY, 1.0), MetricPoint(cpu, 20.0, 1.0))
        store.record(bad, MetricSource.Export)
        assertContentEquals(doubleArrayOf(20.0), store.all().times)
    }

    @Test fun aMissedStretchIsOneGapAndASlowSampleIsNot() {
        val store = store()
        store.put(0.0, 10.0, 20.0, 30.0, 54.0, 64.0, 74.0, 200.0, 210.0, 220.0)
        val band = store.all()
        assertEquals(1, gaps(band), "24 s between 10 s samples is late, 126 s is missing")
        assertEquals(137.0, band.times[7])
        assertTrue(band.avg[7].isNaN())
        assertTrue(band.times.toList().zipWithNext().all { (a, b) -> a < b })
    }

    @Test fun aSampleAloneBetweenTwoGapsIsNotJoinedToAnything() {
        val store = store()
        store.put(0.0, 10.0, 20.0, 30.0, 100.0, 170.0, 180.0, 190.0, 200.0)
        assertEquals(2, gaps(store.all()))
    }

    @Test fun aChangeOfStepIsNotAGap() {
        val store = store()
        store.put(0.0, 10.0, 20.0, 30.0)
        store.put(39.0, 41.0, 43.0, 45.0, 47.0, source = MetricSource.Live)
        store.put(57.0, 67.0, 77.0, 87.0)
        val band = store.all()
        assertEquals(0, gaps(band))
        assertEquals(listOf(MetricSource.Export, MetricSource.Live, MetricSource.Export), band.stretches.map { it.source })
        assertEquals(listOf(10.0, 2.0, 10.0), band.stretches.map { it.step })
        assertEquals(39.0 to 47.0, band.stretches[1].from to band.stretches[1].to)
    }

    @Test fun theFirstSamplesAfterAChangeOfSourceAreNotGaps() {
        val store = store()
        store.put(0.0, 2.0, 4.0, 6.0, 8.0, source = MetricSource.Live)
        for (time in listOf(20.0, 30.0, 40.0, 50.0)) {
            store.put(time)
            assertEquals(0, gaps(store.all()), "at $time")
        }
        store.put(200.0)
        assertEquals(1, gaps(store.all()))
    }

    @Test fun aSlowerInventoryIntervalChosenByTheUserIsNotAGap() {
        val store = store()
        store.put(0.0, 10.0, 20.0, 30.0, 40.0, 160.0, 280.0, source = MetricSource.Inventory)
        assertEquals(0, gaps(store.all()))
        store.put(2000.0, source = MetricSource.Inventory)
        assertEquals(1, gaps(store.all()))
    }

    @Test fun onlyThreeHoursAreKept() {
        val store = store()
        for (i in 0..2000) store.put(i * 10.0)
        val band = store.all()
        assertEquals(20_000.0, band.times.last())
        assertTrue(band.times.first() in 20_000.0 - 10_870..20_000.0 - 10_790, "from ${band.times.first()}")
        assertEquals(store.held, band.size)
        assertTrue(band.times.toList().zipWithNext().all { (a, b) -> b - a == 10.0 }, "the ring keeps its order when it wraps")
        val before = store.held
        store.put(100.0)
        assertEquals(before, store.held, "too old to keep")
    }

    @Test fun theTotalNeverPassesTheLimitAndEveryKeyKeepsItsNewest() {
        val store = store(limit = 1000)
        val keys = (1..20).map { cpu.copy(instance = "net$it") }
        for (i in 0..200) keys.forEach { store.put(i * 10.0, key = it) }
        assertTrue(store.held <= 1000, "${store.held}")
        for (key in keys) assertEquals(2000.0, store.all(key).times.last())
        assertEquals(store.held, keys.sumOf { store.all(it).size })
    }

    @Test fun aKeyNothingArrivesForIsForgotten() {
        val store = store(keep = 1000.0)
        val gone = cpu.copy(instance = "net0")
        store.put(10.0, 20.0, key = gone)
        for (i in 0..20) { now = i * 100.0; store.put(now) }
        assertEquals(0, store.all(gone).size)
        assertEquals(store.held, store.all().size)
    }

    @Test fun everyBatchReachesTheListener() {
        val store = store()
        val seen = mutableListOf<List<MetricPoint>>()
        store.listener = { seen += it }
        store.put(1.0, 2.0)
        store.put()
        store.put(3.0)
        assertEquals(listOf(2, 1), seen.map { it.size })
        store.clear()
        assertEquals(0, store.held)
        assertEquals(0, store.all().size)
    }
}
