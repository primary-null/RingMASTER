@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.FleetRemote
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.RecordedMember
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricAnswer
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricFeedState
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.Tech
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FleetMetricsPageUiTest {
    private val origin = "https://pve.example:8006"
    private val baseClockMs = 1_766_586_000_000L

    private class StaticMetricData(
        feed: MetricFeedState = MetricFeedState(1, MetricFeedMode.Export, newest = 1_766_586_000.0),
        private val answerFor: (MetricRequest) -> MetricAnswer,
    ) : MetricData {
        override val feed: StateFlow<MetricFeedState> = MutableStateFlow(feed)
        override val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = MutableStateFlow(emptyMap())
        override suspend fun read(request: MetricRequest): MetricAnswer = answerFor(request)
        override fun keys(target: MetricTarget): Set<MetricKey> = emptySet()
        override fun focus(owner: Any, target: MetricTarget) = Unit
        override fun release(owner: Any) = Unit
    }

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

    private fun stateWithGuests(
        guests: List<Guest>,
        members: List<RecordedMember> = listOf(
            RecordedMember(origin, "pve1", "online", null, 0.25, 16.0, 8_000_000_000, 32_000_000_000, null, null, 3600),
        ),
        kind: String = DIRECT_PVE_KIND,
        remotes: List<FleetRemote> = emptyList(),
    ) = WorkspaceState(
        connected = true,
        address = origin,
        kind = kind,
        connectionEpoch = 1,
        overview = Overview(members.size, guests, remotes = remotes, members = members),
    )

    private fun simpleBand(from: Double, to: Double, value: Double): MetricBand {
        val times = DoubleArray(10) { i -> from + (to - from) * (i / 9.0) }
        return MetricBand(times, DoubleArray(10) { value })
    }

    private suspend fun pump(scene: ImageComposeScene, frames: Int = 8) {
        var t = 0L
        repeat(frames) {
            t += 16_000_000L
            scene.render(t).close()
            yield()
            delay(10)
        }
    }

    @Test fun rendersZeroOneAndTwoHundredGuestsCleanly() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val tmpDir = Files.createTempDirectory("rm-fleet-ui")
        val setStore = FleetSetStore(tmpDir.resolve("metric-sets.json"))
        val wsScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val workspace = Workspace(wsScope)
        try {
            // 1) 0 running guests.
            val emptyMetrics = StaticMetricData { MetricAnswer(emptyMap()) }
            val scene0 = ImageComposeScene(1200, 800, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(color = Tech.Canvas) {
                            FleetMetricsPage(
                                state = stateWithGuests(emptyList()),
                                workspace = workspace,
                                metrics = emptyMetrics,
                                onOpenGuest = {},
                                onOpenNode = {},
                            )
                        }
                    }
                }
            }
            try {
                pump(scene0)
                val texts = allText(scene0)
                assertTrue(texts.any { "No running guests" in it }, "expected empty guest message: $texts")
            } finally {
                scene0.close()
            }

            // 2) 1 guest with NO readings -> must show "No readings", never zero, and allow clicking to open + compare.
            val silentGuest = Guest(origin, 101, "quiet-vm", "pve1", "VM", "running")
            var openedGuest: Guest? = null
            var openedNode: String? = null
            val silentMetrics = StaticMetricData(
                feed = MetricFeedState(1, MetricFeedMode.Inventory, note = "10-second history needs a direct connection."),
            ) { MetricAnswer(emptyMap(), note = "Older values are missing.") }
            val scene1 = ImageComposeScene(1100, 900, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(color = Tech.Canvas) {
                            FleetMetricsPageContent(
                                state = stateWithGuests(listOf(silentGuest)),
                                inView = { true },
                                metrics = silentMetrics,
                                setStore = setStore,
                                onOpenGuest = { openedGuest = it },
                                onOpenNode = { openedNode = it },
                                clockMs = { baseClockMs },
                            )
                        }
                    }
                }
            }
            try {
                pump(scene1)
                val texts = allText(scene1)
                assertTrue("quiet-vm" in texts, "guest name should render: $texts")
                assertTrue("No readings" in texts, "guest without data must say 'No readings': $texts")
                assertTrue(texts.any { "10-second history" in it }, "feed.note must render: $texts")
                assertTrue(texts.any { "Older values are missing." in it }, "answer.note must render: $texts")

                val openBtn = collectNodes(scene1).firstOrNull {
                    "Open quiet-vm" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
                assertTrue(openBtn != null, "open guest control must have screen-reader label")
                openBtn.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                assertEquals(silentGuest, openedGuest)

                val compareBtn = collectNodes(scene1).firstOrNull {
                    "Add quiet-vm to comparison" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
                assertTrue(compareBtn != null, "separate keyboard-reachable compare control must exist")

                val nodeBtn = collectNodes(scene1).firstOrNull {
                    "Open node pve1" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
                assertTrue(nodeBtn != null, "node open control must exist")
                nodeBtn.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                assertEquals("pve1", openedNode)
            } finally {
                scene1.close()
            }

            // 3) 200 running guests -> renders top 30 with "SHOW ALL 200" button.
            val manyGuests = (1..200).map { i ->
                Guest(
                    origin, 100 + i, "vm-${i.toString().padStart(3, '0')}", "pve1", "VM", "running",
                    metrics = GuestListMetrics(memoryLimitBytes = 4L * 1024 * 1024 * 1024),
                )
            }
            val manyMetrics = StaticMetricData { req ->
                val map = req.keys.associateWith { key ->
                    val v = when (key.metric) {
                        Metric.Cpu -> 0.1 + ((key.target.hashCode().and(0xFF)) / 500.0)
                        Metric.MemoryUsed -> 2e9
                        Metric.MemoryTotal -> 4e9
                        Metric.DiskRead, Metric.DiskWrite -> 3e6
                        Metric.NetIn, Metric.NetOut -> 1e6
                        else -> 0.05
                    }
                    simpleBand(req.from, req.to, v)
                }
                MetricAnswer(map)
            }
            val scene200 = ImageComposeScene(1280, 900, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(color = Tech.Canvas) {
                            FleetMetricsPageContent(
                                state = stateWithGuests(manyGuests),
                                inView = { true },
                                metrics = manyMetrics,
                                setStore = setStore,
                                onOpenGuest = {},
                                onOpenNode = {},
                                clockMs = { baseClockMs },
                            )
                        }
                    }
                }
            }
            try {
                pump(scene200, frames = 12)
                val texts = allText(scene200)
                assertTrue(texts.any { it.equals("Show all 200", ignoreCase = true) }, "Show all 200 expected: $texts")
                assertTrue(texts.any { "30 of 200 running" in it }, "30 of 200 subtitle expected: $texts")
            } finally {
                scene200.close()
            }
        } finally {
            wsScope.cancel()
        }
    }

    @Test fun pdmDuplicateVmidsRenderWithClusterNamesAndNarrowLargeTextWorksAcrossThemes() = runSceneTest {
        val tmpDir = Files.createTempDirectory("rm-fleet-pdm")
        val setStore = FleetSetStore(tmpDir.resolve("metric-sets.json"))
        val gEast = Guest(origin, 100, "db-primary", "pve1", "VM", "running", scope = "cluster-east")
        val gWest = Guest(origin, 100, "db-primary", "pve1", "VM", "running", scope = "cluster-west")
        val pdmState = stateWithGuests(
            guests = listOf(gEast, gWest),
            members = emptyList(),
            kind = PDM_KIND,
            remotes = listOf(
                FleetRemote("cluster-east", "pve", nodes = listOf("pve1")),
                FleetRemote("cluster-west", "pve", nodes = listOf("pve1")),
            ),
        )
        val pdmMetrics = StaticMetricData(
            feed = MetricFeedState(1, MetricFeedMode.Datacenter, newest = baseClockMs / 1000.0),
        ) { req ->
            MetricAnswer(req.keys.associateWith { key ->
                val v = if (key.metric == Metric.Cpu) {
                    if ((key.target as? MetricTarget.Guest)?.resource?.scope == "cluster-west") 0.65 else 0.25
                } else 1e6
                simpleBand(req.from, req.to, v)
            })
        }

        val themes = listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack, ThemeMode.HighContrast)
        try {
            for (theme in themes) {
                Appearance.preview(theme)
                val scene = ImageComposeScene(700, 960, Density(1f, fontScale = 1.35f), coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(LocalReduceMotion provides true) {
                            Surface(color = Tech.Canvas) {
                                FleetMetricsPageContent(
                                    state = pdmState,
                                    inView = { true },
                                    metrics = pdmMetrics,
                                    setStore = setStore,
                                    onOpenGuest = {},
                                    onOpenNode = {},
                                    clockMs = { baseClockMs },
                                )
                            }
                        }
                    }
                }
                try {
                    pump(scene, frames = 10)
                    val texts = allText(scene)
                    assertTrue(texts.any { "db-primary · cluster-east" in it }, "$theme missing east guest: $texts")
                    assertTrue(texts.any { "db-primary · cluster-west" in it }, "$theme missing west guest: $texts")
                    val descs = allDescriptions(scene)
                    assertTrue(descs.any { "CPU" in it }, "$theme missing metric descriptions")
                } finally {
                    scene.close()
                }
            }
        } finally {
            Appearance.preview(ThemeMode.Dark)
        }
    }

    @Test fun comparisonTitleNeverTouchesItsButton() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        var beside = 0
        var wrapped = 0
        for (width in 260..620 step 3) {
            val scene = ImageComposeScene(width, 300, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        FleetComparisonSection(FleetMetric.Cpu, emptyList(), MetricTimeView(), {}, {}, {})
                    }
                }
            }
            try {
                scene.render(16_000_000L).close()
                val nodes = collectNodes(scene)
                fun bounds(text: String, clickable: Boolean = false) = nodes.first { node ->
                    (!clickable || node.config.getOrNull(SemanticsActions.OnClick) != null) &&
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.equals(text, ignoreCase = true) }
                }.boundsInRoot
                val title = bounds("0 / 6")
                val button = bounds("Choose guests or nodes", clickable = true)
                if (button.top >= title.bottom) wrapped++ else {
                    beside++
                    val gap = button.left - title.right
                    assertTrue(gap >= 12f, "$width wide: only $gap between the title and its button")
                }
            } finally {
                scene.close()
            }
        }
        assertTrue(beside > 0 && wrapped > 0, "both layouts must be covered: beside $beside, wrapped $wrapped")
    }
}
