package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.ringleader.core.Guest
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricFeedState
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.desktop.metrics.MetricTimePreset
import local.ringleader.desktop.metrics.MetricTimeView
import kotlin.math.abs

private const val INITIAL_COMPARE_COUNT = 3
/** After the memory turned out not to cover a window, all guests at once are not tried again for this long. */
private const val WHOLE_AGAIN_MS = 300_000L
/** A newest sample this fresh is taken as now, so a live window does not end in an empty stretch. */
private const val FRESH_SECONDS = 60.0

/**
 * State holder for the Metrics page. All suspend work (metric reads, feed watching, and off-thread ranking)
 * runs inside [scope].
 *
 * Guarantees:
 * - At most one [MetricData.read] call is in flight at any time.
 * - Windows longer than 1 hour, or not yet in memory, read at most `visibleRows + 10` targets in sequential groups of 8.
 * - Window or filter changes cancel any in-flight read immediately while keeping the previous snapshot on screen.
 * - Feed version bumps trigger re-reads at most every 10 s (60 s for windows of a day or longer).
 * - No reads run while the page is hidden or the workspace is not `inView`.
 */
@Stable
class FleetMetricsState(
    private val scope: CoroutineScope,
    private val metrics: MetricData,
    private val inView: () -> Boolean,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val timeView: MetricTimeView = MetricTimeView(MetricTimePreset.Min30) { clockMs() / 1000.0 + metrics.feed.value.serverAhead },
    private val retryPauseMs: (failures: Int) -> Long = ::historyRetryPause,
) {
    var selectedMetric by mutableStateOf(FleetMetric.Cpu)
        private set
    var query by mutableStateOf("")
        private set
    var nodeFilter by mutableStateOf<String?>(null)
        private set
    var showAll by mutableStateOf(false)
        private set
    var comparisonSlots by mutableStateOf<Map<FleetTarget, Int>>(emptyMap())
        private set
    var activeSetId by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var feedState by mutableStateOf<MetricFeedState>(metrics.feed.value)
        private set
    var snapshot by mutableStateOf(FleetSnapshot())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var runningGuests by mutableStateOf<List<Guest>>(emptyList())
        private set
    var nodes by mutableStateOf<List<FleetNodeInfo>>(emptyList())
        private set
    var nodeOptions by mutableStateOf<List<String>>(emptyList())
        private set
    var isPdm by mutableStateOf(false)
        private set
    /** The one cluster shown, or null for all of them. Only for Datacenter Manager. */
    var clusterScope by mutableStateOf<String?>(null)
        private set
    var connected by mutableStateOf(false)
        private set
    var remoteAddress by mutableStateOf("")
        private set

    private var pageVisible = false
    private var lastEpoch: Long? = null
    private var lastState: WorkspaceState? = null
    private var userEditedComparison = false
    private var rawBands: Map<MetricKey, MetricBand> = emptyMap()
    private var lastBusiestPool: List<Guest> = emptyList()
    private var lastBusiestPartial = false
    private var lastAnswerNote: String? = null

    private val readMutex = Mutex()
    private var readGeneration = 0L
    private var snapshotGeneration = 0L
    private var activeReadJob: Job? = null
    private var feedWatcherJob: Job? = null
    private var deferredFeedJob: Job? = null
    private var computeJob: Job? = null
    private var filterJob: Job? = null
    private var retryJob: Job? = null
    private var historyFailures = 0
    /** From here on the samples in memory have no holes, as far as the last answers showed. */
    private var coveredFrom = Double.NaN
    private var wholeNotBeforeMs = Long.MIN_VALUE

    private var lastSeenFeedVersion = metrics.feed.value.version
    private var lastReadAtMs = Long.MIN_VALUE
    private var lastReadFrom = Double.NaN
    private var lastReadTo = Double.NaN
    private var hasReadCurrentWindow = false
    private var lastGuestKeySet: Set<local.ringleader.core.ResourceId> = emptySet()
    private var lastNodeKeySet: Set<FleetTarget.NodeTarget> = emptySet()

    /** Marks the page as currently composed/shown or hidden. Cancels reads when hidden. */
    fun setPageVisible(visible: Boolean) {
        if (pageVisible == visible) return
        pageVisible = visible
        if (visible) {
            startFeedWatcher()
            if (canRead()) triggerRead(bypassThrottle = true)
        } else {
            cancelAllWork()
        }
    }

    /** Updates inventory/connection metadata from [WorkspaceState]. Safe to call on every state emission. */
    fun updateWorkspace(state: WorkspaceState) {
        val epochChanged = lastEpoch != null && lastEpoch != state.connectionEpoch
        if (epochChanged) {
            resetForNewSession()
        }
        lastEpoch = state.connectionEpoch
        lastState = state
        connected = state.connected
        // The guests carry the server's identity as the inventory spells it; a saved set is matched against that.
        remoteAddress = state.overview?.guests?.firstOrNull()?.remote ?: state.address.trim()

        val nextPdm = isPdmConnection(state.kind, state.overview?.guests.orEmpty())
        if (clusterScope != null && clustersOf(state.overview).none { it.scope == clusterScope }) clusterScope = null
        val only = clusterScope
        val nextGuests = runningGuestsOf(state.overview).filter { only == null || it.scope == only }
        val nextNodes = nodesOf(state.overview).filter { only == null || it.scope == only }
        // Datacenter Manager collects every few minutes: half an hour would be a handful of points.
        if (nextPdm && !isPdm && timeView.live && timeView.preset == MetricTimePreset.Min30) timeView.selectPreset(MetricTimePreset.Hour6)
        val nextNodeOptions = nodeFilterOptions(nextGuests, nextNodes)

        val guestKeys = nextGuests.mapTo(HashSet()) { it.resource }
        val nodeKeys = nextNodes.mapTo(HashSet()) { it.target }
        val inventoryChanged = guestKeys != lastGuestKeySet || nodeKeys != lastNodeKeySet

        runningGuests = nextGuests
        nodes = nextNodes
        isPdm = nextPdm
        nodeOptions = nextNodeOptions
        lastGuestKeySet = guestKeys
        lastNodeKeySet = nodeKeys

        if (!canRead()) {
            cancelPendingRead()
            if (!state.connected) {
                rawBands = emptyMap()
                snapshot = FleetSnapshot()
            }
            return
        }

        if (epochChanged || !hasReadCurrentWindow || inventoryChanged) {
            triggerRead(bypassThrottle = epochChanged || !hasReadCurrentWindow)
        }
    }

    /** Stops every coroutine owned by this holder. */
    fun close() {
        pageVisible = false
        cancelAllWork()
    }

    fun selectMetric(metric: FleetMetric) {
        if (selectedMetric == metric) return
        selectedMetric = metric
        notice = null
        recomputeFromCache()
        if (canRead()) triggerRead(bypassThrottle = true)
    }

    fun updateQuery(text: String) {
        if (query == text) return
        query = text
        recomputeFromCache()
        readForFilter(TYPING_PAUSE_MS)
    }

    fun updateNodeFilter(node: String?) {
        if (nodeFilter == node) return
        nodeFilter = node
        recomputeFromCache()
        readForFilter(0)
    }

    /** A window in memory already holds every guest. Any other one reads the shown guests from the server, so it waits for a pause in the typing. */
    private fun readForFilter(pauseMs: Long) {
        filterJob?.cancel()
        filterJob = null
        if (!canRead() || !readsShownOnly) return
        // What was being read is for the old filter.
        readGeneration++
        activeReadJob?.cancel()
        loading = true
        filterJob = scope.launch {
            delay(pauseMs)
            if (canRead()) triggerRead(bypassThrottle = true) else loading = false
        }
    }

    /** Shows one cluster, or all with null. The comparison stays: it may hold guests of several. */
    fun chooseCluster(scope: String?) {
        if (clusterScope == scope) return
        clusterScope = scope
        nodeFilter = null
        lastState?.let(::updateWorkspace)
        recomputeFromCache()
        if (canRead()) triggerRead(bypassThrottle = true)
    }

    fun updateShowAll(all: Boolean) {
        if (showAll == all) return
        showAll = all
        recomputeFromCache()
        if (canRead() && readsShownOnly) {
            triggerRead(bypassThrottle = true)
        }
    }

    fun toggleComparison(target: FleetTarget) {
        userEditedComparison = true
        val wasSelected = target in comparisonSlots
        comparisonSlots = if (wasSelected) {
            removeComparisonSlot(comparisonSlots, target)
        } else {
            addComparisonSlot(comparisonSlots, target, MAX_COMPARISON_TARGETS)
        }
        recomputeFromCache()
        if (!wasSelected && target in comparisonSlots && canRead()) {
            val neededKeys = metricKeysFor(target.metricTarget, selectedMetric)
            if (neededKeys.any { it !in rawBands }) {
                triggerRead(bypassThrottle = true)
            }
        }
    }

    fun clearComparison() {
        userEditedComparison = true
        comparisonSlots = emptyMap()
        recomputeFromCache()
    }

    fun dismissNotice() {
        notice = null
    }

    /** Called when [timeView] bounds change via toolbar, zoom, pan, or custom range. */
    fun onWindowChanged() {
        val f = timeView.from
        val t = timeView.to
        if (sameWindow(f, t, lastReadFrom, lastReadTo)) return
        if (!canRead()) {
            cancelPendingRead()
            return
        }
        triggerRead(bypassThrottle = true)
    }

    /** Applies a [SavedMetricSet]: metric, chosen targets (preserving order), and time range. */
    fun applySavedSet(set: SavedMetricSet) {
        selectedMetric = set.metric
        activeSetId = set.id
        userEditedComparison = true

        val resolved = LinkedHashMap<FleetTarget, Int>()
        var missingCount = 0
        val guestResources = runningGuests.mapTo(HashSet()) { it.resource }
        val nodeTargets = nodes.mapTo(HashSet()) { it.target }
        for (saved in set.targets) {
            val target = saved.toFleetTarget(remoteAddress) ?: continue
            val exists = when (target) {
                is FleetTarget.GuestTarget -> target.resource in guestResources
                is FleetTarget.NodeTarget -> target in nodeTargets
            }
            if (!exists) missingCount++
            if (resolved.size < MAX_COMPARISON_TARGETS && target !in resolved) {
                resolved[target] = resolved.size
            }
        }
        comparisonSlots = resolved
        notice = when {
            set.targets.isNotEmpty() && missingCount == set.targets.size ->
                "Opened \"${set.name}\". None of its saved targets are running right now."
            missingCount > 0 ->
                "Opened \"${set.name}\". $missingCount saved target(s) are not currently running."
            else -> null
        }

        if (set.range != null) {
            timeView.selectPreset(set.range)
        } else if (set.customFrom != null && set.customTo != null) {
            timeView.setCustomRange(set.customFrom, set.customTo)
        }

        recomputeFromCache()
        if (canRead()) triggerRead(bypassThrottle = true)
    }

    /** Current comparison targets in display order, for saving a set. */
    fun comparisonTargets(): List<FleetTarget> = comparisonSlots.keys.toList()

    /** Only the shown guests are read, not all of them. */
    private val readsShownOnly get() = !inMemory(timeView.from, timeView.to, selectedMetric)

    private fun mayBeInMemory(from: Double, to: Double, metric: FleetMetric) =
        !isPdm && to - from <= LONG_WINDOW_SECONDS && metric.inExport && metrics.feed.value.mode == MetricFeedMode.Export

    private fun inMemory(from: Double, to: Double, metric: FleetMetric) =
        mayBeInMemory(from, to, metric) && from >= coveredFrom && clockMs() >= wholeNotBeforeMs

    /** The server's time, for the end of a live window. Values older than that must not pass for the present ones. */
    private fun serverNow(feed: MetricFeedState): Double {
        val now = clockMs() / 1000.0 + feed.serverAhead
        val newest = feed.newest ?: return now
        // Datacenter Manager collects only every few minutes, and says so itself.
        return if (feed.mode == MetricFeedMode.Datacenter || abs(now - newest) < FRESH_SECONDS) newest else now
    }

    /** True when the page is shown, the workspace is in view, and a server is connected. */
    internal fun canRead(): Boolean = pageVisible && connected && inView()

    private fun startFeedWatcher() {
        if (feedWatcherJob?.isActive == true) return
        feedWatcherJob = scope.launch {
            metrics.feed.collect { feed ->
                feedState = feed
                if (feed.version == lastSeenFeedVersion) return@collect
                lastSeenFeedVersion = feed.version
                onFeedVersionChanged(feed)
            }
        }
    }

    private fun onFeedVersionChanged(feed: MetricFeedState) {
        if (!canRead()) return
        if (!timeView.live && hasReadCurrentWindow) return
        val minInterval = throttleIntervalMs(timeView.span)
        val nowMs = clockMs()
        val elapsed = if (lastReadAtMs == Long.MIN_VALUE) Long.MAX_VALUE else (nowMs - lastReadAtMs)
        if (elapsed >= minInterval) {
            if (activeReadJob?.isActive != true) {
                if (timeView.live) timeView.tick(serverNow(feed))
                triggerRead(bypassThrottle = true)
            }
        } else {
            val waitMs = (minInterval - elapsed).coerceAtLeast(1L)
            scheduleDeferredFeedRead(waitMs)
        }
    }

    private fun scheduleDeferredFeedRead(waitMs: Long) {
        if (deferredFeedJob?.isActive == true) return
        deferredFeedJob = scope.launch {
            delay(waitMs)
            deferredFeedJob = null
            if (!canRead()) return@launch
            if (!timeView.live && hasReadCurrentWindow) return@launch
            if (activeReadJob?.isActive == true) return@launch
            val minInterval = throttleIntervalMs(timeView.span)
            val elapsed = if (lastReadAtMs == Long.MIN_VALUE) Long.MAX_VALUE else (clockMs() - lastReadAtMs)
            if (elapsed >= minInterval) {
                if (timeView.live) timeView.tick(serverNow(metrics.feed.value))
                triggerRead(bypassThrottle = true)
            } else {
                scheduleDeferredFeedRead((minInterval - elapsed).coerceAtLeast(1L))
            }
        }
    }

    /** A live window is read again with the next samples; a paused one only when its history could not be read. */
    private fun retryHistory() {
        val wait = retryPauseMs(++historyFailures)
        retryJob?.cancel()
        retryJob = scope.launch {
            do delay(wait) while (timeView.live)
            retryJob = null
            triggerRead(bypassThrottle = true, retry = true)
        }
    }

    /** Learns from an answer whether the memory covers its window. True when all guests can be read now and were not. */
    private fun noticeCover(plan: FleetReadPlan, metric: FleetMetric, keys: List<MetricKey>, bands: Map<MetricKey, MetricBand>,
        from: Double, to: Double, failed: Boolean): Boolean {
        if (!mayBeInMemory(from, to, metric)) return false
        if (failed || !memoryCovers(keys, bands, from, minOf(to, serverNow(metrics.feed.value)))) {
            if (from >= coveredFrom) {
                coveredFrom = Double.NaN
                wholeNotBeforeMs = clockMs() + WHOLE_AGAIN_MS
            }
            return false
        }
        coveredFrom = if (coveredFrom.isNaN()) from else minOf(from, coveredFrom)
        return plan.busiestPartial && inMemory(from, to, metric)
    }

    private fun triggerRead(bypassThrottle: Boolean, retry: Boolean = false) {
        if (!canRead()) return
        if (!bypassThrottle) {
            val minInterval = throttleIntervalMs(timeView.span)
            val elapsed = if (lastReadAtMs == Long.MIN_VALUE) Long.MAX_VALUE else (clockMs() - lastReadAtMs)
            if (elapsed < minInterval) {
                scheduleDeferredFeedRead((minInterval - elapsed).coerceAtLeast(1L))
                return
            }
        }

        deferredFeedJob?.cancel()
        deferredFeedJob = null
        retryJob?.cancel()
        retryJob = null
        if (!retry) historyFailures = 0

        val previousJob = activeReadJob
        previousJob?.cancel()
        val gen = ++readGeneration

        val reqFrom = timeView.from
        val reqTo = timeView.to
        val reqMetric = selectedMetric
        val reqQuery = query
        val reqNodeFilter = nodeFilter
        val reqShowAll = showAll
        val reqGuests = runningGuests
        val reqNodes = nodes
        val reqPdm = isPdm
        val reqComparison = comparisonSlots
        val reqInMemory = inMemory(reqFrom, reqTo, reqMetric)

        lastReadFrom = reqFrom
        lastReadTo = reqTo

        activeReadJob = scope.launch {
            if (previousJob != null) {
                previousJob.cancelAndJoin()
            }
            if (!canRead() || gen != readGeneration) return@launch

            val filtered = reqGuests.filter { matchesGuestFilter(it, reqQuery, reqNodeFilter) }
            val plan = withContext(computeDispatcher) {
                planFleetRead(
                    runningGuests = reqGuests,
                    filteredGuests = filtered,
                    nodes = reqNodes,
                    comparisonSlots = reqComparison,
                    showAll = reqShowAll,
                    spanSeconds = (reqTo - reqFrom).coerceAtLeast(1.0),
                    existingBands = rawBands,
                    metric = reqMetric,
                    from = reqFrom,
                    to = reqTo,
                    showCluster = reqPdm,
                    remote = reqPdm,
                    inMemory = reqInMemory,
                )
            }
            if (!canRead() || gen != readGeneration) return@launch

            if (plan.groups.isEmpty()) {
                lastReadAtMs = clockMs()
                hasReadCurrentWindow = true
                lastBusiestPool = plan.busiestGuests
                lastBusiestPartial = plan.busiestPartial
                lastAnswerNote = null
                publishSnapshot(rawBands, reqFrom, reqTo, plan.busiestGuests, plan.busiestPartial, null)
                loading = false
                return@launch
            }

            loading = true
            lastReadAtMs = clockMs()
            val accumulated = HashMap<MetricKey, MetricBand>()
            val notes = LinkedHashSet<String>()
            val asked = ArrayList<MetricKey>()
            var historyFailed = false
            try {
                for ((idx, group) in plan.groups.withIndex()) {
                    ensureActive()
                    if (!canRead() || gen != readGeneration) return@launch
                    val keys = buildMetricKeys(group, reqMetric, comparisonSlots.keys)
                    if (keys.isEmpty()) continue
                    val answer = readMutex.withLock {
                        ensureActive()
                        if (!canRead() || gen != readGeneration) return@withLock null
                        metrics.read(MetricRequest(keys, reqFrom, reqTo))
                    } ?: return@launch
                    ensureActive()
                    if (!canRead() || gen != readGeneration) return@launch

                    accumulated.putAll(answer.bands)
                    asked.addAll(keys)
                    historyFailed = historyFailed || answer.historyFailed
                    answer.note?.trim()?.takeIf { it.isNotEmpty() }?.let { notes.add(it) }

                    val isFinal = idx == plan.groups.lastIndex
                    val combinedBands = if (isFinal) {
                        accumulated
                    } else {
                        HashMap(rawBands).apply { putAll(accumulated) }
                    }
                    val noteText = notes.joinToString(" ").ifEmpty { null }
                    if (isFinal) {
                        rawBands = accumulated
                        hasReadCurrentWindow = true
                        lastBusiestPool = plan.busiestGuests
                        lastBusiestPartial = plan.busiestPartial
                        lastAnswerNote = noteText
                    }
                    publishSnapshot(
                        bands = combinedBands,
                        from = reqFrom,
                        to = reqTo,
                        busiestPool = plan.busiestGuests,
                        busiestPartial = plan.busiestPartial,
                        answerNote = noteText,
                        whole = isFinal,
                    )
                }
                if (gen != readGeneration) return@launch
                val readAll = noticeCover(plan, reqMetric, asked, accumulated, reqFrom, reqTo, historyFailed)
                if (historyFailed) retryHistory() else if (readAll) triggerRead(bypassThrottle = true)
            } finally {
                if (gen == readGeneration) {
                    loading = false
                }
            }
        }
    }

    private suspend fun publishSnapshot(
        bands: Map<MetricKey, MetricBand>,
        from: Double,
        to: Double,
        busiestPool: List<Guest>,
        busiestPartial: Boolean,
        answerNote: String?,
        /** Every group was read. The first guests to compare are chosen only then: earlier, the busiest may still be missing. */
        whole: Boolean = true,
    ) {
        val snapGen = ++snapshotGeneration
        val currentGuests = runningGuests
        val currentNodes = nodes
        val currentMetric = selectedMetric
        val currentQuery = query
        val currentNodeFilter = nodeFilter
        val currentShowAll = showAll
        val currentPdm = isPdm
        var currentSlots = comparisonSlots

        val computed = withContext(computeDispatcher) {
            val base = buildFleetSnapshot(
                runningGuests = currentGuests,
                nodes = currentNodes,
                bands = bands,
                metric = currentMetric,
                from = from,
                to = to,
                query = currentQuery,
                nodeFilter = currentNodeFilter,
                showAll = currentShowAll,
                comparisonSlots = currentSlots,
                showCluster = currentPdm,
                busiestGuestsPool = busiestPool,
                busiestPartial = busiestPartial,
                answerNote = answerNote,
            )
            if (whole && !userEditedComparison && currentSlots.isEmpty() && base.visibleGuests.any { it.hasReadings }) {
                var autoSlots = currentSlots
                base.visibleGuests
                    .filter { it.hasReadings }
                    .take(INITIAL_COMPARE_COUNT)
                    .forEach { row -> autoSlots = addComparisonSlot(autoSlots, row.target, MAX_COMPARISON_TARGETS) }
                currentSlots = autoSlots
                buildFleetSnapshot(
                    runningGuests = currentGuests,
                    nodes = currentNodes,
                    bands = bands,
                    metric = currentMetric,
                    from = from,
                    to = to,
                    query = currentQuery,
                    nodeFilter = currentNodeFilter,
                    showAll = currentShowAll,
                    comparisonSlots = autoSlots,
                    showCluster = currentPdm,
                    busiestGuestsPool = busiestPool,
                    busiestPartial = busiestPartial,
                    answerNote = answerNote,
                )
            } else {
                base
            }
        }
        if (snapGen != snapshotGeneration) return
        if (currentSlots != comparisonSlots && !userEditedComparison) {
            comparisonSlots = currentSlots
        }
        snapshot = computed
    }

    private fun recomputeFromCache() {
        val bands = rawBands
        val from = timeView.from
        val to = timeView.to
        val pool = if (lastBusiestPartial) lastBusiestPool else runningGuests
        val partial = lastBusiestPartial
        val noteText = lastAnswerNote
        computeJob?.cancel()
        computeJob = scope.launch {
            publishSnapshot(bands, from, to, pool, partial, noteText)
        }
    }

    private fun resetForNewSession() {
        cancelPendingRead()
        rawBands = emptyMap()
        lastBusiestPool = emptyList()
        lastBusiestPartial = false
        lastAnswerNote = null
        comparisonSlots = emptyMap()
        userEditedComparison = false
        activeSetId = null
        query = ""
        nodeFilter = null
        clusterScope = null
        showAll = false
        notice = null
        lastReadAtMs = Long.MIN_VALUE
        lastReadFrom = Double.NaN
        lastReadTo = Double.NaN
        hasReadCurrentWindow = false
        coveredFrom = Double.NaN
        wholeNotBeforeMs = Long.MIN_VALUE
        snapshot = FleetSnapshot()
    }

    private fun cancelPendingRead() {
        filterJob?.cancel()
        filterJob = null
        retryJob?.cancel()
        retryJob = null
        readGeneration++
        deferredFeedJob?.cancel()
        deferredFeedJob = null
        activeReadJob?.cancel()
        activeReadJob = null
        computeJob?.cancel()
        computeJob = null
        loading = false
    }

    private fun cancelAllWork() {
        feedWatcherJob?.cancel()
        feedWatcherJob = null
        cancelPendingRead()
    }

    companion object {
        internal fun throttleIntervalMs(spanSeconds: Double): Long =
            if (spanSeconds >= DAY_WINDOW_SECONDS) FEED_THROTTLE_DAY_MS else FEED_THROTTLE_SHORT_MS

        private fun sameWindow(f1: Double, t1: Double, f2: Double, t2: Double): Boolean =
            f2.isFinite() && t2.isFinite() && abs(f1 - f2) < 1e-3 && abs(t1 - t2) < 1e-3
    }
}
