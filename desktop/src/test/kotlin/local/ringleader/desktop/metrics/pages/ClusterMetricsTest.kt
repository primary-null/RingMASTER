@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest

class ClusterMetricsTest {
    private val end = 1_766_587_800.0
    private val sample = SampleClusters(end)
    private val clusters = clustersOf(sample.overview)

    @Test fun aSharedStorageIsCountedOnceAndTheFullestComesFirst() {
        val all = fullestStorage(clusters)
        assertEquals("office, shared" to "tank", all.first().let { it.where to it.name })
        assertEquals(1, all.count { it.where == "office, shared" })
        assertEquals(3, all.count { it.where.startsWith("home, home-") })
        // A store without numbers is not a store with nothing in it.
        assertEquals(listOf("main"), fullestStores(backupServersOf(sample.overview)).map { it.name })
    }

    @Test fun theFiguresSayWhichClusterIsSilentAndHideNamesWhenAsked() {
        val figures = clusterFigures(sample.overview, clusters, backupServersOf(sample.overview)).associateBy { it.label }
        assertEquals("2 of 3", figures.getValue("Clusters answering").value)
        assertEquals("lab is silent", figures.getValue("Clusters answering").detail)
        assertEquals("6 of 7", figures.getValue("Nodes online").value)
        assertEquals(MetricTone.Attention, figures.getValue("Fullest storage").tone)
        val hidden = clusterFigures(sample.overview, clusters, backupServersOf(sample.overview), hidden = true)
        for (name in listOf("lab", "office", "tank", "vault", "main")) assertFalse(hidden.any { name in it.detail }, name)
    }

    @Test fun aClusterLineWeighsItsNodesAndLeavesAGapWhereNoneSpoke() {
        fun band(vararg points: Pair<Double, Double>) = MetricBand(points.map { it.first }.toDoubleArray(), points.map { it.second }.toDoubleArray())
        val large = WeightedBand(band(0.0 to 1.0, 60.0 to 1.0), 30.0)
        // Read a little later, and it also knows the last minute.
        val small = WeightedBand(band(7.0 to 0.0, 68.0 to 0.0, 187.0 to 0.5), 10.0)
        val line = clusterBand(listOf(large, small), 0.0, 239.0)
        assertEquals(4, line.size)
        assertEquals(0.75, line.avg[0], 1e-9)
        assertEquals(0.75, line.avg[1], 1e-9)
        assertTrue(line.avg[2].isNaN())
        assertEquals(0.5, line.avg[3], 1e-9)
        assertEquals(0, clusterBand(emptyList(), 0.0, 60.0).size)
    }

    @Test fun lateAndSilentClustersAreMarked() {
        val rows = freshness(clusters, sample.reads, Instant.ofEpochSecond(end.toLong())).associateBy { it.scope }
        assertEquals("Collected 4 min ago", rows.getValue("home").text)
        assertFalse(rows.getValue("home").late)
        assertEquals("Collected 1 h 5 min ago", rows.getValue("lab").text)
        assertTrue(rows.getValue("lab").late)
        assertEquals("not known", nodesOf(sample.overview).single { it.scope == "lab" }.status)
    }

    @Test fun nodesAreReadBeforeGuestsInEveryWindow() {
        val guests = runningGuestsOf(sample.overview)
        val nodes = nodesOf(sample.overview)
        val plan = planFleetRead(guests, guests, nodes, emptyMap(), false, 900.0, emptyMap(), FleetMetric.Cpu, end - 900, end, true, remote = true)
        assertEquals(nodes.map { it.target }, plan.groups.flatten().take(nodes.size))
        assertTrue(plan.groups.all { it.size <= LONG_WINDOW_GROUP_SIZE })
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = buildList {
        fun visit(node: SemanticsNode) { add(node); node.children.forEach(::visit) }
        scene.semanticsOwners.forEach { visit(it.rootSemanticsNode) }
    }

    private suspend fun page(width: Int, height: Int, test: suspend (ImageComposeScene, suspend () -> Unit) -> Unit) {
        val sets = FleetSetStore(Files.createTempDirectory("rm-clusters").resolve("metric-sets.json"))
        val scene = ImageComposeScene(width, height, Density(1f), coroutineContext = currentCoroutineContext()) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        FleetMetricsPageContent(sample.state, { true }, sample, sets, onOpenGuest = {}, onOpenNode = {},
                            clockMs = { (end * 1000).toLong() }, clusterReads = sample.reads)
                    }
                }
            }
        }
        var at = 0L
        val settle: suspend () -> Unit = { repeat(40) { at += 16_000_000L; scene.render(at).close(); yield(); delay(10) } }
        try { settle(); test(scene, settle) } finally { scene.close() }
    }

    @Test fun thePageShowsEveryClusterThenOnlyTheChosenOne() = runSceneTest {
        page(1440, 3600) { scene, settle ->
            fun texts() = nodes(scene).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { line -> line.text } }
            val all = texts()
            for (wanted in listOf("CPU by node", "CPU by cluster", "Memory by cluster", "Fullest storage", "How fresh each one is", "vault", "office-ceph")) {
                assertContains(all, wanted)
            }
            assertContains(all, "lab, silent")
            sample.asked.clear()
            nodes(scene).first { "Show only home" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertFalse("CPU by cluster" in texts())
            val scopes = sample.asked.last().keys.map { key ->
                when (val target = key.target) { is MetricTarget.Node -> target.scope; is MetricTarget.Guest -> target.resource.scope; else -> "" }
            }
            assertContains(scopes, "home")
        }
    }

    /** Opt-in pictures, like [FleetMetricsShotsTest]. Invented data only. */
    @Test fun pictures() {
        val dir = File(System.getenv("RM_FLEET_METRICS_SHOTS") ?: return).apply { mkdirs() }
        try {
            for ((name, size, mode) in listOf(
                Triple("1440-dark", 1440 to 2600, ThemeMode.Dark), Triple("760-light", 760 to 2600, ThemeMode.Light),
            )) {
                Appearance.preview(mode)
                runSceneTest {
                    page(size.first, size.second) { scene, _ ->
                        scene.render(2_000_000_000L).use { File(dir, "all-clusters-$name.png").writeBytes(it.encodeToData()!!.bytes) }
                    }
                }
            }
        } finally { Appearance.preview(ThemeMode.Dark) }
    }
}
