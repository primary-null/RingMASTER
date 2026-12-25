package local.ringleader.desktop.metrics.pages

import local.ringleader.core.Guest
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricTarget

internal const val LONG_WINDOW_SECONDS = 3600.0
internal const val DAY_WINDOW_SECONDS = 86_400.0
internal const val LONG_WINDOW_EXTRA_TARGETS = 10
internal const val LONG_WINDOW_GROUP_SIZE = 8
internal const val FEED_THROTTLE_SHORT_MS = 10_000L
internal const val TYPING_PAUSE_MS = 350L
internal const val FEED_THROTTLE_DAY_MS = 60_000L
/** Nodes read for the clusters' lines. More are listed without a line. */
internal const val MOST_CLUSTER_NODES = 48

/** Without a line for this long the reader asks the server for the target's history. */
private const val HOLE_SECONDS = 120.0

/** The pause before a paused window whose history could not be read is asked for again: 10 s, then twice as long each time. */
internal fun historyRetryPause(failures: Int): Long = minOf(10_000L shl (failures - 1).coerceIn(0, 5), 300_000L)

/** The export has these values for every guest. Proxmox keeps pressure only in the history of each guest. */
internal val FleetMetric.inExport get() = this != FleetMetric.IoPressure && this != FleetMetric.CpuPressure

/** The samples of this computer fill [from] to [to]: nothing came from the server's history and no hole would send for it. */
private fun MetricBand.isLocal(from: Double, to: Double): Boolean {
    if (stretches.any { it.source == MetricSource.ServerHistory && it.to > from && it.from < to }) return false
    var last = from
    for (i in 0 until size) {
        if (times[i] > to) break
        if (times[i] < from || !avg[i].isFinite()) continue
        if (times[i] - last >= HOLE_SECONDS) return false
        last = times[i]
    }
    return to - last < HOLE_SECONDS
}

/** True when reading all guests would send next to nothing to the server, judged by the guests among the [keys] just read. */
internal fun memoryCovers(keys: Collection<MetricKey>, bands: Map<MetricKey, MetricBand>, from: Double, to: Double): Boolean {
    val guests = keys.filter { it.target is MetricTarget.Guest }.groupBy { it.target }
    // A guest that has just started has no older samples; one in twenty may be like that.
    return guests.isNotEmpty() && guests.count { (_, own) -> own.any { bands[it]?.isLocal(from, to) != true } } <= guests.size / 20
}

/** Pure plan of which target groups to fetch and which guests feed the Busiest tables. */
internal data class FleetReadPlan(
    val groups: List<List<FleetTarget>>,
    val busiestGuests: List<Guest>,
    val busiestPartial: Boolean,
)

/**
 * Plans the target groups to read for one window.
 *
 * For windows up to 1 hour that are [inMemory], reads all running guests and nodes in one request.
 * For every other window, caps the request to `visibleRows + 10` targets and splits them into
 * sequential groups of at most 8 targets. Datacenter Manager keeps the history of every cluster itself, so there every
 * window counts as long ([remote]), and the nodes, which make up the clusters' own lines, come before the guests.
 */
internal fun planFleetRead(
    runningGuests: List<Guest>,
    filteredGuests: List<Guest>,
    nodes: List<FleetNodeInfo>,
    comparisonSlots: Map<FleetTarget, Int>,
    showAll: Boolean,
    spanSeconds: Double,
    existingBands: Map<MetricKey, MetricBand>,
    metric: FleetMetric,
    from: Double,
    to: Double,
    showCluster: Boolean,
    remote: Boolean = false,
    inMemory: Boolean = false,
): FleetReadPlan {
    val longWindow = remote || !inMemory || spanSeconds > LONG_WINDOW_SECONDS
    if (!longWindow) {
        val targets = LinkedHashSet<FleetTarget>(runningGuests.size + nodes.size + comparisonSlots.size)
        runningGuests.forEach { targets.add(FleetTarget.GuestTarget(it.resource)) }
        nodes.forEach { targets.add(it.target) }
        comparisonSlots.keys.forEach { targets.add(it) }
        val groups = if (targets.isEmpty()) emptyList() else listOf(targets.toList())
        return FleetReadPlan(groups = groups, busiestGuests = runningGuests, busiestPartial = false)
    }

    val visibleCount = if (showAll) filteredGuests.size else minOf(filteredGuests.size, DEFAULT_VISIBLE_ROWS)
    val maxTargets = visibleCount + maxOf(LONG_WINDOW_EXTRA_TARGETS, if (remote) minOf(nodes.size, MOST_CLUSTER_NODES) else 0)
    val orderedFiltered = if (existingBands.isEmpty()) {
        filteredGuests
    } else {
        rankGuests(filteredGuests, existingBands, metric, from, to, showCluster).map { it.guest }
    }

    val chosen = LinkedHashSet<FleetTarget>(maxTargets)
    fun addUpToCap(target: FleetTarget) {
        if (chosen.size < maxTargets) chosen.add(target)
    }

    // Priority: compared targets first, then visible filtered rows, then nodes, then up to +10 extra rows.
    comparisonSlots.keys.forEach(::addUpToCap)
    if (remote) nodes.take(MOST_CLUSTER_NODES).forEach { addUpToCap(it.target) }
    orderedFiltered.take(visibleCount).forEach { addUpToCap(FleetTarget.GuestTarget(it.resource)) }
    if (!remote) nodes.forEach { addUpToCap(it.target) }
    orderedFiltered.drop(visibleCount).forEach { addUpToCap(FleetTarget.GuestTarget(it.resource)) }

    val groups = chosen.toList().chunked(LONG_WINDOW_GROUP_SIZE)
    val readResources = chosen.filterIsInstance<FleetTarget.GuestTarget>().mapTo(HashSet()) { it.resource }
    val busiestPool = runningGuests.filter { it.resource in readResources }
    return FleetReadPlan(groups = groups, busiestGuests = busiestPool, busiestPartial = busiestPool.size < runningGuests.size)
}

internal fun buildMetricKeys(
    targets: List<FleetTarget>,
    selectedMetric: FleetMetric,
    comparedTargets: Set<FleetTarget>,
): List<MetricKey> {
    val keys = LinkedHashSet<MetricKey>(targets.size * 7)
    for (target in targets) {
        when (target) {
            is FleetTarget.GuestTarget -> keys.addAll(guestRequestKeys(target.metricTarget, selectedMetric))
            is FleetTarget.NodeTarget -> keys.addAll(
                nodeRequestKeys(target.metricTarget, selectedMetric, target in comparedTargets),
            )
        }
    }
    return keys.toList()
}
