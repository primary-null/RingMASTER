package local.ringleader.core

import kotlinx.coroutines.delay
import local.ringleader.core.metrics.CounterReading
import local.ringleader.core.metrics.GaugeReading
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBatch
import local.ringleader.core.metrics.MetricCounter
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget

/** A Datacenter Manager that is made up here. It counts every read and how many run at once. */
internal class FakeDatacenter(val origin: String = "https://pdm.example.test:8443") : PdmReadGateway, PdmMetricReads {
    /** By cluster, so a value shows whose it is. */
    var level: (String) -> Double = { if (it == "lab-a") 0.1 else 0.2 }
    var remotes = listOf(PdmRemoteRecord("lab-a", "pve"), PdmRemoteRecord("lab-b", "pve"))
    var groups = listOf(group("lab-a"), group("lab-b"))
    val asks = mutableListOf<String>()
    var running = 0
    var most = 0
    var before: suspend (String) -> Unit = {}
    var rows: (MetricTarget, String) -> List<HistoryPoint> = { _, _ -> emptyList() }
    var collections = listOf(PdmCollection("lab-a", 1_000.0), PdmCollection("lab-b", null, "timed out"))
    var cephs = emptyList<PdmCephCluster>()

    override val metrics: PdmMetricReads get() = this
    override suspend fun read(connection: Connection) = PdmFleetDocument("1.2.2", "1", "abc", remotes, groups)

    fun guest(scope: String, id: Int = 100, node: String = "node-a") = Guest(
        origin, id, "vm-$id", node, "VM", "running", scope = scope, metrics = GuestListMetrics(cpuFraction = level(scope), maxCpu = 4.0),
    )

    fun group(scope: String, guests: List<Guest> = listOf(guest(scope)), error: String? = null) = PdmResourceGroup(
        scope, error, if (error == null) guests else emptyList(), if (error == null) listOf("node-a") else emptyList(),
        if (error == null) PdmResources(listOf(PdmNode("node-a", "online", level(scope), 8.0)), listOf(PdmStorage("node-a", "local", "available", 1.0, 2.0)))
        else PdmResources.None,
    )

    private suspend fun <T> answer(ask: String, reply: () -> T): T {
        asks += ask
        running++; most = maxOf(most, running)
        try { before(ask); return reply() } finally { running-- }
    }

    override suspend fun history(connection: Connection, target: MetricTarget, timeframe: String, cf: String) =
        answer(brief(pdmHistoryPath(target, timeframe, cf))) { rows(target, timeframe) }

    private fun brief(path: String) = path.removePrefix("/api2/json/").replace("/rrddata?timeframe=", " ").replace("&cf=", " ")

    override suspend fun guest(connection: Connection, guest: Guest, at: Double) = answer("live ${guest.scope} ${guest.id}") {
        val target = MetricTarget.Guest(guest.resource)
        MetricBatch(
            listOf(GaugeReading(MetricKey(target, Metric.Cpu), at, 0.9)),
            listOf(CounterReading(target, MetricCounter.DiskRead, null, at, at * 50.0, "run")),
        )
    }

    override suspend fun node(connection: Connection, node: MetricTarget.Node, at: Double) = answer("live ${node.scope} ${node.name}") {
        MetricBatch(listOf(GaugeReading(MetricKey(node, Metric.Cpu), at, 0.8)))
    }

    override suspend fun collection(connection: Connection) = answer("collection") { collections }
    override suspend fun backup(connection: Connection, scope: String) = answer("backup $scope") { PdmBackupStatus(scope, cpu = 0.3) }
    override suspend fun ceph(connection: Connection) = answer("ceph") { cephs }
    override suspend fun cephSummary(connection: Connection, id: String) =
        answer("ceph $id") { PdmCephCluster(id, id, "HEALTH_OK", 5.0, 10.0) }

    suspend fun slowly(ask: String, part: String, millis: Long) { if (part in ask) delay(millis) }
}
