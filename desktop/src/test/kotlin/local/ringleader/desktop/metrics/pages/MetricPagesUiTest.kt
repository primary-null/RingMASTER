@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import local.ringleader.core.Workspace
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.AppHost
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.HistoryPreference
import local.ringleader.desktop.LocalAppHost
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest

/** The five looks of the app. */
internal val metricLooks: Map<String, () -> Unit> = mapOf(
    "dark" to { Appearance.preview(ThemeMode.Dark) },
    "light" to { Appearance.preview(ThemeMode.Light) },
    "pitch" to { Appearance.preview(ThemeMode.PitchBlack) },
    "hc-dark" to { Appearance.previewSystemContrast(null, light = false, theme = ThemeMode.HighContrast, follow = true) },
    "hc-light" to { Appearance.previewSystemContrast(null, light = true, theme = ThemeMode.HighContrast, follow = true) },
)

/** One metric section in a window of its own, over made-up data. */
internal class MetricPageScene(
    context: CoroutineContext, width: Int, height: Int, fontScale: Float = 1f, private val source: MetricPageSource, web: Boolean = false,
    padding: Int = 12, content: @Composable (Workspace) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val workspace = Workspace(scope)
    private var clock = 0L
    val scene = ImageComposeScene(width, height, Density(1f, fontScale), coroutineContext = context) {
        MaterialTheme(colorScheme = ringColors) {
            CompositionLocalProvider(LocalReduceMotion provides true, LocalMetricPageSource provides source, LocalAppHost provides AppHost(web)) {
                Surface(color = Tech.Canvas, contentColor = Tech.Ink) {
                    Box(Modifier.verticalScroll(rememberScrollState()).padding(padding.dp)) { content(workspace) }
                }
            }
        }
    }

    suspend fun settle(frames: Int = 8) = repeat(frames) {
        clock += 50_000_000L
        scene.render(clock).close()
        yield()
        delay(5)
    }

    fun nodes(): List<SemanticsNode> = buildList {
        fun visit(node: SemanticsNode) { add(node); node.children.forEach(::visit) }
        scene.semanticsOwners.forEach { visit(it.rootSemanticsNode) }
    }
    fun texts(): List<String> = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    fun charts(): List<String> = nodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.filter { " chart. " in it }

    suspend fun click(label: String) {
        val node = nodes().first { n ->
            n.config.getOrNull(SemanticsActions.OnClick) != null &&
                (n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.equals(label, ignoreCase = true) } || n.children.any { c ->
                    c.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.equals(label, ignoreCase = true) } })
        }
        node.config[SemanticsActions.OnClick].action!!()
        settle()
    }

    fun png(): ByteArray = scene.render(clock + 16_000_000L).use { it.encodeToData()!!.bytes }

    override fun close() { scene.close(); workspace.close(); scope.cancel() }
}

class MetricPagesUiTest {
    private val pages = SampleMetricPages()

    @AfterTest fun reset() {
        Appearance.preview(ThemeMode.Dark)
        HistoryPreference.preset = MetricTimePreset.Min30
    }

    private suspend fun CoroutineScope.page(width: Int, fontScale: Float = 1f, source: MetricPageSource = pages.source(), web: Boolean = false,
        content: @Composable (Workspace) -> Unit, block: suspend MetricPageScene.() -> Unit) =
        MetricPageScene(coroutineContext, width, 900, fontScale, source, web, content = content).use { it.settle(); it.block() }

    private val guest: @Composable (Workspace) -> Unit = { GuestMetrics(pages.state, it, pages.database) }
    private val node: @Composable (Workspace) -> Unit = { NodeMetrics(pages.state, it, pages.node) }

    @Test fun theGuestPageSaysItsNumbersInWords() = runSceneTest {
        page(1280, content = guest) {
            val charts = charts()
            for (title in listOf("CPU", "Memory", "Disk throughput", "Disk latency by disk", "Disk operations by disk", "Network",
                "Pressure: time spent waiting"))
                assertTrue(charts.any { it.startsWith("$title chart. Latest ") }, "$title in $charts")
            assertTrue(charts.any { it.startsWith("What the CPU is doing chart. Latest") }, "the Engine's part of the page")
            val texts = texts()
            assertTrue(listOf("30 min earlier", "Slowest disk", "INSIDE THE GUEST", "Live, 10 s", "EXPORT").all { it in texts }, "$texts")
            assertTrue(texts.any { it.startsWith("Tasks in this window: Backup, 9 min (") })
        }
    }

    @Test fun aGuestWithoutAnEngineIsNotAskedToInstallOne() = runSceneTest {
        page(1280, source = pages.source(emptyMap()), content = guest) {
            assertTrue(texts().none { "Engine" in it || "INSIDE" in it })
        }
    }

    @Test fun theNodeInspectorSwitchesToItsHardware() = runSceneTest {
        page(360, content = node) {
            assertTrue(charts().any { it.startsWith("Who is using the CPU chart. Latest ") })
            assertTrue("build-runner" in texts() && "Other guests and host" in texts())
            click("Hardware")
            val charts = charts()
            for (title in listOf("Temperature", "How busy each disk is", "Network by port", "Fans", "Clock speed"))
                assertTrue(charts.any { it.startsWith("$title chart. Latest ") }, "$title in $charts")
            assertTrue("Busiest core" in texts() && "Every CPU core" in texts())
            assertTrue(charts.none { it.startsWith("Who is using") })
            click("Overview")
            assertTrue(charts().any { it.startsWith("Load chart. Latest ") })
        }
    }

    @Test fun withoutAnEngineTheHardwareViewOffersOneOnlyWhereItCanBeSetUp() = runSceneTest {
        val none = pages.source(emptyMap())
        page(360, source = none, content = { NodeMetrics(pages.state, it, pages.node, onSetUpEngine = null) }) {
            click("Hardware")
            assertTrue(texts().any { it.startsWith("Hardware details come from") })
            assertFalse("SET UP THE ENGINE" in texts())
        }
        var asked = 0
        page(360, source = none, content = { NodeMetrics(pages.state, it, pages.node) { asked++ } }) {
            assertFalse(texts().any { "Engine" in it }, "the Overview does not mention it")
            click("Hardware")
            click("Set up the Engine")
            assertEquals(1, asked)
        }
    }

    @Test fun anEngineThatStoppedAnsweringSaysSoAndKeepsItsCharts() = runSceneTest {
        for (status in EngineMetricStatus.entries - listOf(EngineMetricStatus.Reading, EngineMetricStatus.Waiting)) {
            val source = pages.source(mapOf(MetricTarget.Node(pages.node.name) to pages.reading.copy(status = status, note = "Its last words: $status.")))
            page(360, source = source, content = node) {
                click("Hardware")
                assertTrue("Its last words: $status." in texts())
                assertTrue(charts().any { it.startsWith("Temperature chart. Latest ") })
            }
        }
    }

    @Test fun nothingRunsOutOfANarrowPaneInAnyLook() = runSceneTest {
        for ((look, apply) in metricLooks) {
            apply()
            for (scale in listOf(1f, 1.5f)) for ((name, content) in listOf("guest" to guest, "node" to node)) page(360, scale, content = content) {
                val views = if (name == "node") listOf("Overview", "Hardware") else listOf("")
                for (view in views) {
                    if (view == "Hardware") click(view)
                    val wide = nodes().filter { it.boundsInRoot.right > 360.5f && it.boundsInRoot.width > 0f }
                    assertTrue(wide.isEmpty(), "$look $name $view at $scale: ${wide.take(3).map { it.config }}")
                    assertTrue(charts().size >= 7, "$look $name $view at $scale")
                }
            }
        }
    }

    @Test fun aChartOpensLargeWithItsNumbers() = runSceneTest {
        page(1280, content = node) {
            val before = charts().count { it.startsWith("Who is using the CPU chart.") }
            click("⤢")
            assertTrue("Node chart" in texts())
            assertEquals(before + 1, charts().count { it.startsWith("Who is using the CPU chart.") })
            click("Close")
            assertFalse("Node chart" in texts())
        }
    }

    @Test fun theBrowserEditionHasNoExportAndTheRangeIsRemembered() = runSceneTest {
        page(1280, web = true, content = guest) {
            assertFalse("EXPORT" in texts())
            click("Day")
            assertTrue("1 day earlier" in texts() || charts().isNotEmpty())
        }
        assertEquals(MetricTimePreset.Day, HistoryPreference.preset)
        page(1280, content = guest) { assertTrue("1 day earlier" in texts()) }
    }

    @Test fun showcaseModeHidesTheNamesOfTheGuests() = runSceneTest {
        Appearance.preview(ThemeMode.Dark, showcase = true)
        page(1280, content = node) {
            assertTrue(texts().none { it == "build-runner" || "Backup of build-runner" in it })
            assertTrue(texts().any { it.startsWith("Guest ") })
        }
    }
}
