package local.ringleader.core.metrics

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.ResourceId

@OptIn(ExperimentalCoroutinesApi::class)
class ServerHistoryBandsTest {
    private val node = MetricTarget.Node("node-a")
    private val vm = MetricTarget.Guest(ResourceId("https://example.test:8006", "", "VM", 100))
    private val container = MetricTarget.Guest(ResourceId("https://example.test:8006", "", "Container", 101))
    private fun row(time: Double, vararg values: Pair<String, Double?>) = HistoryPoint(time, mapOf(*values))
    private fun MetricRows.list() = (0 until size).map { time(it) to avg(it) }

    @Test fun theSmallestTimeframeThatReachesIsUsed() {
        assertEquals("hour", historyTimeframe(3600.0))
        assertEquals("hour", historyTimeframe(3630.0))
        assertEquals("day", historyTimeframe(2 * 3600.0))
        assertEquals("day", historyTimeframe(86_400.0))
        assertEquals("week", historyTimeframe(3 * 86_400.0))
        assertEquals("month", historyTimeframe(20 * 86_400.0))
        assertEquals("year", historyTimeframe(100 * 86_400.0))
        assertEquals("year", historyTimeframe(1000 * 86_400.0))
    }

    @Test fun fieldsMapToTheirMetric() {
        val values = row(1.0, "cpu" to 0.5, "maxcpu" to 4.0, "mem" to 1.0, "memused" to 2.0, "iowait" to 0.1, "loadavg" to 3.0, "used" to 9.0,
            "rootused" to 5.0, "disk" to 0.0, "memhost" to 6.0, "arcsize" to 7.0, "pressurecpufull" to 8.0)
        fun of(target: MetricTarget, metric: Metric) = historyField(MetricKey(target, metric))?.invoke(values)
        assertEquals(0.5, of(vm, Metric.Cpu))
        assertEquals(2.0, of(vm, Metric.CpuCores))
        assertEquals(1.0, of(vm, Metric.MemoryUsed))
        assertEquals(2.0, of(node, Metric.MemoryUsed))
        assertEquals(6.0, of(vm, Metric.MemoryHost))
        assertEquals(0.1, of(node, Metric.CpuWait))
        assertEquals(3.0, of(node, Metric.Load1))
        assertEquals(5.0, of(node, Metric.DiskUsed))
        assertEquals(7.0, of(node, Metric.ZfsCache))
        assertEquals(8.0, of(vm, Metric.PressureCpuFull))
        assertEquals(9.0, of(MetricTarget.Storage("node-a", "local"), Metric.DiskUsed))
        assertNull(of(vm, Metric.DiskUsed), "Proxmox writes 0 for a VM because it does not know")
        assertEquals(0.0, of(container, Metric.DiskUsed))
        assertNull(historyField(MetricKey(vm, Metric.DiskRead, "scsi0")))
        assertNull(historyField(MetricKey(vm, Metric.DiskLatency)))
        assertNull(historyField(MetricKey(node, Metric.Load5)))
    }

    @Test fun aMissingValueIsAGapAndNeverZero() {
        val rows = listOf(row(0.0, "cpu" to 0.1), row(60.0, "cpu" to null), row(120.0), row(180.0, "cpu" to 0.3))
        val out = assertNotNull(ServerHistory(rows, null, null).rows(MetricKey(vm, Metric.Cpu), 0.0, 1e6, 1e6))
        assertContentEquals(listOf(0.1, Double.NaN, Double.NaN, 0.3), out.list().map { it.second })
        assertNull(ServerHistory(rows, null, null).rows(MetricKey(vm, Metric.NetIn), 0.0, 1e6, 1e6), "no value at all is no line")
    }

    @Test fun coarseAndFineRowsInOneAnswerKeepTheirOwnSteps() {
        val coarse = (0 until 6).map { row(it * 1800.0, "cpu" to 0.1) }
        val fine = (0 until 6).map { row(10_800 + it * 60.0, "cpu" to 0.2) }
        val out = assertNotNull(ServerHistory(coarse + fine, null, null).rows(MetricKey(vm, Metric.Cpu), 0.0, 1e6, 1e6))
        assertEquals(12, out.size, "a change of step is not a gap")
        assertEquals(List(6) { 1800.0 } + List(6) { 60.0 }, (0 until 12).map(out::step))
        val band = assertNotNull(out.toBand())
        assertEquals(listOf(1800.0, 60.0), band.stretches.map { it.step })
    }

    @Test fun aStepThatHasNotEndedIsLeftOut() {
        val rows = (0..3).map { row(it * 60.0, "cpu" to 0.1) }
        val out = assertNotNull(ServerHistory(rows, null, null).rows(MetricKey(vm, Metric.Cpu), 0.0, 1e6, 200.0))
        assertEquals(listOf(0.0, 60.0, 120.0), out.list().map { it.first })
    }

    @Test fun rowsTheServerLeftOutAreAGap() {
        val rows = (0..5).map { row(it * 60.0, "cpu" to 0.1) } + (0..5).map { row(3000 + it * 60.0, "cpu" to 0.1) }
        val out = assertNotNull(ServerHistory(rows, null, null).rows(MetricKey(vm, Metric.Cpu), 0.0, 1e6, 1e6))
        assertEquals(1, out.list().count { it.second.isNaN() })
        assertEquals(60.0, out.step(5))
    }

    @Test fun theHighestValueComesFromMaxAndTheLowestIsUnknown() {
        val average = (0..3).map { row(it * 1800.0, "cpu" to 0.2) }
        val highest = listOf(row(0.0, "cpu" to 0.9), row(1800.0, "cpu" to null), row(3600.0, "cpu" to 0.1), row(5400.0, "cpu" to 0.2))
        val band = assertNotNull(assertNotNull(ServerHistory(average, highest, null).rows(MetricKey(vm, Metric.Cpu), 0.0, 1e6, 1e6)).toBand())
        assertNull(band.min)
        assertContentEquals(doubleArrayOf(0.9, Double.NaN, Double.NaN, 0.2), band.max, "a highest value below the average is not believed")
    }

    @Test fun oneReadServesEveryoneForAMinute() = runTest {
        val asked = mutableListOf<String>()
        var fail = false
        val bands = ServerHistoryBands({ target, timeframe, cf ->
            delay(100)
            asked += "$target $timeframe $cf"
            if (fail) InspectionSection(error = "No") else InspectionSection(listOf(row(0.0, "cpu" to 0.1)))
        }) { currentTime / 1000.0 }
        List(5) { async { bands.history(node, "day") } }.awaitAll()
        assertEquals(listOf("$node day AVERAGE", "$node day MAX"), asked)
        delay(50_000); bands.history(node, "day")
        assertEquals(2, asked.size)
        delay(15_000); bands.history(node, "day")
        assertEquals(4, asked.size)
        bands.history(node, "hour")
        assertEquals(5, asked.size, "over an hour the highest is the average")
        fail = true
        assertEquals("No", bands.history(vm, "hour").error)
        delay(5_000); bands.history(vm, "hour")
        assertEquals(6, asked.size)
        delay(6_000); bands.history(vm, "hour")
        assertEquals(7, asked.size, "a failure is tried again sooner")
    }

    @Test fun atMostTwoReadsRunAtOnceAndAnErrorBecomesASentence() = runTest {
        var running = 0
        var most = 0
        val bands = ServerHistoryBands({ target, _, _ ->
            most = maxOf(most, ++running); delay(100); running--
            if (target == node) error("Broken") else InspectionSection(emptyList())
        }) { currentTime / 1000.0 }
        val targets = List(6) { MetricTarget.Node("node-$it") } + node
        val answers = targets.map { async { bands.history(it, "week") } }.awaitAll()
        assertEquals(2, most)
        assertEquals("Broken", answers.last().error)
        assertTrue(answers.dropLast(1).all { it.error == null })
    }

    @Test fun aLongListIsReadAtASteadyPace() = runTest {
        val starts = mutableListOf<Long>()
        val bands = ServerHistoryBands({ _, _, _ ->
            starts += currentTime; delay(50)
            InspectionSection(listOf(row(0.0, "cpu" to 0.1)))
        }) { currentTime / 1000.0 }
        val targets = List(150) { MetricTarget.Node("node-$it") }
        targets.map { async { bands.history(it, "hour") } }.awaitAll()
        assertEquals(150, starts.size)
        assertTrue(starts[3] <= 100, "one page fills at once: ${starts.take(5)}")
        for (i in 0 until starts.size - 10) assertTrue(starts[i + 9] - starts[i] >= 2_500, "ten reads take time: ${starts.subList(i, i + 10)}")
        assertTrue(starts.last() in 70_000..76_000, "about two a second: ${starts.last()}")
        // The list asks again before the last ones were read: nothing is sent twice.
        targets.map { async { bands.history(it, "hour") } }.awaitAll()
        assertEquals(150, starts.size)
    }

    @Test fun aListThatIsLeftLeavesNoQueueBehind() = runTest {
        val starts = mutableListOf<Long>()
        val bands = ServerHistoryBands({ _, _, _ -> starts += currentTime; InspectionSection(emptyList()) }) { currentTime / 1000.0 }
        val list = List(100) { launch { bands.history(MetricTarget.Node("node-$it"), "hour") } }
        delay(2_100)
        list.forEach { it.cancel() }
        val before = starts.size
        assertTrue(before in 5..9, "$before")
        bands.history(node, "hour")
        assertEquals(before + 1, starts.size)
        assertTrue(currentTime <= 2_700, "$currentTime")
    }
}
