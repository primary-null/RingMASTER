package local.ringleader.core.metrics

import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import local.ringleader.core.Connection
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.InventoryGateway
import local.ringleader.core.LiveInventoryGateway
import local.ringleader.core.PdmMetricReads
import local.ringleader.core.Workspace
import local.ringleader.core.metrics.archive.OpenArchive

/**
 * The metric reads that go with an inventory source. Only the live one gets real ones: a workspace over made-up data sends
 * nothing and records what its inventory says.
 */
internal fun metricReadsFor(inventory: InventoryGateway): (Workspace) -> MetricGateway? = { workspace ->
    if (inventory is LiveInventoryGateway) LiveMetricGateway({ workspace.state.value.overview?.guests.orEmpty() }) else null
}

/** Opens the saved history of the server with this identity. */
typealias MetricArchiveOpener = (server: String) -> OpenArchive

/** The engine behind [Workspace.metrics]. Only what a real server says is saved: without a [gateway] the data is made up. */
internal fun openMetricEngine(
    workspace: Workspace, scope: CoroutineScope, gateway: MetricGateway?, clock: () -> Instant,
    connection: () -> Connection?, engines: EngineMetricReads?, expire: (Long, String?) -> Unit,
    archive: MetricArchiveOpener? = null, datacenter: PdmMetricReads? = null,
) = MetricEngine(
    scope, workspace.state, connection, { workspace.inView }, gateway, expire,
    conversion = { MetricRates().let { rates -> MetricConversion(rates::convert) } },
    inventory = ::parseInventoryMetrics, history = workspace::metricHistory, clock = clock, engineReads = engines,
    openArchive = archive.takeIf { gateway != null }, datacenter = datacenter,
)

/** One history read for a chart, by what the chart shows. The workspace's own refusals apply. */
private suspend fun Workspace.metricHistory(target: MetricTarget, timeframe: String, cf: String): InspectionSection<List<HistoryPoint>> =
    if (target.cluster.isNotEmpty()) pdmHistory.read(target, timeframe, cf) else when (target) {
        is MetricTarget.Node -> readHistory(null, target.name, timeframe, cf)
        is MetricTarget.Storage -> readStorageHistory(target.node, target.storage, timeframe, cf)
        is MetricTarget.Guest -> state.value.overview?.guests?.singleOrNull { it.resource == target.resource }
            ?.let { readHistory(it, null, timeframe, cf) } ?: InspectionSection(error = "The guest is no longer in the inventory.")
        else -> InspectionSection(error = "Proxmox keeps no history of this.")
    }
