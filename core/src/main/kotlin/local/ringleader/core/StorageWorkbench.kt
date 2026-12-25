package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * The storage view's reads that activate nothing: the storage configuration and one storage's usage history. Direct Proxmox VE
 * only; Datacenter Manager's history is [PdmHistory]. The content listing stays [StorageContentGateway]; the write actions of a
 * later step join this interface.
 */
interface StorageGateway {
    suspend fun config(connection: Connection): List<StorageConfigRow>
    suspend fun history(connection: Connection, node: String, storage: String, timeframe: String, cf: String): List<HistoryPoint>
}

class LiveStorageGateway(private val client: PveClient = PveClient()) : StorageGateway {
    override suspend fun config(connection: Connection): List<StorageConfigRow> {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.storageConfig(connection) }
    }

    override suspend fun history(connection: Connection, node: String, storage: String, timeframe: String, cf: String): List<HistoryPoint> {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.storageHistory(connection, node, storage, timeframe, cf) }
    }
}

/** Which history a request asked for. */
data class StorageHistoryRequest(val key: StorageKey, val timeframe: String, val cf: String, val cluster: String = "")

/** One storage's usage over time: [points] carry `used` and `total` ([STORAGE_HISTORY_KEYS]). */
data class StorageHistoryView(val request: StorageHistoryRequest, val points: List<HistoryPoint>)

/**
 * The storage view's state, one field of [WorkspaceState]. Memory only, dropped with the session like the other read views.
 *
 * - [config]: `GET /storage` through the allowlist. Its failure is not shown as an error on the page; it only means no
 *   disabled cards and no retention facts.
 * - [history]: the history of the storage the page shows, with the request it answers. [historyRequest] is the latest
 *   request, so the page can tell a chart that is loading for this storage from one left over from another.
 */
data class StorageViewState(
    val config: ReadSection<List<StorageConfigRow>> = ReadSection(),
    val historyRequest: StorageHistoryRequest? = null,
    val history: ReadSection<StorageHistoryView> = ReadSection(),
) {
    /** The history points when they answer [request]; null otherwise. */
    fun historyFor(request: StorageHistoryRequest): List<HistoryPoint>? = history.value?.takeIf { it.request == request }?.points
}

/**
 * Session logic for the storage view's reads, owned by [Workspace] and reached through its thin methods. It shares the
 * workspace's thread confinement: every call and every coroutine runs on [scope]'s one dispatcher. A result lands only while
 * the connection epoch it started under is current and no newer request of the same kind was made.
 */
internal class StorageWorkbench(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<WorkspaceState>,
    private val gateway: StorageGateway,
    private val clock: () -> Instant,
    private val connection: () -> Connection?,
    /** Ends the session after HTTP 401 when [Long] is still the current connection epoch. */
    private val expire: (Long) -> Unit,
    /** Storage history through Datacenter Manager. */
    private val pdm: PdmHistory,
) {
    private var configGeneration = 0L
    private var configJob: Job? = null
    private var historyGeneration = 0L
    private var historyJob: Job? = null

    /** The session ended: drop every read in flight. The state itself is replaced by the workspace. */
    fun cancel() {
        configGeneration++; historyGeneration++
        configJob?.cancel(); historyJob?.cancel()
    }

    /** No storage is shown any more: drop its history and any read of it. */
    fun clearHistory() {
        historyGeneration++
        historyJob?.cancel()
        state.update { it.copy(storageView = it.storageView.copy(historyRequest = null, history = ReadSection())) }
    }

    private fun direct(): Connection? = connection()?.takeIf { it.kind == DIRECT_PVE_KIND && state.value.kind != PDM_KIND }

    private fun updateView(change: (StorageViewState) -> StorageViewState) = state.update { it.copy(storageView = change(it.storageView)) }

    /** Read the storage configuration. A second call while one runs is ignored; a later call reads it again. */
    fun loadConfig() {
        val now = state.value
        if (!now.connected) return
        if (now.storageView.config.loading) return
        val current = direct()
        if (current == null) {
            updateView { it.copy(config = ReadSection<List<StorageConfigRow>>().failed(STORAGE_VIEW_DIRECT_ONLY)) }
            return
        }
        val expected = ++configGeneration
        val epoch = now.connectionEpoch
        configJob?.cancel()
        updateView { it.copy(config = it.config.started()) }
        configJob = scope.launch {
            fun live() = configGeneration == expected && state.value.connectionEpoch == epoch
            try {
                val rows = gateway.config(current)
                if (live()) updateView { it.copy(config = ReadSection.loaded(rows, clock())) }
            } catch (e: CancellationException) { throw e }
            catch (e: SessionExpiredException) { expire(epoch) }
            catch (e: GuestPermissionException) { if (live()) updateView { it.copy(config = it.config.failed(STORAGE_CONFIG_DENIED, denied = true)) } }
            catch (e: Exception) { if (live()) updateView { it.copy(config = it.config.failed(readableError(e))) } }
        }
    }

    /** Null when a history read may be sent for [key]; otherwise the sentence to show, and nothing is requested. */
    private fun historyRefusal(now: WorkspaceState, key: StorageKey, cluster: String): String? {
        if (now.kind == PDM_KIND) return pdm.refusal(pdm.storage(key.node, key.storage, cluster))
        if (direct() == null || cluster.isNotEmpty()) return HISTORY_OTHER_CONNECTION
        val overview = now.overview ?: return STORAGE_NOT_RECORDED
        if (overview.storage.none { it.remote == key.remote && it.node == key.node && it.id == key.storage }) return STORAGE_NOT_RECORDED
        if (now.stale || overview.indexStale) return HISTORY_STALE
        val member = overview.members.singleOrNull { it.remote == key.remote && it.name == key.node }
        if (member?.status != "online") return STORAGE_NODE_NOT_ONLINE
        return null
    }

    private suspend fun points(open: Connection, key: StorageKey, cluster: String, timeframe: String, cf: String): List<HistoryPoint> =
        if (open.kind == PDM_KIND) pdm.points(open, pdm.storage(key.node, key.storage, cluster), timeframe, cf)
        else gateway.history(open, key.node, key.storage, timeframe, cf)

    private fun remote(now: WorkspaceState): String? = connection()?.remoteKey

    /**
     * Read one recorded storage's history into [StorageViewState.history]. The same storage's last series stays on screen,
     * marked stale, while a new read runs or when it fails. [timeframe] and [cf] must be ones [historySuffix] accepts. [cluster]
     * is the storage's cluster in Datacenter Manager.
     */
    fun loadHistory(node: String, storage: String, timeframe: String, cf: String, cluster: String = "") {
        historySuffix(timeframe, cf)
        val now = state.value
        if (!now.connected) return
        val remote = remote(now) ?: return
        val request = StorageHistoryRequest(StorageKey(remote, node, storage), timeframe, cf, cluster)
        historyJob?.cancel()
        val expected = ++historyGeneration
        val previous = now.storageView.history.takeIf { it.value?.request?.let { r -> r.key == request.key && r.cluster == cluster } == true } ?: ReadSection()
        val refusal = historyRefusal(now, request.key, cluster)
        val current = connection()
        if (refusal != null || current == null) {
            updateView { it.copy(historyRequest = request, history = previous.failed(refusal ?: HISTORY_NOT_CONNECTED)) }
            return
        }
        val epoch = now.connectionEpoch
        updateView { it.copy(historyRequest = request, history = previous.started()) }
        historyJob = scope.launch {
            fun live() = historyGeneration == expected && state.value.connectionEpoch == epoch
            try {
                val points = points(current, request.key, cluster, timeframe, cf)
                if (live()) updateView { it.copy(history = ReadSection.loaded(StorageHistoryView(request, points), clock())) }
            } catch (e: CancellationException) { throw e }
            catch (e: SessionExpiredException) { expire(epoch) }
            catch (e: GuestPermissionException) { if (live()) updateView { it.copy(history = it.history.failed(STORAGE_HISTORY_DENIED, denied = true)) } }
            catch (e: Exception) { if (live()) updateView { it.copy(history = it.history.failed(readableError(e))) } }
        }
    }

    /**
     * One history read for the chart lens. It leaves [StorageViewState.history] alone, so the page behind the lens keeps its
     * chart. The same refusals apply.
     */
    suspend fun read(
        node: String, storage: String, timeframe: String, cf: String, cluster: String = "",
    ): InspectionSection<List<HistoryPoint>> {
        historySuffix(timeframe, cf)
        val now = state.value
        if (!now.connected) return InspectionSection(error = HISTORY_NOT_CONNECTED)
        val remote = remote(now) ?: return InspectionSection(error = HISTORY_NOT_CONNECTED)
        val key = StorageKey(remote, node, storage)
        val refusal = historyRefusal(now, key, cluster)
        val current = connection()
        if (refusal != null || current == null) return InspectionSection(error = refusal ?: HISTORY_NOT_CONNECTED)
        val epoch = now.connectionEpoch
        return try {
            InspectionSection(points(current, key, cluster, timeframe, cf))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionExpiredException) {
            expire(epoch)
            InspectionSection(error = e.message ?: "The server refused this session. Connect again.")
        } catch (e: GuestPermissionException) {
            InspectionSection(error = STORAGE_HISTORY_DENIED)
        } catch (e: Exception) {
            InspectionSection(error = readableError(e))
        }
    }
}
