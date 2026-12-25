package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.Overview
import local.ringleader.core.RecordedMember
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
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest
import org.junit.jupiter.api.Test
import kotlin.math.sin

/**
 * Opt-in screenshots of the Metrics page: set `RM_FLEET_METRICS_SHOTS=<folder>`.
 * Off by default (matching `MetricKitGalleryShotsTest`). Invented sample data only; UTC clock.
 */
class FleetMetricsShotsTest {
    @Test fun fleetMetricsShots() {
        val dir = File(System.getenv("RM_FLEET_METRICS_SHOTS") ?: return).apply { mkdirs() }
        val prevZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            runSceneTest { renderShots(dir) }
        } finally {
            TimeZone.setDefault(prevZone)
            Appearance.preview(ThemeMode.Dark)
        }
    }

    private suspend fun renderShots(dir: File) {
        val ctx = currentCoroutineContext()
        val origin = "https://pve.example:8006"
        val tEnd = 1_766_587_800.0 // 2025-12-24 14:50:00 UTC
        val tStart = tEnd - 1800.0
        val n = 181
        val times = DoubleArray(n) { tStart + it * 10.0 }

        fun wave(base: Double, amp: Double, phase: Double, bump: Double = 0.0, gap: IntRange? = null): MetricBand {
            val avg = DoubleArray(n) { i ->
                if (gap != null && i in gap) Double.NaN
                else {
                    val b = if (i in 72..126) bump else 0.0
                    (base + sin(i * 0.14 + phase) * amp + sin(i * 0.43) * (amp * 0.3) + b).coerceAtLeast(0.0)
                }
            }
            return MetricBand(times, avg)
        }

        val members = listOf(
            RecordedMember(origin, "pve-east", "online", null, 0.42, 16.0, 28_000_000_000, 64_000_000_000, null, null, 86400),
            RecordedMember(origin, "pve-west", "online", null, 0.24, 16.0, 18_000_000_000, 64_000_000_000, null, null, 86400),
        )
        val specs = listOf(
            Triple(101, "build-runner", "pve-east"),
            Triple(102, "database", "pve-east"),
            Triple(103, "web", "pve-west"),
            Triple(104, "debian-workbench", "pve-east"),
            Triple(105, "metrics", "pve-west"),
            Triple(106, "media-library", "pve-west"),
            Triple(107, "gateway", "pve-east"),
            Triple(108, "dns-service", "pve-west"),
            Triple(109, "archive-cold", "pve-west"),
        )
        val guests = specs.map { (id, name, node) ->
            Guest(
                origin, id, name, node, "VM", "running",
                tags = listOf(if (node == "pve-east") "prod" else "infra"),
                metrics = GuestListMetrics(memoryLimitBytes = 8L * 1024 * 1024 * 1024),
            )
        }
        val wsState = WorkspaceState(
            connected = true,
            address = origin,
            connectionEpoch = 1,
            overview = Overview(members.size, guests, members = members),
        )

        val fakeData = object : MetricData {
            override val feed: StateFlow<MetricFeedState> =
                MutableStateFlow(MetricFeedState(1, MetricFeedMode.Export, newest = tEnd))
            override val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = MutableStateFlow(emptyMap())
            override suspend fun read(request: MetricRequest): MetricAnswer {
                val map = LinkedHashMap<MetricKey, MetricBand>()
                for (key in request.keys) {
                    val target = key.target
                    if (target is MetricTarget.Guest && target.resource.vmid == 109) continue // "No readings" row
                    val seed = when (target) {
                        is MetricTarget.Guest -> (target.resource.vmid - 100)
                        is MetricTarget.Node -> if (target.name == "pve-east") 1 else 2
                        else -> 1
                    }
                    val band = when (key.metric) {
                        Metric.Cpu -> wave(
                            base = (0.68 - seed * 0.075).coerceAtLeast(0.03),
                            amp = 0.08,
                            phase = seed * 0.6,
                            bump = if (seed <= 3) 0.20 else 0.0,
                            gap = if (seed == 2) 34..40 else null,
                        )
                        Metric.MemoryUsed -> wave((6.5e9 - seed * 0.6e9).coerceAtLeast(0.6e9), 0.2e9, seed * 0.4)
                        Metric.MemoryTotal -> MetricBand(times, DoubleArray(n) { 8e9 })
                        Metric.DiskRead -> wave((18e6 - seed * 1.8e6).coerceAtLeast(0.5e6), 4e6, seed * 0.5)
                        Metric.DiskWrite -> wave((32e6 - seed * 3.2e6).coerceAtLeast(0.4e6), 6e6, seed * 0.7, bump = if (seed == 2) 45e6 else 0.0)
                        Metric.NetIn -> wave((14e6 - seed * 1.2e6).coerceAtLeast(0.3e6), 3e6, seed * 0.9)
                        Metric.NetOut -> wave((9e6 - seed * 0.9e6).coerceAtLeast(0.2e6), 2e6, seed * 1.1)
                        Metric.CpuWait -> wave(0.03 * seed, 0.01, seed * 0.3)
                        else -> null
                    }
                    if (band != null) map[key] = band
                }
                return MetricAnswer(map)
            }
            override fun keys(target: MetricTarget): Set<MetricKey> = emptySet()
            override fun focus(owner: Any, target: MetricTarget) = Unit
            override fun release(owner: Any) = Unit
        }

        val tmpDir = Files.createTempDirectory("rm-fleet-shots")
        val setStore = FleetSetStore(tmpDir.resolve("metric-sets.json"))
        setStore.save(
            origin,
            "Database servers",
            FleetMetric.Cpu,
            listOf(FleetTarget.GuestTarget(guests[0].resource), FleetTarget.GuestTarget(guests[1].resource)),
            MetricTimePreset.Min30,
        )

        val variants = listOf(
            Triple("1440-dark", 1440 to 1320, ThemeMode.Dark),
            Triple("1440-light", 1440 to 1320, ThemeMode.Light),
            Triple("760-dark", 760 to 1560, ThemeMode.Dark),
            Triple("760-light", 760 to 1560, ThemeMode.Light),
        )

        for ((name, dims, mode) in variants) {
            Appearance.preview(mode)
            val scene = ImageComposeScene(dims.first, dims.second, Density(1f), coroutineContext = ctx) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            FleetMetricsPageContent(
                                state = wsState,
                                inView = { true },
                                metrics = fakeData,
                                setStore = setStore,
                                onOpenGuest = {},
                                onOpenNode = {},
                                clockMs = { (tEnd * 1000.0).toLong() },
                            )
                        }
                    }
                }
            }
            try {
                repeat(12) {
                    scene.render((it + 1) * 16_000_000L).close()
                    yield()
                    delay(10)
                }
                scene.render(240_000_000L).use { img ->
                    File(dir, "fleet-metrics-$name.png").writeBytes(img.encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }
}
