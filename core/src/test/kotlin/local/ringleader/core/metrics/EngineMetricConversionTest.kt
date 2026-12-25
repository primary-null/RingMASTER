package local.ringleader.core.metrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.guesthelper.EngineMetricsReply
import local.ringleader.core.guesthelper.EngineSeries

/** What the Engine's counters become, with numbers worked out by hand. */
class EngineMetricConversionTest {
    private val node = MetricTarget.Node("node-a")
    private val inside = MetricTarget.Inside(node)
    private val start = 1_700_000_000_000L
    private fun counter(name: String, instance: String = "") = EngineSeries(name, instance, true, null)
    private fun gauge(name: String, instance: String = "", limit: Double? = null) = EngineSeries(name, instance, false, limit)

    private fun reply(series: List<EngineSeries>, vararg rows: Pair<Int, List<Double?>>, run: String = "a", cores: Int = 4) = EngineMetricsReply(
        run, start + 1_000_000, cores, start, false, series, LongArray(rows.size) { start + rows[it].first * 1000L },
        rows.map { (_, values) -> DoubleArray(values.size) { values[it] ?: Double.NaN } },
    )

    private fun convert(reply: EngineMetricsReply, step: Int = 10, by: EngineMetricConversion = EngineMetricConversion(node, step)) =
        by.convert(reply) { (it - start) / 1000.0 }
    private fun List<MetricPoint>.of(metric: Metric, instance: String? = null) =
        filter { it.key == MetricKey(inside, metric, instance) }.associate { it.time to it.value }

    @Test fun processorTimeIsAShareOfAllThreads() {
        val series = listOf("cpu.user", "cpu.system", "cpu.wait", "cpu.irq", "cpu.steal", "cpu.guest").map { counter(it) }
        // Ten seconds of four threads are 40,000 ms.
        val points = convert(reply(series, 0 to List(6) { 1000.0 }, 10 to listOf(9000.0, 3000.0, 21_000.0, 1400.0, 1200.0, 5000.0)))
        assertEquals(mapOf(10.0 to 0.2), points.of(Metric.CpuPrograms))
        assertEquals(mapOf(10.0 to 0.05), points.of(Metric.CpuKernel))
        assertEquals(mapOf(10.0 to 0.5), points.of(Metric.CpuWait))
        assertEquals(mapOf(10.0 to 0.01), points.of(Metric.CpuInterrupts))
        assertEquals(mapOf(10.0 to 0.005), points.of(Metric.CpuStolen))
        assertEquals(mapOf(10.0 to 0.1), points.of(Metric.CpuGuests))
        // 8000 + 2000 + 400 + 200 + 4000 ms of work; waiting for a disk is idle time.
        assertEquals(0.365, points.of(Metric.Cpu).getValue(10.0), 1e-12)
    }

    @Test fun theWholeNeedsAllItsParts() {
        val windows = listOf(counter("cpu.user"), counter("cpu.system"), counter("cpu.irq"))
        assertEquals(mapOf(10.0 to 0.25), convert(reply(windows, 0 to listOf(0.0, 0.0, 0.0), 10 to listOf(6000.0, 3000.0, 1000.0))).of(Metric.Cpu))
        assertTrue(convert(reply(windows.drop(1), 0 to listOf(0.0, 0.0), 10 to listOf(6000.0, 3000.0))).of(Metric.Cpu).isEmpty())
        val missing = convert(reply(windows, 0 to listOf(0.0, 0.0, 0.0), 10 to listOf(6000.0, null, 1000.0)))
        assertTrue(missing.of(Metric.Cpu).isEmpty())
        assertEquals(mapOf(10.0 to 0.15), missing.of(Metric.CpuPrograms))
    }

    @Test fun oneCoreIsAShareOfOneThreadAndNothingIsMoreThanAll() {
        val points = convert(reply(listOf(counter("core.busy", "0"), counter("core.busy", "7")), 0 to listOf(0.0, 0.0), 10 to listOf(2500.0, 10_400.0)))
        assertEquals(mapOf(10.0 to 0.25), points.of(Metric.CoreBusy, "0"))
        assertEquals(mapOf(10.0 to 1.0), points.of(Metric.CoreBusy, "7"))
    }

    @Test fun aWindowsWithTwoProcessorGroupsCountsAllItsThreads() {
        val series = listOf(counter("cpu.user")) + (0 until 8).map { counter("core.busy", "$it") }
        val points = convert(reply(series, 0 to List(9) { 0.0 }, 10 to listOf(40_000.0) + List(8) { 5000.0 }, cores = 4))
        assertEquals(mapOf(10.0 to 0.5), points.of(Metric.CpuPrograms))
    }

    @Test fun waitingIsAPercentage() {
        val points = convert(reply(listOf(counter("wait.io.some"), counter("wait.memory.full")), 0 to listOf(0.0, 5.0), 10 to listOf(1250.0, 5.0)))
        assertEquals(mapOf(10.0 to 12.5), points.of(Metric.PressureIoSome))
        assertEquals(mapOf(10.0 to 0.0), points.of(Metric.PressureMemoryFull))
    }

    @Test fun diskValuesAndTheirLatency() {
        val series = listOf("disk.reads", "disk.read", "disk.read_ms", "disk.writes", "disk.write", "disk.write_ms", "disk.busy_ms").map { counter(it, "sda") }
        val points = convert(
            reply(series, 0 to List(7) { 0.0 }, 10 to listOf(100.0, 40_960.0, 300.0, 300.0, 81_920.0, 1300.0, 5000.0),
                20 to listOf(100.0, 40_960.0, 300.0, 300.0, 81_920.0, 1300.0, 17_000.0)),
        )
        assertEquals(mapOf(10.0 to 10.0, 20.0 to 0.0), points.of(Metric.DiskReadOps, "sda"))
        assertEquals(mapOf(10.0 to 30.0, 20.0 to 0.0), points.of(Metric.DiskWriteOps, "sda"))
        assertEquals(mapOf(10.0 to 4096.0, 20.0 to 0.0), points.of(Metric.DiskRead, "sda"))
        assertEquals(mapOf(10.0 to 8192.0, 20.0 to 0.0), points.of(Metric.DiskWrite, "sda"))
        assertEquals(mapOf(10.0 to 4.0), points.of(Metric.DiskLatency, "sda"), "1600 ms for 400 operations, and a gap when the disk did nothing")
        assertEquals(mapOf(10.0 to 0.5, 20.0 to 1.0), points.of(Metric.DiskBusy, "sda"))
    }

    @Test fun gaugesAreAsTheyAreAndUsedMemoryIsWhatIsNotAvailable() {
        val series = listOf(gauge("mem.total"), gauge("mem.available"), gauge("mem.free"), gauge("temp", "Core 0", 90.0),
            gauge("fan", "fan1"), gauge("net.mbit", "eno1"))
        val points = convert(reply(series, 0 to listOf(1000.0, 400.0, 100.0, -4.5, 900.0, 2500.0), 10 to listOf(1000.0, null, 100.0, null, -1.0)))
        assertEquals(mapOf(0.0 to 600.0), points.of(Metric.MemoryUsed))
        assertEquals(mapOf(0.0 to 400.0), points.of(Metric.MemoryAvailable))
        assertEquals(mapOf(0.0 to -4.5), points.of(Metric.Temperature, "Core 0"), "it can be cold")
        assertEquals(mapOf(0.0 to 900.0), points.of(Metric.FanSpeed, "fan1"))
        assertEquals(mapOf(0.0 to 2500.0), points.of(Metric.LinkSpeed, "eno1"))
        assertEquals(mapOf("Core 0" to 90.0), engineLimits(series))
    }

    @Test fun aCounterThatWentDownIsAGapAndNeverAPeak() {
        val points = convert(reply(listOf(counter("net.in", "eno1")), 0 to listOf(5000.0), 10 to listOf(6000.0), 20 to listOf(100.0), 30 to listOf(1100.0)))
        assertEquals(mapOf(10.0 to 100.0, 30.0 to 100.0), points.of(Metric.NetIn, "eno1"))
    }

    @Test fun aMissingReadingOrALongPauseMakesNoRate() {
        val series = listOf(counter("net.in", "eno1"))
        val missing = convert(reply(series, 0 to listOf(0.0), 10 to listOf(null), 20 to listOf(200.0), 30 to listOf(300.0)))
        assertEquals(mapOf(30.0 to 10.0), missing.of(Metric.NetIn, "eno1"))
        val paused = convert(reply(series, 0 to listOf(0.0), 25 to listOf(100.0), 51 to listOf(900.0)))
        assertEquals(mapOf(25.0 to 4.0), paused.of(Metric.NetIn, "eno1"))
    }

    @Test fun theLastRowOfOneAnswerIsTheFirstOfTheNextUnlessTheEngineStartedAgain() {
        val series = listOf(counter("net.in", "eno1"))
        val conversion = EngineMetricConversion(node, 10)
        assertTrue(convert(reply(series, 0 to listOf(0.0)), by = conversion).isEmpty())
        // The next answer may list its series in another order.
        val next = reply(listOf(counter("net.out", "eno1")) + series, 10 to listOf(7.0, 500.0))
        assertEquals(mapOf(10.0 to 50.0), convert(next, by = conversion).of(Metric.NetIn, "eno1"))
        assertTrue(convert(reply(series, 20 to listOf(9000.0), run = "b"), by = conversion).isEmpty())
        assertEquals(mapOf(30.0 to 10.0), convert(reply(series, 30 to listOf(9100.0), run = "b"), by = conversion).of(Metric.NetIn, "eno1"))
    }

    @Test fun namesThatMakeNoSenseAreIgnored() {
        val series = listOf(counter("cpu.magic"), gauge("cpu.user"), counter("net.in"), counter("load.1"), gauge("load.5", "x"), gauge("load.15"))
        assertEquals(setOf(Metric.Load15), convert(reply(series, 0 to List(6) { 1.0 }, 10 to List(6) { 2.0 })).map { it.key.metric }.toSet())
        assertNull(engineLimits(listOf(gauge("temp", "a", -5.0), gauge("temp", "b", 1e9), gauge("load.1", "", 5.0))).values.firstOrNull())
    }
}
