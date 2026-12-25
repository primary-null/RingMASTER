@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.metrics

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.yield
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricChartUiTest {
    private fun collectNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun visit(node: SemanticsNode) {
            out.add(node)
            node.children.forEach(::visit)
        }
        scene.semanticsOwners.forEach { visit(it.rootSemanticsNode) }
        return out
    }

    private fun allText(scene: ImageComposeScene): List<String> =
        collectNodes(scene).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { s -> s.text } }

    private fun allDescriptions(scene: ImageComposeScene): List<String> =
        collectNodes(scene).flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    /** With limits of 84 and 90 degrees each label once sat beside the other one's line. */
    @Test fun everyLimitLabelStaysWithItsOwnLine() {
        val area = Rect(50f, 2f, 550f, 130f)
        val size = Size(60f, 12f)
        val task = Rect(Offset(480f, 7f), Size(68f, 12f))
        for (taken in listOf(emptyList(), listOf(task))) for (first in 8..124) for (apart in 7..40) {
            val lines = listOf(first.toFloat(), (first + apart).toFloat()).filter { it <= 124f }
            val places = placeLimitLabels(lines.map { it to size }, area, 3f, taken, DrawnData(emptyList()))
            places.forEachIndexed { i, place ->
                val at = "lines $lines, label $i at $place"
                assertTrue(place.top >= area.top && place.bottom <= area.bottom + .5f && place.left >= area.left && place.right <= area.right, at)
                assertTrue(lines[i] >= place.top - 3f && lines[i] <= place.bottom + 3f, at)
                assertTrue((taken + places.filterIndexed { j, _ -> j != i }).none { it.overlaps(place) }, at)
                assertTrue(lines.none { it != lines[i] && it > place.top && it < place.bottom }, at)
            }
        }
    }

    /** The peak of a backup is often right where its label goes, and the words must not cover it. */
    @Test fun labelsKeepClearOfTheData() {
        val size = Size(100f, 12f)
        val at = Offset(200f, 7f)
        val peak = DrawnData(listOf(listOf(Offset(50f, 60f), Offset(195f, 60f), Offset(197f, 12f), Offset(400f, 12f), Offset(402f, 60f))))
        val place = placeTaskLabel(at, size, 130f, listOf(35f), emptyList(), peak)
        assertFalse(peak.touches(place), "$place")
        assertTrue(35f !in place.top..place.bottom, "$place")
        assertTrue(place.left == at.x && place.bottom <= 130f, "$place")
        assertFalse(place.overlaps(placeTaskLabel(at, size, 130f, emptyList(), listOf(place), peak)))
        val quiet = DrawnData(listOf(listOf(Offset(50f, 90f), Offset(500f, 90f))))
        assertEquals(Rect(at, size), placeTaskLabel(at, size, 130f, emptyList(), emptyList(), quiet))
        // Under a stacked chart's top edge there is only more data.
        val stack = DrawnData(listOf(listOf(Offset(50f, 12f), Offset(500f, 12f))), filled = true)
        assertEquals(Rect(at, size), placeTaskLabel(at, size, 130f, emptyList(), emptyList(), stack))
        val area = Rect(50f, 2f, 550f, 130f)
        val late = DrawnData(listOf(listOf(Offset(480f, 0f), Offset(550f, 130f))))
        assertFalse(late.touches(placeLimitLabels(listOf(65f to size), area, 3f, emptyList(), late).single()))
    }

    /** A heading that wraps once took its second line from the last row of the table. */
    @Test fun everyRowIsWhollyShownAtAnyWidth() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val times = DoubleArray(30) { 10_000.0 + it * 10.0 }
        val view = MetricTimeView(MetricTimePreset.Min15) { times.last() }
        view.setCustomRange(times.first(), times.last())
        val series = List(5) { ChartSeries("s$it", "row $it", SeriesPalette.color(it), MetricBand(times, DoubleArray(30) { 250e6 })) }
        for (wide in 300..640 step 20) {
            val scene = ImageComposeScene(wide, 900, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Column {
                            MetricChart("Pressure: time spent waiting", series, MetricUnit.BytesPerSecond, view,
                                note = "% of time stalled, dashed: everything stalled · 10 s", plotHeight = 130.dp, onExpand = {})
                        }
                    }
                }
            }
            try {
                repeat(4) { scene.render(it * 16_000_000L).close(); yield() }
                val rows = collectNodes(scene).filter { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith("row ") } }
                assertTrue(rows.isNotEmpty(), "$wide")
                rows.forEach { assertEquals(it.size.height.toFloat(), it.boundsInRoot.height, 0.6f, "$wide") }
                assertTrue(allText(scene).any { "row 4" in it }, "$wide")
            } finally { scene.close() }
        }
    }

    private suspend fun stack(view: MetricTimeView, wide: Int, test: suspend (ImageComposeScene, suspend () -> Unit) -> Unit) {
        val times = DoubleArray(30) { 10_000.0 + it * 10.0 }
        val series = listOf("web" to 3.0, "mail" to 4.0).mapIndexed { i, (name, value) ->
            ChartSeries(name, name, SeriesPalette.color(i), MetricBand(times, DoubleArray(30) { value })) }
        val scene = ImageComposeScene(wide, 420, Density(1f), coroutineContext = kotlin.coroutines.coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) { MetricChart("Cores", series, MetricUnit.Cores, view, shape = ChartShape.Stacked) }
            }
        }
        var t = 0L
        val frame: suspend () -> Unit = { repeat(3) { t += 16_000_000L; scene.render(t).close(); yield() } }
        try { frame(); test(scene, frame) } finally { scene.close() }
    }

    @Test fun anOldTotalIsNotShownAsNow() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val seven = formatMetric(7.0, MetricUnit.Cores)
        for (wide in listOf(300, 700)) {
            var now = 10_290.0
            val view = MetricTimeView(MetricTimePreset.Min15) { now }
            stack(view, wide) { scene, frame ->
                assertEquals(4, allText(scene).count { it == seven }, "now, lowest, average and highest at $wide: ${allText(scene)}")
                now += 400
                view.tick(now)
                frame()
                assertEquals(3, allText(scene).count { it == seven }, "nothing is known of now at $wide: ${allText(scene)}")
            }
        }
    }

    @Test fun seriesRowsWorkWithTheKeyboardAndAScreenReader() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        for (wide in listOf(300, 700)) {
            val view = MetricTimeView(MetricTimePreset.Min15) { 10_290.0 }
            stack(view, wide) { scene, frame ->
                fun row(name: String) = collectNodes(scene).single { name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                fun shown() = listOf("web", "mail").filter { row(it).config.getOrNull(SemanticsProperties.StateDescription) == "Shown" }
                suspend fun key(key: Key, ctrl: Boolean = false) {
                    scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl))
                    scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isCtrlPressed = ctrl))
                    frame()
                }
                suspend fun focus(name: String) {
                    repeat(6) { if (row(name).config.getOrNull(SemanticsProperties.Focused) != true) key(Key.Tab) }
                    assertEquals(true, row(name).config.getOrNull(SemanticsProperties.Focused), "Tab reaches $name at $wide")
                }
                focus("web")
                key(Key.Enter)
                assertEquals(listOf("web"), shown(), "Enter shows only this row")
                key(Key.Spacebar)
                assertEquals(listOf("web", "mail"), shown(), "Space shows all again")
                focus("mail")
                key(Key.Enter, ctrl = true)
                assertEquals(listOf("web"), shown(), "with Ctrl it hides the row")
                val actions = row("mail").config
                assertTrue(actions.getOrNull(SemanticsActions.CustomActions)!!.single().action())
                frame()
                assertEquals(listOf("web", "mail"), shown())
                assertTrue(actions.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke())
                frame()
                assertEquals(listOf("mail"), shown())
            }
        }
    }

    @Test fun keyboardSteppingZoomPinAndEscapeWorkOnFocusedChart() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val times = DoubleArray(30) { 10_000.0 + it * 10.0 }
        val avg = DoubleArray(30) { 0.1 + it * 0.02 }
        val view = MetricTimeView(MetricTimePreset.Min15) { times.last() }
        view.setCustomRange(times.first(), times.last())
        val series = listOf(ChartSeries("cpu", "CPU", SeriesPalette.color(0), MetricBand(times, avg)))

        val scene = ImageComposeScene(680, 320, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    MetricChart("CPU", series, MetricUnit.Fraction, view, plotHeight = 140.dp)
                }
            }
        }
        try {
            var t = 0L
            suspend fun frame() {
                t += 16_000_000L
                scene.render(t).close()
                yield()
            }
            suspend fun key(k: Key, shift: Boolean = false) {
                scene.sendKeyEvent(KeyEvent(k, KeyEventType.KeyDown, isShiftPressed = shift))
                scene.sendKeyEvent(KeyEvent(k, KeyEventType.KeyUp, isShiftPressed = shift))
                frame()
            }
            repeat(3) { frame() }
            // Tab to focus the plot; cursor lands on the newest sample.
            repeat(4) { if (view.cursor == null) key(Key.Tab) }
            assertEquals(times.last(), view.cursor)

            // Left steps 1 sample, Shift+Left steps 10 samples.
            key(Key.DirectionLeft)
            assertEquals(times[28], view.cursor)
            key(Key.DirectionLeft, shift = true)
            assertEquals(times[18], view.cursor)
            key(Key.DirectionRight, shift = true)
            assertEquals(times[28], view.cursor)

            // Home and End jump to bounds.
            key(Key.MoveHome)
            assertEquals(times[0], view.cursor)
            key(Key.MoveEnd)
            assertEquals(times[29], view.cursor)

            // Enter pins and unpins the cursor.
            key(Key.Enter)
            assertTrue(view.cursorPinned)
            key(Key.Enter)
            assertFalse(view.cursorPinned)
            assertNull(view.cursor)

            // Restore cursor, zoom in with '+', undo with Backspace.
            key(Key.MoveEnd)
            val spanBefore = view.span
            key(Key.Plus)
            assertTrue(view.span < spanBefore, "Plus should zoom in")
            assertTrue(view.canZoomBack)
            key(Key.Backspace)
            assertEquals(spanBefore, view.span, 1e-3)

            // Escape releases cursor.
            key(Key.MoveHome)
            key(Key.Enter)
            assertTrue(view.cursorPinned)
            key(Key.Escape)
            assertFalse(view.cursorPinned)
            assertNull(view.cursor)
        } finally {
            scene.close()
        }
    }

    @Test fun semanticsIncludeTitleAndStatsAndTableIsReadableText() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val times = doubleArrayOf(1000.0, 1010.0, 1020.0)
        val band = MetricBand(times, doubleArrayOf(0.20, 0.50, 0.80))
        val view = MetricTimeView(MetricTimePreset.Min15) { 1020.0 }
        view.setCustomRange(1000.0, 1020.0)

        val scene = ImageComposeScene(640, 320, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    MetricChart(
                        title = "CPU usage",
                        series = listOf(ChartSeries("cpu", "Host CPU", SeriesPalette.color(0), band)),
                        unit = MetricUnit.Fraction,
                        view = view,
                        note = "% of 8 vCPU",
                    )
                }
            }
        }
        try {
            scene.render(16_000_000L).close()
            yield()
            val descs = allDescriptions(scene)
            val chartDesc = descs.firstOrNull { it.startsWith("CPU usage chart.") }
            assertTrue(chartDesc != null, "Expected chart contentDescription in $descs")
            assertTrue("Latest 80%" in chartDesc, chartDesc)
            assertTrue("Minimum 20%" in chartDesc, chartDesc)
            assertTrue("average 50%" in chartDesc, chartDesc)
            assertTrue("maximum 80%" in chartDesc, chartDesc)

            val texts = allText(scene)
            assertTrue("Host CPU" in texts, "series name must be readable text: $texts")
            assertTrue("20%" in texts && "50%" in texts && "80%" in texts, "stats values must be readable text: $texts")
        } finally {
            scene.close()
        }
    }

    @Test fun narrowPanelAndLargeTextKeepAllFourStatsWithoutDroppingColumns() = runSceneTest {
        Appearance.preview(ThemeMode.Light)
        val times = doubleArrayOf(1000.0, 1010.0, 1020.0, 1030.0)
        val readBand = MetricBand(times, doubleArrayOf(10e6, 20e6, 30e6, 40e6))
        val writeBand = MetricBand(times, doubleArrayOf(5e6, 15e6, 25e6, 35e6))
        val view = MetricTimeView(MetricTimePreset.Min15) { 1030.0 }
        view.setCustomRange(1000.0, 1030.0)

        val scene = ImageComposeScene(300, 620, Density(1f, fontScale = 1.5f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(color = Tech.Canvas) {
                        Column(Modifier.width(300.dp)) {
                            MetricToolbar(view = view, liveLabel = "Live, 10 s", onExport = {})
                            MetricChart(
                                title = "Disk throughput",
                                series = listOf(
                                    ChartSeries("r", "scsi0 read", SeriesPalette.color(0), readBand),
                                    ChartSeries("w", "scsi0 write", SeriesPalette.color(0), writeBand, below = true),
                                ),
                                unit = MetricUnit.BytesPerSecond,
                                view = view,
                                limits = listOf(ChartLimit(35e6, "Limit", MetricTone.Attention)),
                                spans = listOf(ChartSpan(1010.0, 1020.0, "Backup")),
                            )
                        }
                    }
                }
            }
        }
        try {
            repeat(3) { scene.render((it + 1) * 16_000_000L).close(); yield() }
            val texts = allText(scene)
            // Compact layout preserves all four labels and values per row.
            // The view is paused, so the newest value on screen is the last one and not how things are now.
            assertTrue("Last" in texts, "Last column missing in narrow 150% layout: $texts")
            assertTrue("Min" in texts, "Min column missing in narrow 150% layout: $texts")
            assertTrue("Avg" in texts, "Avg column missing in narrow 150% layout: $texts")
            assertTrue("Max" in texts, "Max column missing in narrow 150% layout: $texts")
            assertTrue("scsi0 read" in texts && "scsi0 write" in texts)
            // Toolbar shows Paused + Resume live because view used a custom range.
            assertTrue("Paused" in texts, "Paused indicator should appear: $texts")
            assertTrue("RESUME LIVE" in texts, "Resume live button should appear: $texts")
        } finally {
            scene.close()
            Appearance.preview(ThemeMode.Dark)
        }
    }

    @Test fun heatmapAndStackedChartRenderCleanly() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val times = DoubleArray(40) { 2000.0 + it * 10.0 }
        val b1 = MetricBand(times, DoubleArray(40) { if (it in 15..18) Double.NaN else 2.0 + (it % 5) * 0.5 })
        val b2 = MetricBand(times, DoubleArray(40) { 1.0 + (it % 3) * 0.4 })
        val view = MetricTimeView(MetricTimePreset.Min15) { times.last() }
        view.setCustomRange(times.first(), times.last())
        val rows = listOf(
            HeatRow("g1", "build-runner", b1, SeriesPalette.color(0)),
            HeatRow("g2", "database", b2, SeriesPalette.color(1)),
        )
        val stacked = listOf(
            ChartSeries("g1", "build-runner", SeriesPalette.color(0), b1),
            ChartSeries("g2", "database", SeriesPalette.color(1), b2),
        )
        val scene = ImageComposeScene(800, 680, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Column(Modifier.fillMaxWidth()) {
                        MetricHeatmap("CPU by guest", rows, MetricUnit.Cores, view, top = 8.0, onRow = {})
                        MetricChart("Who is using the CPU", stacked, MetricUnit.Cores, view, shape = ChartShape.Stacked, ceiling = 8.0)
                    }
                }
            }
        }
        try {
            repeat(3) { scene.render((it + 1) * 16_000_000L).close(); yield() }
            val texts = allText(scene)
            assertTrue("build-runner" in texts && "database" in texts)
            assertTrue("Total" in texts, "stacked chart table must include Total row: $texts")
        } finally {
            scene.close()
        }
    }
}
