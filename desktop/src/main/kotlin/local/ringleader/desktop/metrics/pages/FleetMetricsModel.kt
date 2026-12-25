package local.ringleader.desktop.metrics.pages

import java.util.Locale
import local.ringleader.core.Guest
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.metrics.computeBandStats
import kotlin.math.abs

internal const val DEFAULT_VISIBLE_ROWS = 30
internal const val MAX_COMPARISON_TARGETS = 6
internal const val BUSIEST_TOP_COUNT = 5

/** Metric choices offered at the top of the Metrics page. */
enum class FleetMetric(
    val label: String,
    val unit: MetricUnit,
    val note: String,
    val ceiling: Double?,
) {
    Cpu("CPU", MetricUnit.Fraction, "% of each guest's own cores", 1.0),
    Memory("Memory", MetricUnit.Fraction, "Used / total", 1.0),
    Disk("Disk", MetricUnit.BytesPerSecond, "Read + write", null),
    Network("Network", MetricUnit.BytesPerSecond, "In + out", null),
    IoPressure("IO pressure", MetricUnit.Percent, "% of time waiting on IO", 100.0),
    CpuPressure("CPU pressure", MetricUnit.Percent, "% of time waiting on CPU", 100.0),
}

/** Stable identifier for a guest or node that can be compared or saved in a set. */
sealed interface FleetTarget {
    val stableId: String
    val metricTarget: MetricTarget

    data class GuestTarget(val resource: ResourceId) : FleetTarget {
        override val stableId: String
            get() = "guest|${resource.scope}|${resource.kind}|${resource.vmid}"
        override val metricTarget: MetricTarget
            get() = MetricTarget.Guest(resource)
    }

    data class NodeTarget(val name: String, val scope: String = "") : FleetTarget {
        override val stableId: String
            get() = "node|$scope|$name"
        override val metricTarget: MetricTarget
            get() = MetricTarget.Node(name, scope)
    }
}

/** One node shown in the Nodes section and available for comparison. */
data class FleetNodeInfo(
    val name: String,
    val scope: String = "",
    val status: String = "online",
    val maxMemoryBytes: Long? = null,
) {
    val target: FleetTarget.NodeTarget get() = FleetTarget.NodeTarget(name, scope)
    val filterKey: String get() = nodeFilterKey(name, scope)
    fun displayName(showCluster: Boolean): String =
        if (showCluster && scope.isNotBlank()) "$name · $scope" else name
}

/** One running guest row after ranking over the active time window. */
data class RankedGuestRow(
    val guest: Guest,
    val displayName: String,
    val band: MetricBand,
    val average: Double?,
) {
    val target: FleetTarget.GuestTarget get() = FleetTarget.GuestTarget(guest.resource)
    val hasReadings: Boolean get() = average != null
}

/** One entry in a Busiest Guests top-5 table. */
data class BusiestEntry(
    val guest: Guest,
    val displayName: String,
    val average: Double,
) {
    val target: FleetTarget.GuestTarget get() = FleetTarget.GuestTarget(guest.resource)
}

/** One node's small-multiples row (CPU, memory, IO wait, network). */
data class NodeSmallMultiples(
    val node: FleetNodeInfo,
    val displayName: String,
    val cpu: MetricBand,
    val memory: MetricBand,
    val memoryTotalBytes: Double?,
    val ioWait: MetricBand,
    val netIn: MetricBand,
    val netOut: MetricBand,
)

/** One resolved series for the Comparison chart. */
data class ComparisonItem(
    val target: FleetTarget,
    val label: String,
    val slot: Int,
    val band: MetricBand,
)

/** Computed, UI-ready snapshot produced off the UI thread so large fleets render smoothly. */
data class FleetSnapshot(
    val runningTotal: Int = 0,
    val filteredGuests: List<RankedGuestRow> = emptyList(),
    val visibleGuests: List<RankedGuestRow> = emptyList(),
    val heatmapTop: Double = 1.0,
    val comparison: List<ComparisonItem> = emptyList(),
    val busiestCpu: List<BusiestEntry> = emptyList(),
    val busiestMemory: List<BusiestEntry> = emptyList(),
    val busiestDisk: List<BusiestEntry> = emptyList(),
    val busiestNetwork: List<BusiestEntry> = emptyList(),
    val busiestSampleCount: Int = 0,
    val busiestPartial: Boolean = false,
    val nodes: List<NodeSmallMultiples> = emptyList(),
    val answerNote: String? = null,
)

internal fun isPdmConnection(kind: String, guests: List<Guest>): Boolean =
    kind == PDM_KIND || guests.any { it.scope.isNotBlank() }

internal fun nodeFilterKey(node: String, scope: String): String =
    if (scope.isBlank()) node else "$scope / $node"

internal fun guestDisplayName(guest: Guest, showCluster: Boolean): String {
    val base = guest.name.trim().ifBlank { "${guest.kind} ${guest.id}" }
    return if (showCluster && guest.scope.isNotBlank()) "$base · ${guest.scope}" else base
}

/** Running non-template guests from an overview, deterministically ordered by identity. */
internal fun runningGuestsOf(overview: Overview?): List<Guest> =
    overview?.guests.orEmpty()
        .filter { !it.template && it.status.equals("running", ignoreCase = true) }
        .sortedWith(guestIdentityOrder)

/** Nodes from members (direct PVE) or remotes/guests (PDM). */
internal fun nodesOf(overview: Overview?): List<FleetNodeInfo> {
    if (overview == null) return emptyList()
    if (overview.members.isNotEmpty()) {
        return overview.members
            .map { FleetNodeInfo(it.name, "", it.status, it.maxMemoryBytes) }
            .sortedWith(compareBy({ it.scope.lowercase(Locale.ROOT) }, { it.name.lowercase(Locale.ROOT) }))
    }
    val seen = LinkedHashMap<Pair<String, String>, FleetNodeInfo>()
    for (remote in overview.remotes) {
        val known = remote.resources.nodes.associateBy { it.name }
        for (node in remote.nodes) {
            // A cluster that is silent says nothing about its nodes: they may well be running.
            val status = if (remote.stale || remote.error != null) "not known" else known[node]?.status?.ifBlank { null } ?: "online"
            seen.putIfAbsent(remote.scope to node, FleetNodeInfo(node, remote.scope, status, known[node]?.memoryTotal?.toLong()))
        }
    }
    for (guest in overview.guests) {
        if (guest.node.isNotBlank()) {
            seen.putIfAbsent(guest.scope to guest.node, FleetNodeInfo(guest.node, guest.scope, "online", null))
        }
    }
    return seen.values.sortedWith(compareBy({ it.scope.lowercase(Locale.ROOT) }, { it.name.lowercase(Locale.ROOT) }))
}

/** Distinct node filter keys available across running guests and cluster nodes. */
internal fun nodeFilterOptions(runningGuests: List<Guest>, nodes: List<FleetNodeInfo>): List<String> {
    val keys = LinkedHashSet<String>()
    nodes.forEach { keys.add(it.filterKey) }
    runningGuests.forEach { if (it.node.isNotBlank()) keys.add(nodeFilterKey(it.node, it.scope)) }
    return keys.sortedBy { it.lowercase(Locale.ROOT) }
}

/** Matches a guest against the text filter (name, VM id, node, cluster scope, tags) and optional node filter. */
internal fun matchesGuestFilter(guest: Guest, query: String, nodeFilter: String?): Boolean {
    if (nodeFilter != null && nodeFilterKey(guest.node, guest.scope) != nodeFilter) return false
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return true
    val terms = trimmed.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
    val name = guest.name.lowercase(Locale.ROOT)
    val idText = guest.id.toString()
    val node = guest.node.lowercase(Locale.ROOT)
    val scope = guest.scope.lowercase(Locale.ROOT)
    val tags = guest.tags.map { it.lowercase(Locale.ROOT) }
    return terms.all { term ->
        term in name || term in idText || term in node ||
            (scope.isNotEmpty() && term in scope) || tags.any { term in it }
    }
}

/** Metric keys needed to compute one [FleetMetric] for [target]. */
internal fun metricKeysFor(target: MetricTarget, metric: FleetMetric): List<MetricKey> = when (metric) {
    FleetMetric.Cpu -> listOf(MetricKey(target, Metric.Cpu))
    FleetMetric.Memory -> listOf(MetricKey(target, Metric.MemoryUsed), MetricKey(target, Metric.MemoryTotal))
    FleetMetric.Disk -> listOf(MetricKey(target, Metric.DiskRead), MetricKey(target, Metric.DiskWrite))
    FleetMetric.Network -> listOf(MetricKey(target, Metric.NetIn), MetricKey(target, Metric.NetOut))
    FleetMetric.IoPressure -> listOf(MetricKey(target, Metric.PressureIoSome))
    FleetMetric.CpuPressure -> listOf(MetricKey(target, Metric.PressureCpuSome))
}

/** Keys requested for a guest: covers the 4 busiest-guest tables plus the active metric. */
internal fun guestRequestKeys(target: MetricTarget, selected: FleetMetric): List<MetricKey> {
    val out = ArrayList<MetricKey>(8)
    out.add(MetricKey(target, Metric.Cpu))
    out.add(MetricKey(target, Metric.MemoryUsed))
    out.add(MetricKey(target, Metric.MemoryTotal))
    out.add(MetricKey(target, Metric.DiskRead))
    out.add(MetricKey(target, Metric.DiskWrite))
    out.add(MetricKey(target, Metric.NetIn))
    out.add(MetricKey(target, Metric.NetOut))
    if (selected == FleetMetric.IoPressure) out.add(MetricKey(target, Metric.PressureIoSome))
    if (selected == FleetMetric.CpuPressure) out.add(MetricKey(target, Metric.PressureCpuSome))
    return out
}

/** Keys requested for a node: covers the 4 small multiples plus the active metric when compared. */
internal fun nodeRequestKeys(target: MetricTarget, selected: FleetMetric, compared: Boolean): List<MetricKey> {
    val out = LinkedHashSet<MetricKey>(10)
    out.add(MetricKey(target, Metric.Cpu))
    out.add(MetricKey(target, Metric.MemoryUsed))
    out.add(MetricKey(target, Metric.MemoryTotal))
    out.add(MetricKey(target, Metric.CpuWait))
    out.add(MetricKey(target, Metric.NetIn))
    out.add(MetricKey(target, Metric.NetOut))
    if (compared) out.addAll(metricKeysFor(target, selected))
    return out.toList()
}

/** Resolves a [FleetMetric] band from raw [bands], preserving gaps and never fabricating zero. */
internal fun resolveFleetBand(
    bands: Map<MetricKey, MetricBand>,
    target: MetricTarget,
    metric: FleetMetric,
    fallbackMemoryTotal: Double? = null,
): MetricBand = when (metric) {
    FleetMetric.Cpu -> bands[MetricKey(target, Metric.Cpu)] ?: MetricBand.Empty
    FleetMetric.Memory -> combineRatioBand(
        used = bands[MetricKey(target, Metric.MemoryUsed)],
        total = bands[MetricKey(target, Metric.MemoryTotal)],
        fallbackTotal = fallbackMemoryTotal,
    )
    FleetMetric.Disk -> combineSumBand(
        a = bands[MetricKey(target, Metric.DiskRead)],
        b = bands[MetricKey(target, Metric.DiskWrite)],
    )
    FleetMetric.Network -> combineSumBand(
        a = bands[MetricKey(target, Metric.NetIn)],
        b = bands[MetricKey(target, Metric.NetOut)],
    )
    FleetMetric.IoPressure -> bands[MetricKey(target, Metric.PressureIoSome)] ?: MetricBand.Empty
    FleetMetric.CpuPressure -> bands[MetricKey(target, Metric.PressureCpuSome)] ?: MetricBand.Empty
}

/**
 * Adds two bands point-by-point (`read + write` or `in + out`).
 * Explicit gaps (`NaN`) stay `NaN`. If only one band has samples at all, that band is returned.
 */
internal fun combineSumBand(a: MetricBand?, b: MetricBand?): MetricBand {
    val hasA = a != null && a.size > 0
    val hasB = b != null && b.size > 0
    if (!hasA && !hasB) return MetricBand.Empty
    if (!hasA) return b!!
    if (!hasB) return a!!
    val ba = a!!
    val bb = b!!

    if (ba.size == bb.size && ba.times.contentEquals(bb.times)) {
        val n = ba.size
        val avg = DoubleArray(n)
        val hasMin = ba.min != null && bb.min != null
        val hasMax = ba.max != null && bb.max != null
        val lo = if (hasMin) DoubleArray(n) else null
        val hi = if (hasMax) DoubleArray(n) else null
        for (i in 0 until n) {
            val va = ba.avg[i]
            val vb = bb.avg[i]
            avg[i] = if (va.isFinite() && vb.isFinite()) va + vb else Double.NaN
            if (lo != null) {
                val la = ba.min!![i]; val lb = bb.min!![i]
                lo[i] = if (la.isFinite() && lb.isFinite()) la + lb else Double.NaN
            }
            if (hi != null) {
                val ha = ba.max!![i]; val hb = bb.max!![i]
                hi[i] = if (ha.isFinite() && hb.isFinite()) ha + hb else Double.NaN
            }
        }
        return MetricBand(ba.times.copyOf(), avg, lo, hi, ba.stretches)
    }

    val times = ArrayList<Double>(maxOf(ba.size, bb.size))
    val avgs = ArrayList<Double>(maxOf(ba.size, bb.size))
    var ia = 0
    var ib = 0
    while (ia < ba.size && ib < bb.size) {
        val ta = ba.times[ia]
        val tb = bb.times[ib]
        when {
            abs(ta - tb) <= 0.5 -> {
                val va = ba.avg[ia]; val vb = bb.avg[ib]
                times.add(ta)
                avgs.add(if (va.isFinite() && vb.isFinite()) va + vb else Double.NaN)
                ia++; ib++
            }
            ta < tb -> { times.add(ta); avgs.add(Double.NaN); ia++ }
            else -> { times.add(tb); avgs.add(Double.NaN); ib++ }
        }
    }
    while (ia < ba.size) { times.add(ba.times[ia]); avgs.add(Double.NaN); ia++ }
    while (ib < bb.size) { times.add(bb.times[ib]); avgs.add(Double.NaN); ib++ }
    return MetricBand(times.toDoubleArray(), avgs.toDoubleArray(), stretches = ba.stretches)
}

/**
 * Computes `used / total` point-by-point. Non-finite values or non-positive totals yield `NaN`, never zero.
 */
internal fun combineRatioBand(
    used: MetricBand?,
    total: MetricBand?,
    fallbackTotal: Double? = null,
): MetricBand {
    if (used == null || used.size == 0) return MetricBand.Empty
    val safeFallback = fallbackTotal?.takeIf { it.isFinite() && it > 0.0 }
    val hasTotal = total != null && total.size > 0
    if (!hasTotal && safeFallback == null) return MetricBand.Empty

    val n = used.size
    val avg = DoubleArray(n)
    val lo = if (used.min != null) DoubleArray(n) else null
    val hi = if (used.max != null) DoubleArray(n) else null
    val aligned = hasTotal && total!!.size == n && total.times.contentEquals(used.times)

    var ti = 0
    for (i in 0 until n) {
        val u = used.avg[i]
        val denom = when {
            aligned -> total!!.avg[i].takeIf { it.isFinite() && it > 0.0 } ?: safeFallback
            hasTotal -> {
                val ut = used.times[i]
                while (ti + 1 < total!!.size && abs(total.times[ti + 1] - ut) <= abs(total.times[ti] - ut)) ti++
                val match = if (abs(total.times[ti] - ut) <= 60.0) total.avg[ti] else Double.NaN
                match.takeIf { it.isFinite() && it > 0.0 } ?: safeFallback
            }
            else -> safeFallback
        }
        if (u.isFinite() && denom != null) {
            avg[i] = (u / denom).coerceAtLeast(0.0)
            if (lo != null) {
                val lv = used.min!![i]
                lo[i] = if (lv.isFinite()) (lv / denom).coerceAtLeast(0.0) else Double.NaN
            }
            if (hi != null) {
                val hv = used.max!![i]
                hi[i] = if (hv.isFinite()) (hv / denom).coerceAtLeast(0.0) else Double.NaN
            }
        } else {
            avg[i] = Double.NaN
            if (lo != null) lo[i] = Double.NaN
            if (hi != null) hi[i] = Double.NaN
        }
    }
    return MetricBand(used.times.copyOf(), avg, lo, hi, used.stretches)
}

/** Adds [target] into the lowest free colour slot in `0 until max`, preserving existing slots. */
internal fun addComparisonSlot(
    current: Map<FleetTarget, Int>,
    target: FleetTarget,
    max: Int = MAX_COMPARISON_TARGETS,
): Map<FleetTarget, Int> {
    if (target in current || current.size >= max) return current
    val used = current.values.toSet()
    val slot = (0 until max).firstOrNull { it !in used } ?: return current
    return LinkedHashMap(current).apply { put(target, slot) }
}

/** Removes [target] without changing any other target's colour slot. */
internal fun removeComparisonSlot(
    current: Map<FleetTarget, Int>,
    target: FleetTarget,
): Map<FleetTarget, Int> {
    if (target !in current) return current
    return LinkedHashMap(current).apply { remove(target) }
}

/** Pure deterministic ranking of guests for one metric over `[from, to]`. Missing averages sort last. */
internal fun rankGuests(
    guests: List<Guest>,
    bands: Map<MetricKey, MetricBand>,
    metric: FleetMetric,
    from: Double,
    to: Double,
    showCluster: Boolean,
): List<RankedGuestRow> = guests.map { guest ->
    val fallbackMem = guest.metrics?.memoryLimitBytes?.takeIf { it > 0L }?.toDouble()
    val band = resolveFleetBand(bands, MetricTarget.Guest(guest.resource), metric, fallbackMem)
    val avg = computeBandStats(band, from, to).avg
    RankedGuestRow(
        guest = guest,
        displayName = guestDisplayName(guest, showCluster),
        band = band,
        average = avg,
    )
}.sortedWith(rankedGuestOrder)

/** Top [limit] guests for one metric over `[from, to]`. Guests without readings are excluded, never zero. */
internal fun topBusiestGuests(
    guests: List<Guest>,
    bands: Map<MetricKey, MetricBand>,
    metric: FleetMetric,
    from: Double,
    to: Double,
    showCluster: Boolean,
    limit: Int = BUSIEST_TOP_COUNT,
): List<BusiestEntry> = rankGuests(guests, bands, metric, from, to, showCluster)
    .asSequence()
    .filter { it.average != null && it.average.isFinite() }
    .take(limit)
    .map { BusiestEntry(it.guest, it.displayName, it.average!!) }
    .toList()

/**
 * Pure number-crunching function meant to run on `Dispatchers.Default`.
 * Builds the entire [FleetSnapshot] from raw bands and current view parameters.
 */
internal fun buildFleetSnapshot(
    runningGuests: List<Guest>,
    nodes: List<FleetNodeInfo>,
    bands: Map<MetricKey, MetricBand>,
    metric: FleetMetric,
    from: Double,
    to: Double,
    query: String,
    nodeFilter: String?,
    showAll: Boolean,
    comparisonSlots: Map<FleetTarget, Int>,
    showCluster: Boolean,
    busiestGuestsPool: List<Guest>,
    busiestPartial: Boolean,
    answerNote: String?,
): FleetSnapshot {
    val filtered = runningGuests.filter { matchesGuestFilter(it, query, nodeFilter) }
    val rankedFiltered = rankGuests(filtered, bands, metric, from, to, showCluster)
    val visible = if (showAll) rankedFiltered else rankedFiltered.take(DEFAULT_VISIBLE_ROWS)
    val top = computeHeatmapTop(metric, visible, from, to)

    val guestByResource = runningGuests.associateBy { it.resource }
    val nodeByTarget = nodes.associateBy { it.target }
    val comparison = comparisonSlots.entries.map { (target, slot) ->
        when (target) {
            is FleetTarget.GuestTarget -> {
                val guest = guestByResource[target.resource]
                val label = guest?.let { guestDisplayName(it, showCluster) }
                    ?: fallbackGuestLabel(target.resource, showCluster)
                val fallbackMem = guest?.metrics?.memoryLimitBytes?.takeIf { it > 0L }?.toDouble()
                ComparisonItem(
                    target = target,
                    label = label,
                    slot = slot,
                    band = resolveFleetBand(bands, target.metricTarget, metric, fallbackMem),
                )
            }
            is FleetTarget.NodeTarget -> {
                val info = nodeByTarget[target]
                val label = info?.displayName(showCluster)
                    ?: if (showCluster && target.scope.isNotBlank()) "${target.name} · ${target.scope}" else target.name
                val fallbackMem = info?.maxMemoryBytes?.takeIf { it > 0L }?.toDouble()
                ComparisonItem(
                    target = target,
                    label = label,
                    slot = slot,
                    band = resolveFleetBand(bands, target.metricTarget, metric, fallbackMem),
                )
            }
        }
    }

    val nodeRows = nodes.map { info ->
        val mt = info.target.metricTarget
        val totalBand = bands[MetricKey(mt, Metric.MemoryTotal)]
        val totalLatest = totalBand?.let { computeBandStats(it, from, to).latest }
            ?: info.maxMemoryBytes?.takeIf { it > 0L }?.toDouble()
        NodeSmallMultiples(
            node = info,
            displayName = info.displayName(showCluster),
            cpu = bands[MetricKey(mt, Metric.Cpu)] ?: MetricBand.Empty,
            memory = resolveFleetBand(bands, mt, FleetMetric.Memory, totalLatest),
            memoryTotalBytes = totalLatest,
            ioWait = bands[MetricKey(mt, Metric.CpuWait)] ?: MetricBand.Empty,
            netIn = bands[MetricKey(mt, Metric.NetIn)] ?: MetricBand.Empty,
            netOut = bands[MetricKey(mt, Metric.NetOut)] ?: MetricBand.Empty,
        )
    }

    return FleetSnapshot(
        runningTotal = runningGuests.size,
        filteredGuests = rankedFiltered,
        visibleGuests = visible,
        heatmapTop = top,
        comparison = comparison,
        busiestCpu = topBusiestGuests(busiestGuestsPool, bands, FleetMetric.Cpu, from, to, showCluster),
        busiestMemory = topBusiestGuests(busiestGuestsPool, bands, FleetMetric.Memory, from, to, showCluster),
        busiestDisk = topBusiestGuests(busiestGuestsPool, bands, FleetMetric.Disk, from, to, showCluster),
        busiestNetwork = topBusiestGuests(busiestGuestsPool, bands, FleetMetric.Network, from, to, showCluster),
        busiestSampleCount = busiestGuestsPool.size,
        busiestPartial = busiestPartial,
        nodes = nodeRows,
        answerNote = answerNote,
    )
}

internal fun computeHeatmapTop(
    metric: FleetMetric,
    rows: List<RankedGuestRow>,
    from: Double,
    to: Double,
): Double = when (metric) {
    FleetMetric.Cpu, FleetMetric.Memory -> 1.0
    FleetMetric.IoPressure, FleetMetric.CpuPressure -> 100.0
    FleetMetric.Disk, FleetMetric.Network -> {
        var peak = 0.0
        for (row in rows) {
            val max = computeBandStats(row.band, from, to).max
            if (max != null && max.isFinite() && max > peak) peak = max
        }
        roundRateTop(peak)
    }
}

private fun roundRateTop(peak: Double): Double {
    if (!peak.isFinite() || peak <= 1024.0) return 1024.0
    var unit = 1.0
    while (peak / unit >= 1024.0 && unit < 1.125e15) unit *= 1024.0
    val scaled = peak / unit
    val steps = doubleArrayOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1024.0)
    val chosen = steps.firstOrNull { it >= scaled } ?: 1024.0
    return chosen * unit
}

private fun fallbackGuestLabel(resource: ResourceId, showCluster: Boolean): String {
    val base = "${resource.kind} ${resource.vmid}"
    return if (showCluster && resource.scope.isNotBlank()) "$base · ${resource.scope}" else base
}

internal val guestIdentityOrder: Comparator<Guest> = compareBy(
    { it.name.lowercase(Locale.ROOT) },
    { it.scope.lowercase(Locale.ROOT) },
    { it.kind },
    { it.id },
)

internal val rankedGuestOrder: Comparator<RankedGuestRow> = Comparator { a, b ->
    val av = a.average
    val bv = b.average
    when {
        av == null && bv == null -> guestIdentityOrder.compare(a.guest, b.guest)
        av == null -> 1
        bv == null -> -1
        else -> {
            val cmp = bv.compareTo(av)
            if (cmp != 0) cmp else guestIdentityOrder.compare(a.guest, b.guest)
        }
    }
}
