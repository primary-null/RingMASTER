package local.ringleader.desktop.metrics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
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
import org.junit.jupiter.api.Test
import java.io.File
import java.util.TimeZone
import kotlin.math.sin

/**
 * Opt-in gallery screenshots of the reusable metrics chart kit: set `RM_METRICS_KIT_SHOTS=<folder>`.
 * Off by default (matching `MetricsShotsTest` and `UiScreenshotsTest`). Invented sample data only; UTC clock.
 */
class MetricKitGalleryShotsTest {
    @Test fun gallery() {
        val dir = File(System.getenv("RM_METRICS_KIT_SHOTS") ?: return).apply { mkdirs() }
        val prevZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            runSceneTest { renderGallery(dir) }
        } finally {
            TimeZone.setDefault(prevZone)
            Appearance.preview(ThemeMode.Dark)
        }
    }

    private suspend fun renderGallery(dir: File) {
        val ctx = currentCoroutineContext()
        val n = 181
        val t0 = 1_766_586_000.0 // 2025-12-24 14:20:00 UTC
        val times = DoubleArray(n) { t0 + it * 10.0 }
        val backupFrom = times[72]
        val backupTo = times[126]

        fun wave(base: Double, amp: Double, phase: Double, bump: Double = 0.0, gap: IntRange? = null): MetricBand {
            val avg = DoubleArray(n) { i ->
                if (gap != null && i in gap) Double.NaN
                else {
                    val b = if (i in 72..126) bump else 0.0
                    (base + sin(i * 0.14 + phase) * amp + sin(i * 0.43) * (amp * 0.35) + b).coerceAtLeast(0.0)
                }
            }
            val lo = DoubleArray(n) { i -> if (avg[i].isNaN()) Double.NaN else (avg[i] * 0.82).coerceAtLeast(0.0) }
            val hi = DoubleArray(n) { i -> if (avg[i].isNaN()) Double.NaN else avg[i] * 1.18 }
            return MetricBand(times, avg, lo, hi)
        }

        val view = MetricTimeView(MetricTimePreset.Min30) { times.last() }
        view.setCustomRange(times.first(), times.last())
        view.hoverCursor(times[102])

        val looks = listOf(
            Triple("dark", ThemeMode.Dark, false),
            Triple("light", ThemeMode.Light, false),
            Triple("pitch", ThemeMode.PitchBlack, false),
            Triple("hc-dark", ThemeMode.HighContrast, false),
            Triple("hc-light", ThemeMode.HighContrast, true),
        )
        for ((name, mode, hcLight) in looks) {
            if (mode == ThemeMode.HighContrast) {
                Appearance.previewSystemContrast(null, light = hcLight, theme = ThemeMode.HighContrast, follow = true)
            } else {
                Appearance.preview(mode)
            }
            val scene = ImageComposeScene(1440, 1080, Density(1f), coroutineContext = ctx) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            GallerySheet(view, times, backupFrom, backupTo, ::wave)
                        }
                    }
                }
            }
            try {
                repeat(4) { scene.render((it + 1) * 16_000_000L).close(); yield() }
                scene.render(80_000_000L).use { img ->
                    File(dir, "metrics-kit-$name.png").writeBytes(img.encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }

    @Composable
    private fun GallerySheet(
        view: MetricTimeView,
        times: DoubleArray,
        backupFrom: Double,
        backupTo: Double,
        wave: (Double, Double, Double, Double, IntRange?) -> MetricBand,
    ) {
        val backupSpan = listOf(ChartSpan(backupFrom, backupTo, "Backup, 9 min"))
        val cpuNow = wave(0.28, 0.08, 0.2, 0.28, 36..42)
        val cpuPrev = MetricBand(times, wave(0.24, 0.06, 1.4, 0.0, null).avg)
        val heatRows = listOf(
            HeatRow("build", "build-runner", wave(0.62, 0.18, 0.1, 0.15, null), SeriesPalette.color(0)),
            HeatRow("db", "database", wave(0.30, 0.09, 0.8, 0.35, 36..42), SeriesPalette.color(1)),
            HeatRow("web", "web", wave(0.20, 0.07, 1.6, 0.24, null), SeriesPalette.color(2)),
            HeatRow("dns", "dns-service", wave(0.05, 0.02, 2.2, 0.0, null)),
        )
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricToolbar(view = view, liveLabel = "Live, 10 s", onExport = {})
            MetricHeatmap("CPU by guest", heatRows, MetricUnit.Fraction, view, top = 1.0, onRow = {})
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f)) {
                    MetricChart(
                        title = "CPU",
                        note = "% of 8 vCPU · min-max band & gap",
                        series = listOf(
                            ChartSeries("now", "Now", SeriesPalette.color(0), cpuNow),
                            ChartSeries("prev", "30 min earlier", SeriesPalette.muted, cpuPrev, style = SeriesStyle.Dashed),
                        ),
                        unit = MetricUnit.Fraction,
                        view = view,
                        spans = backupSpan,
                        limits = listOf(ChartLimit(0.85, "High, 85%", MetricTone.Critical)),
                        ceiling = 1.0,
                        plotHeight = 120.dp,
                    )
                }
                Box(Modifier.weight(1f)) {
                    MetricChart(
                        title = "Disk throughput by disk",
                        note = "MiB/s, read above, write below",
                        series = listOf(
                            ChartSeries("s0r", "scsi0 read", SeriesPalette.color(0), wave(12e6, 5e6, 0.2, 8e6, null)),
                            ChartSeries("s0w", "scsi0 write", SeriesPalette.color(0), wave(16e6, 6e6, 0.9, 6e6, null), below = true),
                            ChartSeries("s1r", "scsi1 read", SeriesPalette.color(1), wave(20e6, 8e6, 1.5, 85e6, null)),
                            ChartSeries("s1w", "scsi1 write", SeriesPalette.color(1), wave(26e6, 10e6, 2.1, 40e6, null), below = true),
                        ),
                        unit = MetricUnit.BytesPerSecond,
                        view = view,
                        spans = backupSpan,
                        plotHeight = 120.dp,
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1.4f)) {
                    MetricChart(
                        title = "Who is using the CPU",
                        note = "cores in use, by guest",
                        series = listOf(
                            ChartSeries("b", "build-runner", SeriesPalette.color(0), wave(4.4, 1.2, 0.3, 1.5, null)),
                            ChartSeries("w", "debian-workbench", SeriesPalette.color(1), wave(1.1, 0.4, 1.2, 0.8, null)),
                            ChartSeries("d", "dns-service", SeriesPalette.color(2), wave(0.3, 0.1, 2.0, 0.9, null)),
                            ChartSeries("m", "metrics", SeriesPalette.color(3), wave(0.6, 0.2, 2.7, 0.0, null)),
                            ChartSeries("h", "Host and other", SeriesPalette.muted, wave(0.8, 0.2, 3.1, 1.0, null)),
                        ),
                        unit = MetricUnit.Cores,
                        view = view,
                        shape = ChartShape.Stacked,
                        spans = backupSpan,
                        limits = listOf(ChartLimit(16.0, "16 threads")),
                        ceiling = 16.0,
                        plotHeight = 120.dp,
                    )
                }
                Box(Modifier.width(300.dp)) {
                    MetricChart(
                        title = "Disk latency (300 dp)",
                        note = "ms per op",
                        series = listOf(
                            ChartSeries("s0", "scsi0", SeriesPalette.color(0), wave(1.1, 0.4, 0.5, 0.3, null)),
                            ChartSeries("s1", "scsi1", SeriesPalette.color(1), wave(1.8, 0.6, 1.1, 12.0, null)),
                        ),
                        unit = MetricUnit.Milliseconds,
                        view = view,
                        limits = listOf(ChartLimit(10.0, "Slow, 10 ms", MetricTone.Critical)),
                        plotHeight = 100.dp,
                    )
                }
            }
        }
    }
}
