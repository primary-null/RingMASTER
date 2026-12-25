@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import local.ringleader.core.Guest
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PdmOverviewState
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechBusy
import local.ringleader.desktop.TechPanel
import local.ringleader.desktop.identity
import local.ringleader.desktop.metrics.MetricToolbar
import local.ringleader.desktop.visibleScrollbarStyle

/**
 * Fleet-wide Metrics page: time range toolbar, metric selector, saved sets, guest-by-time heat map,
 * multi-target comparison chart, top-5 busiest guest tables, and node small multiples.
 */
@Composable
internal fun FleetMetricsPage(
    state: WorkspaceState,
    workspace: Workspace,
    metrics: MetricData = workspace.metrics,
    onOpenGuest: (Guest) -> Unit,
    onOpenNode: (String) -> Unit,
) {
    val setStore = remember { FleetSetStore() }
    FleetMetricsPageContent(
        state = state,
        inView = { workspace.inView },
        metrics = metrics,
        setStore = setStore,
        onOpenGuest = onOpenGuest,
        onOpenNode = onOpenNode,
        clusterReads = rememberClusterReads(workspace.datacenter.takeIf { state.kind == PDM_KIND }),
    )
}

/** Testable inner composable allowing a temp [FleetSetStore] and deterministic [clockMs]. */
@Composable
internal fun FleetMetricsPageContent(
    state: WorkspaceState,
    inView: () -> Boolean,
    metrics: MetricData,
    setStore: FleetSetStore,
    onOpenGuest: (Guest) -> Unit,
    onOpenNode: (String) -> Unit,
    clockMs: () -> Long = { System.currentTimeMillis() },
    initialHolder: FleetMetricsState? = null,
    clusterReads: PdmOverviewState = PdmOverviewState(),
) {
    val scope = rememberCoroutineScope()
    val holder = initialHolder ?: remember(metrics) {
        FleetMetricsState(
            scope = scope,
            metrics = metrics,
            inView = inView,
            clockMs = clockMs,
        )
    }

    DisposableEffect(holder) {
        holder.setPageVisible(true)
        onDispose { holder.setPageVisible(false) }
    }
    LaunchedEffect(holder, state, inView()) {
        holder.updateWorkspace(state)
    }
    LaunchedEffect(holder, holder.timeView.from, holder.timeView.to) {
        holder.onWindowChanged()
    }

    val overview = state.overview
    if (!state.connected || overview == null) {
        TechPanel(Modifier.fillMaxWidth(), padding = 14.dp) {
            if (state.loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TechBusy()
                    Text("Loading fleet metrics…", fontSize = 12.sp, color = Tech.Muted)
                }
            } else {
                Text(
                    "Connect to a Proxmox server to see fleet metrics.",
                    fontSize = 12.sp,
                    color = Tech.Muted,
                )
            }
        }
        return
    }

    val connectionKey = state.address.trim()
    val savedSets = if (connectionKey.isNotEmpty()) setStore.list(connectionKey) else emptyList()
    var saveDialogOpen by remember { mutableStateOf(false) }
    var manageDialogOpen by remember { mutableStateOf(false) }
    var comparePickerOpen by remember { mutableStateOf(false) }

    val allClusters = remember(overview) { clustersOf(overview) }
    val shownClusters = remember(allClusters, holder.clusterScope) { allClusters.filter { holder.clusterScope == null || it.scope == holder.clusterScope } }
    val backupServers = remember(overview) { backupServersOf(overview) }

    val scroll = rememberScrollState()
    val snapshot = holder.snapshot
    val notes = remember(holder.feedState.note, snapshot.answerNote, state.stale, overview.indexStale, overview.indexError) {
        buildList {
            if (state.stale || overview.indexStale) {
                add("Inventory is stale. Showing the last recorded guests and nodes.")
            }
            overview.indexError?.takeIf { it.isNotBlank() }?.let(::add)
            holder.feedState.note?.takeIf { it.isNotBlank() }?.let(::add)
            snapshot.answerNote?.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val pageWidth = maxWidth
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(end = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top bar: shared time-range toolbar + saved sets controls.
            MetricToolbar(
                view = holder.timeView,
                liveLabel = liveLabelFor(holder.feedState.mode),
                trailing = {
                    FleetSavedSetsBar(
                        sets = savedSets,
                        activeSetId = holder.activeSetId,
                        canSave = connectionKey.isNotEmpty() && setStore.blocked == null,
                        onOpen = { holder.applySavedSet(it) },
                        onRequestSave = { saveDialogOpen = true },
                        onRequestManage = { manageDialogOpen = true },
                    )
                },
            )

            if (holder.isPdm) ClusterPicker(allClusters, holder.clusterScope, holder::chooseCluster)

            // Metric selector row + subtle loading indicator (old picture stays on screen).
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                FleetMetric.entries.forEach { metric ->
                    FilterPill(
                        label = metric.label,
                        active = holder.selectedMetric == metric,
                        description = "Show ${metric.label} metrics",
                        onClick = { holder.selectMetric(metric) },
                    )
                }
                if (holder.loading) {
                    Row(
                        Modifier.padding(start = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TechBusy()
                        Text("Reading…", fontFamily = Tech.Mono, fontSize = 10.sp, color = Tech.Muted)
                    }
                }
            }

            // Plain-word notes from the feed, the answer, or inventory state.
            notes.forEach { line ->
                // On Datacenter Manager a note can name the cluster it is about.
                Text(line, if (holder.isPdm) Modifier.identity() else Modifier, fontSize = 11.sp, color = Tech.Caution)
            }
            holder.notice?.let { msg ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .border(1.dp, Tech.Edge, Tech.Control)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(msg, Modifier.weight(1f), fontSize = 11.sp, color = Tech.Muted)
                    MiniAction("Dismiss", onClick = holder::dismissNotice)
                }
            }

            if (allClusters.isNotEmpty()) {
                ClusterOverviewSection(
                    overview, shownClusters, backupServers, snapshot.nodes, holder.selectedMetric == FleetMetric.Memory,
                    holder.timeView, holder.comparisonSlots, pageWidth, holder::toggleComparison,
                )
            }

            // 1. Heat map, guests by time.
            FleetHeatmapSection(
                metric = holder.selectedMetric,
                snapshot = snapshot,
                query = holder.query,
                nodeFilter = holder.nodeFilter,
                nodeOptions = holder.nodeOptions,
                showAll = holder.showAll,
                comparisonSlots = holder.comparisonSlots,
                view = holder.timeView,
                onQuery = holder::updateQuery,
                onNodeFilter = holder::updateNodeFilter,
                onShowAll = holder::updateShowAll,
                onOpenGuest = onOpenGuest,
                onToggleCompare = holder::toggleComparison,
                onOpenComparePicker = { comparePickerOpen = true },
            )

            // 2. Comparison chart (up to 6 guests or nodes, sticky SeriesPalette colours).
            FleetComparisonSection(
                metric = holder.selectedMetric,
                items = snapshot.comparison,
                view = holder.timeView,
                onToggleCompare = holder::toggleComparison,
                onClear = holder::clearComparison,
                onOpenPicker = { comparePickerOpen = true },
            )

            // 3. Busiest guests: top 5 for CPU, memory, disk and network.
            FleetBusiestSection(
                snapshot = snapshot,
                view = holder.timeView,
                comparisonSlots = holder.comparisonSlots,
                pageWidth = pageWidth,
                onOpenGuest = onOpenGuest,
                onToggleCompare = holder::toggleComparison,
            )

            if (allClusters.isNotEmpty()) {
                ClusterDetailsSection(shownClusters, backupServers, clusterReads, pageWidth, holder.clusterScope, Instant.ofEpochMilli(clockMs()))
            }

            // 4. Nodes: one line per node with CPU, memory, IO wait and network small multiples.
            FleetNodesSection(
                nodes = snapshot.nodes,
                view = holder.timeView,
                comparisonSlots = holder.comparisonSlots,
                pageWidth = pageWidth,
                onOpenNode = onOpenNode.takeUnless { holder.isPdm },
                onToggleCompare = holder::toggleComparison,
            )
        }

        VerticalScrollbar(
            rememberScrollbarAdapter(scroll),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            style = visibleScrollbarStyle(),
        )
    }

    if (saveDialogOpen) {
        FleetSaveSetDialog(
            metric = holder.selectedMetric,
            targetsCount = holder.comparisonSlots.size,
            timeView = holder.timeView,
            onSave = { name ->
                val tv = holder.timeView
                val out = setStore.save(
                    connectionKey = connectionKey,
                    name = name,
                    metric = holder.selectedMetric,
                    targets = holder.comparisonTargets(),
                    preset = tv.preset,
                    customFrom = if (tv.preset == null) tv.from else null,
                    customTo = if (tv.preset == null) tv.to else null,
                )
                out.error
            },
            onDismiss = { saveDialogOpen = false },
        )
    }

    if (manageDialogOpen) {
        FleetManageSetsDialog(
            sets = savedSets,
            activeSetId = holder.activeSetId,
            onOpen = { holder.applySavedSet(it) },
            onRename = { id, newName -> setStore.rename(connectionKey, id, newName) },
            onDelete = { id -> setStore.delete(connectionKey, id) },
            onDismiss = { manageDialogOpen = false },
        )
    }

    if (comparePickerOpen) {
        FleetComparePickerDialog(
            guests = holder.runningGuests,
            nodes = holder.nodes,
            selected = holder.comparisonSlots,
            showCluster = holder.isPdm,
            onToggle = holder::toggleComparison,
            onDismiss = { comparePickerOpen = false },
        )
    }
}

internal fun liveLabelFor(mode: MetricFeedMode): String? = when (mode) {
    MetricFeedMode.Export -> "Live, 10 s"
    MetricFeedMode.Inventory -> "Live, inventory"
    MetricFeedMode.Datacenter -> "Live, 1 min"
    MetricFeedMode.Idle -> null
}
