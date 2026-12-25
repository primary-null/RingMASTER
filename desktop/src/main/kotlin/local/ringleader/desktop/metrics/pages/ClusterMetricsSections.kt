@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import local.ringleader.core.FleetRemote
import local.ringleader.core.Overview
import local.ringleader.core.PdmBackupStatus
import local.ringleader.core.PdmCephCluster
import local.ringleader.core.PdmOverviewState
import local.ringleader.core.PdmOverviewWatch
import local.ringleader.core.PdmPart
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.AttentionTag
import local.ringleader.desktop.HealthyTag
import local.ringleader.desktop.NeutralTag
import local.ringleader.desktop.SectionLabel
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechPanel
import local.ringleader.desktop.identity
import local.ringleader.desktop.metrics.ChartSeries
import local.ringleader.desktop.metrics.HeatRow
import local.ringleader.desktop.metrics.MetricChart
import local.ringleader.desktop.metrics.MetricHeatmap
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.metrics.SeriesPalette
import local.ringleader.desktop.metrics.formatMetric

/** More lines than this in one chart cannot be told apart. */
private const val CLUSTER_LINES = 8

/** What Datacenter Manager says about its clusters besides the charts. It is read while the page is open. */
@Composable internal fun rememberClusterReads(watch: PdmOverviewWatch?): PdmOverviewState {
    val none = remember { PdmOverviewState() }
    if (watch == null) return none
    DisposableEffect(watch) {
        val owner = Any()
        watch.show(owner)
        onDispose { watch.hide(owner) }
    }
    val state by watch.state.collectAsState()
    return state
}

/** All clusters, or one of them. */
@Composable internal fun ClusterPicker(clusters: List<FleetRemote>, chosen: String?, onChoose: (String?) -> Unit) {
    if (clusters.size < 2) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterPill("All clusters", chosen == null, "Show every cluster") { onChoose(null) }
        clusters.forEachIndexed { index, cluster ->
            val name = shownName(cluster.scope, index, "Cluster")
            FilterPill(if (cluster.stale) "$name, silent" else name, chosen == cluster.scope, "Show only $name") { onChoose(cluster.scope) }
        }
    }
}

/** Names are the person's own; while they are hidden the clusters are counted instead. */
private fun shownName(name: String, index: Int, kind: String) = if (Appearance.showcase) "$kind ${index + 1}" else name

/** The figures, every node by time, and the clusters against each other. */
@Composable internal fun ClusterOverviewSection(
    overview: Overview, clusters: List<FleetRemote>, servers: List<FleetRemote>, nodes: List<NodeSmallMultiples>, memory: Boolean,
    view: MetricTimeView, slots: Map<FleetTarget, Int>, pageWidth: Dp, onToggleCompare: (FleetTarget) -> Unit,
) {
    val hidden = Appearance.showcase
    val figures = remember(overview, clusters, servers, hidden) { clusterFigures(overview, clusters, servers, hidden) }
    SectionFigures(figures)
    val byId = remember(nodes) { nodes.associateBy { it.node.target.stableId } }
    val rows = remember(nodes, slots, memory, hidden) {
        nodes.mapIndexed { index, row ->
            HeatRow(row.node.target.stableId, if (hidden) "Node ${index + 1}" else row.displayName, if (memory) row.memory else row.cpu,
                slots[row.node.target]?.let { SeriesPalette.color(it) })
        }.filter { it.band.hasValue() }
    }
    val what = if (memory) "Memory" else "CPU"
    if (rows.isNotEmpty()) {
        MetricHeatmap("$what by node", rows, MetricUnit.Fraction, view, top = 1.0, note = "grouped by cluster", hint = "Click a row to compare.") { id ->
            byId[id]?.let { onToggleCompare(it.node.target) }
        }
    }
    if (clusters.size < 2) return
    val from = view.from
    val to = view.to
    val lines = remember(nodes, clusters, from, to, hidden) {
        listOf(false, true).map { ofMemory ->
            clusters.take(CLUSTER_LINES).mapIndexed { index, cluster ->
                ChartSeries(cluster.scope, shownName(cluster.scope, index, "Cluster"), SeriesPalette.color(index),
                    clusterLine(cluster, nodes, ofMemory, from, to))
            }.filter { it.band.hasValue() }
        }
    }
    val more = if (clusters.size > CLUSTER_LINES) "the first $CLUSTER_LINES of ${clusters.size}" else null
    val charts = listOf<@Composable (Modifier) -> Unit>(
        { MetricChart("CPU by cluster", lines[0], MetricUnit.Fraction, view, modifier = it, note = more ?: "% of all its cores", ceiling = 1.0) },
        { MetricChart("Memory by cluster", lines[1], MetricUnit.Fraction, view, modifier = it, note = more ?: "% of all its memory", ceiling = 1.0) },
    )
    Tiles(charts, if (pageWidth >= 900.dp) 2 else 1)
}

/** Backup servers, the fullest storage, Ceph, and how fresh it all is. A part this sign-in may not see is only a sentence. */
@Composable internal fun ClusterDetailsSection(
    clusters: List<FleetRemote>, servers: List<FleetRemote>, reads: PdmOverviewState, pageWidth: Dp, chosen: String?, now: Instant,
) {
    val storage = remember(clusters) { fullestStorage(clusters) }
    val ceph = reads.ceph.value.orEmpty().filter { chosen == null || chosen in it.scopes }
    val cards = buildList<@Composable (Modifier) -> Unit> {
        if (storage.isNotEmpty()) add { SpaceCard("Fullest storage", storage, it) }
        if (chosen == null) servers.forEachIndexed { index, server ->
            add { BackupCard(server, shownName(server.scope, index, "Backup server"), reads.backups[server.scope], it) }
        }
        ceph.forEachIndexed { index, one -> add { CephCard(one, shownName(one.name, index, "Ceph"), it) } }
        add { FreshCard(freshness(clusters + if (chosen == null) servers else emptyList(), reads, now), it) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel("Storage, backups and health")
        reads.ceph.note?.let { SectionText("Ceph: $it") }
        Tiles(cards, when { pageWidth >= 1140.dp -> 3; pageWidth >= 720.dp -> 2; else -> 1 })
    }
}

@Composable private fun Tiles(cards: List<@Composable (Modifier) -> Unit>, columns: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cards.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { it(Modifier.weight(1f)) }
                repeat(columns - row.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable private fun Card(title: String, modifier: Modifier, own: Boolean = false, tag: (@Composable () -> Unit)? = null, body: @Composable () -> Unit) =
    TechPanel(modifier, padding = 10.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, if (own) Modifier.weight(1f, fill = false).identity() else Modifier, fontSize = 13.sp, lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold, color = Tech.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                tag?.invoke()
            }
            body()
        }
    }

/** A name, how full it is, and what that means in bytes. */
@Composable private fun Fill(name: String, where: String?, used: Double, total: Double) {
    val fraction = (used / total).coerceIn(0.0, 1.0)
    val full = fraction >= NEARLY_FULL
    val said = "${formatMetric(used, MetricUnit.Bytes)} of ${formatMetric(total, MetricUnit.Bytes)}"
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (where == null) name else "$name · $where", Modifier.weight(1f).identity(), fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$said, ${formatMetric(fraction, MetricUnit.Fraction)}", fontSize = 11.sp, lineHeight = 15.sp, fontFamily = Tech.Mono,
                color = if (full) Tech.Caution else Tech.Muted, maxLines = 1)
        }
        Box(Modifier.fillMaxWidth().height(4.dp).background(Tech.Edge)) {
            Box(Modifier.fillMaxWidth(fraction.toFloat()).fillMaxHeight().background(if (full) Tech.Caution else SeriesPalette.color(1)))
        }
    }
}

@Composable private fun SpaceCard(title: String, spaces: List<FilledSpace>, modifier: Modifier) = Card(title, modifier) {
    spaces.take(FULLEST_SHOWN).forEach { Fill(it.name, it.where, it.used, it.total) }
    if (spaces.size > FULLEST_SHOWN) SectionText("The fullest $FULLEST_SHOWN of ${spaces.size}.")
}

@Composable private fun Fact(label: String, value: String?) {
    if (value == null) return
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Muted)
        Text(value, fontSize = 11.sp, lineHeight = 15.sp, fontFamily = Tech.Mono, color = Tech.Ink)
    }
}

private fun ofTotal(used: Double?, total: Double?): String? = used?.let {
    formatMetric(it, MetricUnit.Bytes) + (total?.takeIf { size -> size > 0 }?.let { size -> " of ${formatMetric(size, MetricUnit.Bytes)}" } ?: "")
}

/** Its live numbers when it answers; what the list says of it otherwise. */
@Composable private fun BackupCard(server: FleetRemote, name: String, part: PdmPart<PdmBackupStatus>?, modifier: Modifier) {
    val live = part?.value
    val host = server.resources.host
    Card(name, modifier, own = true, tag = { if (server.stale) AttentionTag("Silent") else HealthyTag("Backup server") }) {
        Fact("CPU", (live?.cpu ?: host?.cpu)?.let { formatMetric(it, MetricUnit.Fraction) })
        Fact("Waiting on disks", live?.wait?.let { formatMetric(it, MetricUnit.Fraction) })
        Fact("Load, 1, 5 and 15 min", live?.load?.takeIf { it.isNotEmpty() }?.joinToString("  ") { formatMetric(it, MetricUnit.Load) })
        Fact("Memory", ofTotal(live?.memory ?: host?.memory, live?.memoryTotal ?: host?.memoryTotal))
        Fact("Swap", ofTotal(live?.swap, live?.swapTotal).takeIf { (live?.swapTotal ?: 0.0) > 0 })
        Fact("System disk", ofTotal(live?.disk, live?.diskTotal))
        Fact("Running for", live?.uptime?.let(::ageText))
        server.resources.stores.forEach { store ->
            val used = store.used
            val total = store.total
            if (used != null && total != null) Fill(store.name, null, used, total)
            else SectionText(if (Appearance.showcase) "One store has no numbers." else "${store.name}: ${store.problem ?: "no numbers"}",
                failed = store.problem != null)
            store.maintenance?.let { SectionText("In maintenance: $it") }
        }
        part?.note?.let { SectionText(it, failed = !part.hidden) }
    }
}

@Composable private fun CephCard(ceph: PdmCephCluster, name: String, modifier: Modifier) = Card(name, modifier, own = true, tag = {
    when (ceph.health) {
        "HEALTH_OK" -> HealthyTag("Ceph healthy")
        null -> NeutralTag("Ceph, not known")
        "HEALTH_ERR" -> AttentionTag("Ceph error")
        else -> AttentionTag("Ceph warning")
    }
}) {
    val used = ceph.used
    val total = ceph.total
    if (used != null && total != null) Fill("Space", null, used, total)
    Fact("Disks up", ceph.osds?.let { "${ceph.osdsUp ?: "?"} of $it" })
    Fact("Monitors in agreement", ceph.monitors?.let { "${ceph.monitorsInQuorum ?: "?"} of $it" })
    ceph.problems.forEach { problem -> SectionText(problem.summary.ifEmpty { problem.code } + if (problem.muted) " (muted)" else "", failed = !problem.muted) }
}

@Composable private fun FreshCard(rows: List<Freshness>, modifier: Modifier) = Card("How fresh each one is", modifier) {
    rows.forEachIndexed { index, row ->
        val name = shownName(row.scope, index, if (row.backup) "Backup server" else "Cluster")
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "$name, ${row.text}" }) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, Modifier.weight(1f), fontSize = 11.sp, lineHeight = 15.sp, color = Tech.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(row.text, fontSize = 11.sp, lineHeight = 15.sp, fontFamily = Tech.Mono, color = if (row.late) Tech.Caution else Tech.Muted)
            }
            if (!Appearance.showcase) row.problem?.let { SectionText(it, failed = true) }
        }
    }
    SectionText("Datacenter Manager collects from each one every 10 minutes unless its owner chose otherwise.")
}
