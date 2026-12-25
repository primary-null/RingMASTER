package local.ringleader.desktop.metrics.pages

import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.floor
import local.ringleader.core.FleetRemote
import local.ringleader.core.Overview
import local.ringleader.core.PdmOverviewState
import local.ringleader.core.PdmStorage
import local.ringleader.core.PdmStore
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.metrics.formatMetric

/** From here on a storage counts as nearly full. */
internal const val NEARLY_FULL = 0.85
/** Datacenter Manager collects every 10 minutes unless its owner chose otherwise; twice that is late. */
private const val COLLECTION_LATE_SECONDS = 1_200.0
/** A storage list longer than this is cut to the fullest. */
internal const val FULLEST_SHOWN = 8
private const val CLUSTER_POINTS = 600
private const val CLUSTER_STEP = 60.0

private val byName = compareBy<FleetRemote> { it.scope.lowercase(Locale.ROOT) }

/** The Proxmox VE clusters behind one Datacenter Manager, by name. Empty on a direct connection. */
internal fun clustersOf(overview: Overview?): List<FleetRemote> = overview?.remotes.orEmpty().filter { it.product == "pve" }.sortedWith(byName)

internal fun backupServersOf(overview: Overview?): List<FleetRemote> = overview?.remotes.orEmpty().filter { it.product == "pbs" }.sortedWith(byName)

/** One storage with a known size. [where] is its cluster and, when it belongs to one node, that node. */
internal data class FilledSpace(val name: String, val where: String, val used: Double, val total: Double) {
    val fraction get() = (used / total).coerceAtLeast(0.0)
    val id get() = "$where/$name"
}

/** Every storage once: a shared one is listed by the server for each node that has it. The fullest first. */
internal fun fullestStorage(clusters: List<FleetRemote>): List<FilledSpace> = clusters.flatMap { cluster ->
    cluster.resources.storage.distinctBy { if (it.shared) "" to it.id else it.node to it.id }.mapNotNull { it.space(cluster.scope) }
}.sortedWith(fullestFirst)

private fun PdmStorage.space(cluster: String): FilledSpace? {
    val size = total ?: return null
    return FilledSpace(id, if (shared) "$cluster, shared" else "$cluster, $node", used ?: return null, size)
}

internal fun fullestStores(servers: List<FleetRemote>): List<FilledSpace> = servers.flatMap { server ->
    server.resources.stores.mapNotNull { it.space(server.scope) }
}.sortedWith(fullestFirst)

private fun PdmStore.space(server: String): FilledSpace? = total?.let { size -> used?.let { FilledSpace(name, server, it, size) } }

private val fullestFirst = compareByDescending<FilledSpace> { it.fraction }.thenBy { it.id }

/** The figures over the page. They describe [clusters] as they were last read, never a guess for one that is silent. */
internal fun clusterFigures(overview: Overview, clusters: List<FleetRemote>, servers: List<FleetRemote>, hidden: Boolean = false): List<SectionFigure> {
    val scopes = clusters.mapTo(HashSet()) { it.scope }
    val silent = clusters.filter { it.stale }
    val nodes = clusters.sumOf { it.nodes.size }
    val online = clusters.filter { !it.stale }.sumOf { c -> c.resources.nodes.count { it.status.equals("online", ignoreCase = true) } }
    val guests = overview.guests.filter { it.scope in scopes && !it.template }
    fun space(label: String, space: FilledSpace?) = space?.let {
        SectionFigure(label, formatMetric(it.fraction, MetricUnit.Fraction), if (hidden) "nearest to its limit" else "${it.where}: ${it.name}",
            if (it.fraction >= NEARLY_FULL) MetricTone.Attention else MetricTone.Neutral)
    }
    return listOfNotNull(
        SectionFigure("Clusters answering", "${clusters.size - silent.size} of ${clusters.size}",
            when { silent.isEmpty() -> "all of them"; silent.size == 1 && !hidden -> "${silent[0].scope} is silent"; else -> "${silent.size} silent" },
            if (silent.isEmpty()) MetricTone.Neutral else MetricTone.Attention),
        SectionFigure("Nodes online", "$online of $nodes", if (silent.isEmpty()) "" else "silent clusters not counted"),
        SectionFigure("Guests running", "${guests.count { it.status.equals("running", ignoreCase = true) }}", "of ${guests.size}"),
        space("Fullest storage", fullestStorage(clusters).firstOrNull()),
        space("Fullest backup store", fullestStores(servers).firstOrNull()),
    )
}

/** One cluster or backup server and when Datacenter Manager last heard from it. */
internal data class Freshness(val scope: String, val backup: Boolean, val text: String, val problem: String?, val late: Boolean)

internal fun freshness(remotes: List<FleetRemote>, state: PdmOverviewState, now: Instant): List<Freshness> = remotes.map { remote ->
    val collected = state.collection.value?.get(remote.scope)
    val last = collected?.last
    val age = last?.let { (now.toEpochMilli() / 1000.0 - it).coerceAtLeast(0.0) }
    Freshness(
        remote.scope, remote.product == "pbs",
        when {
            age != null -> "Collected ${ageText(age)} ago"
            collected != null -> "Never collected"
            else -> "Not known"
        },
        remote.error ?: collected?.error,
        late = remote.stale || (age != null && age > COLLECTION_LATE_SECONDS) || (collected != null && last == null),
    )
}

internal fun ageText(seconds: Double): String {
    val time = Duration.ofSeconds(seconds.toLong())
    return when {
        seconds < 60 -> "less than a minute"
        seconds < 3_600 -> "${time.toMinutes()} min"
        seconds < 86_400 -> "${time.toHours()} h ${time.toMinutes() % 60} min"
        else -> "${time.toDays()} d ${time.toHours() % 24} h"
    }
}

/** One node's line and how much it weighs in its cluster: its threads for CPU, its memory for memory. */
internal class WeightedBand(val band: MetricBand, val weight: Double)

/**
 * The share of a whole cluster in use: each node's share by its size. Nodes are read at slightly different moments, so time is
 * cut into equal steps first. A step in which a node said nothing is made from the others; one in which none did is a gap.
 */
internal fun clusterBand(nodes: List<WeightedBand>, from: Double, to: Double): MetricBand {
    val known = nodes.filter { it.weight > 0 && it.weight.isFinite() && it.band.size > 0 }
    if (known.isEmpty() || !(to > from)) return MetricBand.Empty
    val coarsest = known.maxOf { node -> node.band.stretches.maxOfOrNull { it.step } ?: 0.0 }
    val step = maxOf(CLUSTER_STEP, (to - from) / CLUSTER_POINTS, coarsest)
    val first = floor(from / step)
    val count = (floor(to / step) - first).toInt() + 1
    val sum = DoubleArray(count)
    val weight = DoubleArray(count)
    for (node in known) {
        val own = DoubleArray(count)
        val seen = IntArray(count)
        for (i in 0 until node.band.size) {
            val value = node.band.avg[i]
            val at = (floor(node.band.times[i] / step) - first).toInt()
            if (value.isFinite() && at in 0 until count) { own[at] += value; seen[at]++ }
        }
        for (i in 0 until count) if (seen[i] > 0) { sum[i] += own[i] / seen[i] * node.weight; weight[i] += node.weight }
    }
    if (weight.all { it == 0.0 }) return MetricBand.Empty
    return MetricBand(DoubleArray(count) { (first + it) * step + step / 2 }, DoubleArray(count) { if (weight[it] > 0) sum[it] / weight[it] else Double.NaN },
        stretches = listOf(MetricStretch(from, to, step, MetricSource.ServerHistory)))
}

/** The line of one cluster for CPU or memory, from its nodes' lines. */
internal fun clusterLine(cluster: FleetRemote, nodes: List<NodeSmallMultiples>, memory: Boolean, from: Double, to: Double): MetricBand {
    val sizes = cluster.resources.nodes.associateBy { it.name }
    return clusterBand(nodes.filter { it.node.scope == cluster.scope }.map { row ->
        val size = sizes[row.node.name]
        // Without its size a node counts as one like the others.
        if (memory) WeightedBand(row.memory, row.memoryTotalBytes ?: size?.memoryTotal ?: 1.0) else WeightedBand(row.cpu, size?.cores ?: 1.0)
    }, from, to)
}
