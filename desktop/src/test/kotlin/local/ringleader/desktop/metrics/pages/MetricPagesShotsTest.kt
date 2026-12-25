package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.Composable
import java.io.File
import java.util.TimeZone
import kotlin.test.Test
import kotlinx.coroutines.currentCoroutineContext
import local.ringleader.core.Workspace
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.runSceneTest

/**
 * Opt-in pictures of the metric sections: set `RM_METRICS_PAGES_SHOTS=<folder>`. Each
 * picture is as tall as its page. Invented sample data only.
 */
class MetricPagesShotsTest {
    @Test fun pages() {
        val dir = File(System.getenv("RM_METRICS_PAGES_SHOTS") ?: return).apply { mkdirs() }
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try { runSceneTest { render(dir) } } finally {
            TimeZone.setDefault(zone)
            Appearance.preview(ThemeMode.Dark)
        }
    }

    private suspend fun render(dir: File) {
        val sample = SampleMetricPages()
        val node: @Composable (Workspace) -> Unit = { NodeMetrics(sample.state, it, sample.node) }
        val guest: @Composable (Workspace) -> Unit = { GuestMetrics(sample.state, it, sample.database) }
        for ((look, apply) in metricLooks.filterKeys { it == "dark" || it == "light" }) for (width in listOf(1280, 420)) {
            apply()
            for ((name, content) in listOf("guest" to guest, "node" to node, "hardware" to node)) {
                val height = if (width == 1280) 2600 else 6400
                MetricPageScene(currentCoroutineContext(), width, height, source = sample.source(), content = content).use { page ->
                    page.settle()
                    if (name == "hardware") page.click("Hardware")
                    page.settle()
                    File(dir, "$name-$look-$width.png").writeBytes(page.png())
                }
            }
        }
    }
}
