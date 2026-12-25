package local.ringleader.desktop.metrics.pages

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import local.ringleader.core.Guest
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.SteadyRanking
import local.ringleader.desktop.metrics.ChartShape

class MetricPagesModelTest {
    private val pages = SampleMetricPages()
    private val now = pages.now.epochSecond.toDouble()
    private val node = MetricTarget.Node(pages.node.name)
    private val source = pages.source()
    private val data = source.data

    private fun read(keys: List<MetricKey>, span: Double = 1800.0): SectionAnswer = runBlocking {
        SectionAnswer(data.read(MetricRequest(keys, now - span, now)).bands, null, null, now - span, now, 0.0, span, true, 1, now)
    }
    private fun guestCharts(guest: Guest, span: Double = 1800.0) = guestCharts(read(guestKeys(data, guest, engine = false), span), guest, 8)
    private fun List<SectionChart>.named(id: String) = single { it.id == id }
    private fun nodeCharts(answer: SectionAnswer) = nodeCharts(answer, node, 16, cpuByGuest(answer.bands, node, pages.guests, 16, SteadyRanking(),
        answer.askedFrom, answer.askedTo) { it.name })

    @Test fun aGuestWithTwoDisksHasALineForEachAndTheTotal() {
        val charts = guestCharts(pages.database)
        assertEquals(listOf("cpu", "memory", "throughput", "latency", "operations", "network", "pressure"), charts.map { it.id })
        assertEquals(listOf("scsi0 read", "scsi0 write", "scsi1 read", "scsi1 write", "All disks read", "All disks write"),
            charts.named("throughput").series.map { it.name })
        val (read, write) = charts.named("throughput").series
        assertEquals(read.color, write.color)
        assertTrue(!read.below && write.below)
        assertEquals(charts.named("throughput").series[2].color, charts.named("latency").series[1].color, "a disk keeps its colour")
        assertEquals(listOf("In guest", "On host"), charts.named("memory").series.map { it.name })
        assertEquals("Assigned 16.0 GiB", charts.named("memory").limits.single().label)
        assertEquals("% of 8 vCPU", charts.named("cpu").note)
    }

    @Test fun aGuestWithOneDiskShowsTheTotalThatReachesFurtherBack() {
        val runner = pages.guests.single { it.name == "build-runner" }
        val keys = guestKeys(data, runner, engine = false)
        assertTrue(keys.none { it.instance != null && it.metric in listOf(Metric.DiskRead, Metric.NetIn) })
        assertTrue(keys.any { it.instance == "scsi0" && it.metric == Metric.DiskLatency })
        assertEquals(listOf("Read", "Write"), guestCharts(runner).named("throughput").series.map { it.name })
    }

    @Test fun aContainerHasSwapAndNoDiskOfItsOwn() {
        val charts = guestCharts(pages.dns)
        assertEquals("Allowed 512 MiB", charts.named("swap").limits.single().label)
        assertTrue(charts.none { it.id == "latency" || it.id == "operations" })
        assertEquals(listOf("Used"), charts.named("memory").series.map { it.name })
    }

    /** Everything the charts before these ones showed is still there, for every range. */
    @Test fun noFormerNumberIsLost() {
        for (span in listOf(3600.0, 86_400.0, 604_800.0, 2_592_000.0, 31_536_000.0)) {
            val guest = guestCharts(pages.dns, span)
            assertTrue(listOf("cpu", "memory", "network", "throughput").all { id -> guest.named(id).series.isNotEmpty() })
            assertEquals("Assigned", guest.named("memory").exported.single().name)
            val charts = nodeCharts(read(nodeKeys(data, node, pages.guests, span), span))
            assertEquals(listOf("CPU", "IO wait"), charts.named("cpu").series.map { it.name })
            assertEquals("1 min", charts.named("load").series.first().name)
            assertEquals("Installed 64.0 GiB", charts.named("memory").limits.single().label)
            assertEquals("Size 8.0 GiB", charts.named("swap").limits.single().label)
            assertEquals(listOf("In", "Out"), charts.named("network").series.map { it.name })
            assertEquals(listOf("CPU", "IO", "IO, everything", "Memory", "Memory, everything"), charts.named("pressure").series.map { it.name })
            // The former Maximum view: the highest finer value behind every average.
            if (span > 86_400) assertTrue(charts.named("cpu").series.first().band.max!!.any { it.isFinite() })
        }
    }

    @Test fun theBiggestGuestsAreStackedUpToTheLoadOfTheNode() {
        val answer = read(nodeKeys(data, node, pages.guests, 1800.0))
        val chart = nodeCharts(answer).first()
        assertEquals(ChartShape.Stacked, chart.shape)
        assertEquals(TOP_GUESTS + 1, chart.series.size)
        assertEquals("build-runner", chart.series.first().name)
        assertEquals("Other guests and host", chart.series.last().name)
        assertTrue(chart.series.none { it.name == "database" }, "a guest of another node")
        val whole = answer.bands.getValue(MetricKey(node, Metric.Cpu))
        for (i in listOf(3, 60, 120)) assertEquals(whole.avg[i] * 16, chart.series.sumOf { it.band.avg[i] }, .01)
    }

    private fun guest(id: Int, cpu: Double) = pages.dns.copy(id = id, name = "guest-$id", metrics = pages.dns.metrics!!.copy(cpuFraction = cpu))
    private fun band(vararg values: Double, from: Double = 0.0, step: Double = 10.0) = MetricBand(DoubleArray(values.size) { from + it * step }, values)

    @Test fun theTopGuestsGoByAverageAndCloseOnesDoNotTradePlaces() {
        val ranking = SteadyRanking<ResourceId>()
        fun top(vararg level: Double) = topGuests(level.mapIndexed { i, v -> GuestCpu(guest(200 + i, 0.0), band(v, v)) }, ranking, 0.0, 10.0, most = 2)
            .map { it.guest.id }
        assertEquals(listOf(202, 201), top(.1, 1.0, 2.0))
        assertEquals(listOf(202, 201), top(1.05, 1.0, 2.0), "a hair more is no reason to change the colours")
        assertEquals(listOf(200, 202), top(3.0, 1.0, 2.0))
    }

    @Test fun aGapStaysAGapInTheStack() {
        val guests = listOf(guest(201, 0.0), guest(202, 0.0))
        fun key(guest: Guest) = MetricKey(MetricTarget.Guest(guest.resource), Metric.CpuCores)
        val bands = mapOf(key(guests[0]) to band(1.0, Double.NaN, 1.0), key(guests[1]) to band(.5, .5, .5, from = 1.0),
            MetricKey(node, Metric.Cpu) to band(.5, .5, Double.NaN, from = 2.0))
        val chart = cpuByGuest(bands, node, guests, 4, SteadyRanking(), 0.0, 30.0) { it.name }!!
        assertEquals(3, chart.series[0].band.size, "samples of one round are one moment")
        assertTrue(chart.series[0].band.avg[1].isNaN())
        assertEquals(listOf(.5, 1.5), chart.series[2].band.avg.take(2))
        assertTrue(chart.series[2].band.avg[2].isNaN(), "without the node's own value the rest is not known")
        assertNull(cpuByGuest(emptyMap(), node, guests, 4, SteadyRanking(), 0.0, 30.0) { it.name })
        val alone = cpuByGuest(bands - MetricKey(node, Metric.Cpu), node, guests, 4, SteadyRanking(), 0.0, 30.0) { it.name }!!
        assertEquals(2, alone.series.size, "no made-up host line")
    }

    @Test fun aLongWindowAsksOnlyTheLikelyGuests() {
        val many = (0 until 40).map { guest(300 + it, it / 100.0).copy(node = node.name) } + guest(400, .9).copy(node = "node-b") +
            guest(401, .9).copy(node = node.name, status = "stopped")
        assertEquals(40, cpuCandidates(many, node.name, 1800.0, MetricFeedMode.Export).size)
        val likely = cpuCandidates(many, node.name, 86_400.0, MetricFeedMode.Export)
        assertEquals(12, likely.size)
        assertEquals(339, likely.first().id)
        assertEquals(12, cpuCandidates(many, node.name, 1800.0, MetricFeedMode.Inventory).size)
    }

    @Test fun memoryIsSplitIntoProgramsAndCache() {
        val charts = nodeCharts(read(nodeKeys(data, node, pages.guests, 1800.0)))
        val memory = charts.named("memory")
        assertEquals(listOf("Guests and host", "ZFS cache"), memory.series.map { it.name })
        val used = read(listOf(MetricKey(node, Metric.MemoryUsed))).bands.values.single()
        assertTrue(abs(memory.series.sumOf { it.band.avg[50] } - used.avg[50]) < 1.0)
        assertEquals(listOf("Installed", "Available"), memory.exported.map { it.name })
        assertEquals("Shared (KSM)", charts.named("ksm").series.single().name)
        assertEquals("Size 94.0 GiB", charts.named("root").limits.single().label)
    }

    @Test fun anEngineShowsItsHardware() {
        val inside = SectionBands(MetricTarget.Inside(node), read(insideKeys(data, node)).bands)
        val charts = hardwareCharts(inside, pages.reading, guest = false)
        assertEquals(listOf("temperature", "busy", "latency", "throughput", "operations", "processor", "ports", "clock", "fans"), charts.map { it.id })
        assertEquals(listOf("CPU package, limit 90 °C", "nvme0", "nvme1, limit 84 °C"), charts.named("temperature").series.map { it.name })
        assertEquals(listOf("Hot, 84 °C", "Hot, 90 °C"), charts.named("temperature").limits.map { it.label })
        assertEquals("in above, out below · nic0 10 Gbit/s, nic1 1 Gbit/s", charts.named("ports").note)
        assertEquals(listOf("nct6798 fan1", "nct6798 fan2"), charts.named("fans").series.map { it.name })
        assertEquals((0..15).map { "core $it" }, coreRows(inside).map { it.name })
        val guest = MetricTarget.Guest(pages.database.resource)
        val within = hardwareCharts(SectionBands(MetricTarget.Inside(guest), read(insideKeys(data, guest)).bands), pages.reading, guest = true)
        assertTrue(within.map { it.id }.containsAll(listOf("inside-memory", "inside-pressure", "busy", "processor")))
        assertTrue(within.named("processor").series.none { it.name == "Guests" })
    }

    @Test fun theCsvFileGivesLinkSpeedItsOwnUnit() {
        val ports = hardwareCharts(SectionBands(MetricTarget.Inside(node), read(insideKeys(data, node)).bands), pages.reading, guest = false).named("ports")
        for (chart in listOf(ports, busiestPart(ports, most = 1).first)) {
            val header = metricCsv(listOf(chart), 0.0, 1.0).lines().first()
            assertTrue("\"Network by port: nic0 link speed (Mbit/s)\"" in header, header)
            assertTrue("\"Network by port: nic0 in (bytes per second)\"" in header || "nic1 in (bytes per second)" in header, header)
        }
    }

    @Test fun errorsShowOnlyWhereThereAreAny() {
        val target = MetricTarget.Inside(node)
        fun charts(drops: Double) = hardwareCharts(SectionBands(target, mapOf(MetricKey(target, Metric.NetIn, "nic0") to band(1.0, 1.0),
            MetricKey(target, Metric.NetErrors, "nic0") to band(0.0, 0.0), MetricKey(target, Metric.NetDrops, "nic0") to band(0.0, drops))),
            pages.reading, guest = false)
        assertTrue(charts(0.0).none { it.id == "trouble" })
        assertEquals(listOf("nic0 drops"), charts(2.0).named("trouble").series.map { it.name })
    }

    @Test fun sensorsAndManyCoresStayReadable() {
        assertEquals(listOf("CPU package 0", "CPU package 1", "CPU core 4", "CPU Tctl", "sda", "acpitz temp1", "acpitz temp2"),
            listOf("coretemp.0/Package id 0", "coretemp.1/Package id 1", "coretemp.0/Core 4", "k10temp/Tctl", "sda/temp1", "acpitz/temp1", "acpitz/temp2")
                .let { all -> sensorNames(all).let { names -> all.map(names::getValue) } })
        val target = MetricTarget.Inside(node)
        val rows = coreRows(SectionBands(target, (0 until 128).associate { MetricKey(target, Metric.CoreBusy, "$it") to band(it / 128.0, it / 128.0) }))
        val busiest = busiestCores(rows, SteadyRanking(), 0.0, 10.0)
        assertEquals((96..127).map { "core $it" }, busiest.map { it.name })
    }

    @Test fun everyStateOfAnEngineSaysSomethingUseful() {
        for (status in EngineMetricStatus.entries - listOf(EngineMetricStatus.Reading, EngineMetricStatus.Waiting)) {
            assertNotNull(engineText(pages.reading.copy(status = status), empty = false))
            assertEquals("Its own words.", engineText(pages.reading.copy(status = status, note = "Its own words."), empty = false))
        }
        assertNull(engineText(pages.reading, empty = false))
        assertNotNull(engineText(pages.reading, empty = true))
    }
}
