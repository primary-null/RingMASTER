package local.ringleader.desktop.metrics.pages

import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.ClusterTask
import local.ringleader.core.SAMPLE_ADDRESS
import local.ringleader.core.TaskOutcome
import local.ringleader.core.sampleUpid
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.ChartSpan
import local.ringleader.desktop.metrics.SeriesPalette

class MetricSectionChartsTest {
    private fun band(vararg values: Double, stretches: List<MetricStretch> = emptyList()) =
        MetricBand(DoubleArray(values.size) { it * 10.0 }, values, stretches = stretches)
    private fun line(id: String, vararg values: Double, name: String = id) = ChartSeries(id, name, SeriesPalette.color(0), band(*values))
    private fun chart(vararg lines: ChartSeries, title: String = "Disk", wide: Boolean = false) =
        SectionChart(title, title, MetricUnit.BytesPerSecond, lines.toList(), wide = wide)

    @Test fun namesAreInCountingOrder() {
        assertEquals(listOf("net0", "scsi1", "scsi2", "scsi10"), listOf("scsi10", "scsi2", "net0", "scsi1").sortedWith(countingOrder))
        assertEquals((0..11).map { "$it" }, (0..11).map { "$it" }.sorted().sortedWith(countingOrder))
    }

    @Test fun theResolutionReadsLikeASentence() {
        assertEquals(listOf("2 s", "10 s", "1 min", "30 min", "6 h", "7 d"), listOf(2.1, 9.8, 60.0, 1800.0, 21_600.0, 604_800.0).map(::stepText))
        val stretches = listOf(MetricStretch(0.0, 100.0, 60.0, MetricSource.ServerHistory), MetricStretch(110.0, 200.0, 10.0, MetricSource.Export))
        val mixed = band(1.0, stretches = stretches)
        assertEquals("10 s, then 1 min", resolutionText(listOf(mixed, mixed), 0.0, 200.0))
        assertEquals("10 s", resolutionText(listOf(mixed), 105.0, 200.0), "only what is on screen counts")
        assertNull(resolutionText(listOf(band(1.0)), 0.0, 200.0))
        assertEquals("Live, 10 s", liveText(listOf(mixed)))
        assertEquals("Engine, 2 s", liveText(listOf(mixed, band(1.0, stretches = listOf(MetricStretch(0.0, 210.0, 2.0, MetricSource.Engine))))))
        assertEquals("Live", liveText(emptyList()))
    }

    @Test fun lengthsReadLikeSentences() {
        assertEquals(listOf("48 s", "9 min", "2 h 5 min", "3 h"), listOf(48.0, 541.0, 7500.0, 10_800.0).map(::lengthText))
        assertEquals(listOf("30 min earlier", "1 day earlier", "1 week earlier", "3 days earlier"),
            listOf(1800.0, 86_400.0, 604_800.0, 259_200.0).map(::earlierText))
    }

    @Test fun wideChartsGetTheirOwnRow() {
        val charts = listOf(chart(title = "a", wide = true), chart(title = "b"), chart(title = "c"), chart(title = "d"), chart(title = "e", wide = true))
        assertEquals(listOf(listOf("a"), listOf("b", "c"), listOf("d"), listOf("e")), chartRows(charts, 2).map { row -> row.map { it.id } })
        assertEquals(5, chartRows(charts, 1).size)
    }

    @Test fun aSmallChartShowsTheBusiestDisksWithBothTheirLines() {
        val lines = (0..9).flatMap { listOf(line("sd$it|read", it.toDouble()), line("sd$it|write", 0.0)) } + line("all-read", 99.0)
        val (small, total) = busiestPart(chart(*lines.toTypedArray()))
        assertEquals(10, total)
        assertEquals((2..9).flatMap { listOf("sd$it|read", "sd$it|write") } + "all-read", small.series.map { it.id })
        assertNull(busiestPart(chart(*lines.take(4).toTypedArray())).second)
    }

    @Test fun aSteadyCapacityIsALimitAndAChangedOneIsALine() {
        val gib = 1073741824.0
        val steady = capacity(band(16 * gib, 16 * gib), "Assigned")
        assertEquals("Assigned 16.0 GiB", steady.limits.single().label)
        assertEquals("Assigned", steady.exported.single().name, "the CSV file has it as a column")
        val changed = capacity(band(8 * gib, 16 * gib), "Assigned")
        assertTrue(changed.limits.isEmpty())
        assertEquals("Assigned", changed.series.single().name)
        assertTrue(capacity(band(0.0), "Size").let { it.limits.isEmpty() && it.series.isEmpty() && it.exported.isEmpty() })
    }

    @Test fun shortTasksStayVisibleAndLabelsDoNotCollide() {
        val spans = listOf(ChartSpan(100.0, 102.0, "Start VM, 2 s"), ChartSpan(110.0, 600.0, "Backup, 8 min"), ChartSpan(2000.0, null, "Backup, running"),
            ChartSpan(90_000.0, 90_001.0, "Later"))
        val placed = placeSpans(spans, 0.0, 3600.0)
        assertEquals(listOf("Start VM, 2 s", "", "Backup, running"), placed.map { it.label })
        assertEquals(112.0, placed[0].to)
        assertNull(placed[2].to)
    }

    private fun task(type: String, id: String, from: Long?, to: Long?, outcome: TaskOutcome, node: String = "node-a") = ClusterTask(SAMPLE_ADDRESS,
        sampleUpid(type, id, node), node, type, id, "demo@pve", from?.let(Instant::ofEpochSecond), to?.let(Instant::ofEpochSecond), when (outcome) {
            TaskOutcome.Running -> "running"
            TaskOutcome.Succeeded -> "OK"
            TaskOutcome.Unsuccessful -> "it did not work"
            TaskOutcome.Unknown -> null
        }, outcome)

    @Test fun tasksAreMarkedWithTheirLengthAndOutcome() {
        val guest = SampleMetricPages().dns.copy(node = "node-a")
        val tasks = listOf(task("vzdump", "121", 1000, 1540, TaskOutcome.Succeeded), task("vzstart", "121", 2000, 2002, TaskOutcome.Unsuccessful),
            task("vzdump", "121", 3000, null, TaskOutcome.Running), task("vzdump", "121", 4000, null, TaskOutcome.Unknown),
            task("vzdump", "121", null, null, TaskOutcome.Unknown), task("vzdump", "122", 1000, 1540, TaskOutcome.Succeeded),
            task("vzdump", "121", 1000, 1540, TaskOutcome.Succeeded, node = "node-b"))
        val spans = guestSpans(tasks, guest)
        assertEquals(listOf("Backup, 9 min", "Start container failed, 2 s", "Backup, running", "Backup"), spans.map { it.label })
        assertEquals(listOf(MetricTone.Neutral, MetricTone.Critical, MetricTone.Attention, MetricTone.Neutral), spans.map { it.tone })
        assertNull(spans[2].to)
        assertEquals(4000.0, spans[3].to, "without an end only the start is known")
        assertTrue(guestSpans(tasks, null).isEmpty())
        assertEquals(listOf("Backup of web, 9 min"), backupSpans(tasks.subList(5, 6), "node-a") { "web" }.map { it.label })
        assertEquals("Tasks in this window: Start container failed, 2 s (00:33). Backup, 9 min (00:16).",
            taskList(spans.take(2), 0.0, 3000.0, ZoneOffset.UTC))
        assertNull(taskList(spans, 5000.0, 6000.0, ZoneOffset.UTC)?.takeIf { "9 min" in it })
    }

    @Test fun theCsvFileHasEveryLineOfTheWindowAndNoInventedValue() {
        val fine = ChartSeries("a", "scsi0 read", SeriesPalette.color(0),
            MetricBand(doubleArrayOf(0.0, 10.0, 20.0, 30.0), doubleArrayOf(1.0, 2.0, Double.NaN, 4.0)))
        val coarse = ChartSeries("b", "scsi1 read", SeriesPalette.color(1), MetricBand(doubleArrayOf(5.0, 30.0), doubleArrayOf(7.0, 8.0),
            max = doubleArrayOf(9.0, Double.NaN), min = doubleArrayOf(Double.NaN, Double.NaN)))
        val capacity = ChartSeries("total", "Assigned", SeriesPalette.muted, MetricBand(doubleArrayOf(30.0), doubleArrayOf(16.0)))
        val csv = metricCsv(listOf(SectionChart("d", "Disk", MetricUnit.BytesPerSecond, listOf(fine, coarse), exported = listOf(capacity))), 5.0, 30.0).lines()
        assertEquals("time,time_utc,\"Disk: scsi0 read (bytes per second)\",\"Disk: scsi1 read (bytes per second)\"," +
            "\"Disk: scsi1 read, highest (bytes per second)\",\"Disk: Assigned (bytes per second)\"", csv[0])
        assertEquals(listOf("5,1970-01-01T00:00:05Z,,7.0,9.0,", "10,1970-01-01T00:00:10Z,2.0,,,", "30,1970-01-01T00:00:30Z,4.0,8.0,,16.0", ""), csv.drop(1))
    }

    @Test fun aNameCannotBecomeAFormula() {
        assertEquals("\"'=HYPERLINK(\"\"x\"\")\"", csvText("=HYPERLINK(\"x\")"))
        for (start in listOf("+1", "-1", "@a", "\tx", "\rx")) assertTrue(csvText(start).startsWith("\"'"), start)
        assertEquals("\"web, 1\"", csvText("web, 1"))
        val named = metricCsv(listOf(chart(line("x", 1.0, name = "a"), title = "=1+1")), 0.0, 10.0)
        assertFalse("\"=1" in named)
    }
}
