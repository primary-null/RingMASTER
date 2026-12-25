package local.ringleader.desktop.metrics.pages

import java.time.Instant
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import local.ringleader.core.FleetRemote
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PdmBackupHost
import local.ringleader.core.PdmBackupStatus
import local.ringleader.core.PdmCephCluster
import local.ringleader.core.PdmCephProblem
import local.ringleader.core.PdmCollection
import local.ringleader.core.PdmNode
import local.ringleader.core.PdmOverviewState
import local.ringleader.core.PdmPart
import local.ringleader.core.PdmResources
import local.ringleader.core.PdmStorage
import local.ringleader.core.PdmStore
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
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricTarget

/** Three invented clusters and a backup server behind one Datacenter Manager. One cluster fell silent an hour ago. */
internal class SampleClusters(private val end: Double) : MetricData {
    private val origin = "https://pdm.example:8443"
    val asked = mutableListOf<MetricRequest>()

    private fun cluster(name: String, count: Int, fill: Double, silent: Boolean = false): FleetRemote {
        val nodes = (1..count).map { PdmNode("$name-$it", "online", 0.2, 16.0, 30 * GIB, 64 * GIB) }
        val storage = nodes.map { PdmStorage(it.name, "local-zfs", "available", fill * 0.7 * 900 * GIB, 900 * GIB) } +
            nodes.map { PdmStorage(it.name, "tank", "available", fill * 4_000 * GIB, 4_000 * GIB, shared = true) }
        return FleetRemote(name, "pve", silent, if (silent) "The connection timed out." else null, nodes.map { it.name }, PdmResources(nodes, storage))
    }

    val overview: Overview = run {
        val clusters = listOf(cluster("home", 3, 0.41), cluster("office", 3, 0.91), cluster("lab", 1, 0.62, silent = true))
        val vault = FleetRemote("vault", "pbs", resources = PdmResources(
            stores = listOf(PdmStore("main", 7_800 * GIB, 10_000 * GIB), PdmStore("offsite", problem = "The store is not mounted.")),
            host = PdmBackupHost(0.12, 8.0, 6 * GIB, 32 * GIB),
        ))
        val names = listOf("web", "database", "mail", "build", "files", "metrics", "dns", "gateway")
        val guests = clusters.flatMapIndexed { c, cluster ->
            names.take(8 - c * 2).mapIndexed { i, name ->
                // The same numbers in every cluster: only the cluster tells them apart.
                Guest(origin, 100 + i, name, cluster.nodes[i % cluster.nodes.size], "VM", if (i == 5) "stopped" else "running",
                    scope = cluster.scope, metrics = GuestListMetrics(memoryLimitBytes = 8L shl 30))
            }
        }
        Overview(7, guests, remotes = clusters + vault)
    }

    val state = WorkspaceState(connected = true, live = true, kind = PDM_KIND, address = origin, connectionEpoch = 1, overview = overview)

    val reads = PdmOverviewState(
        collection = PdmPart(mapOf(
            "home" to PdmCollection("home", end - 240), "office" to PdmCollection("office", end - 410),
            "lab" to PdmCollection("lab", end - 3_900, "The connection timed out."), "vault" to PdmCollection("vault", end - 300),
        ), readAt = Instant.ofEpochSecond(end.toLong())),
        backups = mapOf("vault" to PdmPart(PdmBackupStatus(
            "vault", 0.18, 0.02, listOf(0.8, 0.6, 0.5), 7 * GIB, 32 * GIB, 0.0, 8 * GIB, 11 * GIB, 100 * GIB, 2_000_000.0))),
        ceph = PdmPart(listOf(PdmCephCluster("1", "office-ceph", "HEALTH_WARN", 3_900 * GIB, 12_000 * GIB, 9, 8, 3, 3, listOf("office"),
            listOf(PdmCephProblem("OSD_DOWN", "1 osds down"))))),
    )

    override val feed: StateFlow<MetricFeedState> = MutableStateFlow(MetricFeedState(1, MetricFeedMode.Datacenter, newest = end))
    override val engines: StateFlow<Map<MetricTarget, EngineMetricState>> = MutableStateFlow(emptyMap())

    override suspend fun read(request: MetricRequest): MetricAnswer {
        asked += request
        return MetricAnswer(request.keys.mapNotNull { key -> band(key, request)?.let { key to it } }.toMap())
    }

    private fun band(key: MetricKey, request: MetricRequest): MetricBand? {
        val target = key.target
        val scope = when (target) {
            is MetricTarget.Guest -> target.resource.scope
            is MetricTarget.Node -> target.scope
            else -> return null
        }
        val size = when (key.metric) {
            Metric.Cpu -> 1.0
            Metric.MemoryUsed -> 40 * GIB
            Metric.MemoryTotal -> 64 * GIB
            Metric.DiskRead, Metric.DiskWrite, Metric.NetIn, Metric.NetOut -> 30e6
            Metric.CpuWait -> 0.1
            else -> return null
        }
        val seed = (target.hashCode() and 0xffff) / 65_536.0
        val times = generateSequence(request.from) { it + 60 }.takeWhile { it <= minOf(request.to, end) }.toList().toDoubleArray()
        val values = DoubleArray(times.size) { i ->
            when {
                key.metric == Metric.MemoryTotal -> size
                scope == "lab" && times[i] > end - 3_900 -> Double.NaN
                else -> size * (0.15 + seed * 0.4 + sin(times[i] / 900 + seed * 6) * 0.1 + sin(times[i] / 170 + seed * 9) * 0.03).coerceAtLeast(0.01)
            }
        }
        return MetricBand(times, values, stretches = listOf(MetricStretch(request.from, request.to, 60.0, MetricSource.ServerHistory)))
    }

    override fun keys(target: MetricTarget): Set<MetricKey> = emptySet()
    override fun focus(owner: Any, target: MetricTarget) = Unit
    override fun release(owner: Any) = Unit

    companion object { const val GIB = 1024.0 * 1024 * 1024 }
}
