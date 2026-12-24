package local.ringleader.core

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Which updates are security fixes, as far as the changelogs read so far say. [failed] changelogs could not be read. */
data class SecurityScan(val packages: Set<String> = emptySet(), val checked: Int = 0, val failed: Int = 0, val total: Int = 0) {
    val done: Boolean get() = checked == total
}

data class NodeUpdateRow(
    val updates: ReadSection<List<PackageUpdate>> = ReadSection(),
    val versions: ReadSection<NodeVersions> = ReadSection(),
    val security: SecurityScan? = null,
    /** A restart was sent, and the node has not been read since. What the other fields say is from before it. */
    val restarting: Boolean = false,
)

data class NodeUpdateOverview(
    val nodes: Map<String, NodeUpdateRow> = emptyMap(),
    val cluster: ReadSection<ClusterHealth> = ReadSection(),
    /** Guests that no backup job covers. */
    val notBackedUp: ReadSection<Set<Int>> = ReadSection(),
)

private const val NODES_AT_ONCE = 3
private const val CHANGELOGS_AT_ONCE = 2
/** A node's own API needs a moment after it starts, so it is not read right away. */
private const val SETTLED_SECONDS = 45L

/** Reads the update state of every node for the updates page. It only reads: checks, upgrades and restarts are [NodeMaintenance]'s. */
class NodeUpdateCenter internal constructor(
    private val scope: CoroutineScope,
    private val state: () -> WorkspaceState,
    private val connection: () -> Connection?,
    private val refusal: (WorkspaceState, String) -> String?,
    private val expire: (Long) -> Unit,
    private val tools: NodeToolsGateway,
    private val clock: () -> Instant = Instant::now,
) {
    private val mutable = MutableStateFlow(NodeUpdateOverview())
    val overview = mutable.asStateFlow()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val nodeSlots = Semaphore(NODES_AT_ONCE)
    private val readAt = ConcurrentHashMap<String, Instant>()

    /** Reads every online node that has not been read yet, or all of them with [again]. */
    fun loadAll(again: Boolean = false) {
        val members = state().overview?.members.orEmpty().filter { it.remote == connection()?.remoteKey && it.status == "online" }
        members.forEach { if (again || mutable.value.nodes[it.name]?.updates?.updatedAt == null) load(it.name) }
    }

    /** Reads the nodes again that started after they were last read. Called when the inventory changes. */
    fun noticeRestarts() {
        for (member in state().overview?.members.orEmpty()) {
            val uptime = member.uptimeSeconds?.takeIf { it >= SETTLED_SECONDS } ?: continue
            if (member.remote != connection()?.remoteKey || member.status != "online") continue
            val read = readAt[member.name] ?: continue
            if (!clock().minusSeconds(uptime).isAfter(read)) continue
            row(member.name) { NodeUpdateRow() }
            load(member.name)
        }
    }

    internal fun restartSent(node: String) = row(node) { it.copy(restarting = true) }

    /** Throws [GuestMoveStopped] unless the rest of the cluster keeps its quorum while [node] is away. */
    internal suspend fun requireQuorumWithout(current: Connection, node: String) {
        val cluster = try { tools.cluster(current) } catch (e: CancellationException) { throw e
        } catch (e: SessionExpiredException) { throw e
        } catch (e: Exception) { throw GuestMoveStopped("The cluster could not be checked. The node was not restarted. ${readableError(e)}") }
        mutable.update { it.copy(cluster = ReadSection.loaded(cluster, clock())) }
        if (cluster.keepsQuorumWithout(node) != true)
            throw GuestMoveStopped("The cluster could lose its quorum without this node. The node was not restarted. Choose Restart again to see its state.")
    }

    fun load(node: String) {
        val current = connection() ?: return
        if (refusal(state(), node) != null) return
        readAt[node] = clock()
        // The list may have changed, so what the changelogs said about the old one no longer counts.
        jobs.remove("security/$node")?.cancel()
        row(node) { it.copy(updates = it.updates.started(), versions = it.versions.started(), security = null, restarting = false) }
        launch("node/$node") {
            nodeSlots.withPermit {
                read(NODE_UPDATES_DENIED, { tools.updates(current, node) }, { section -> row(node) { it.copy(updates = section(it.updates)) } })
                read(NODE_VERSIONS_DENIED, { tools.versions(current, node) }, { section -> row(node) { it.copy(versions = section(it.versions)) } })
            }
        }
    }

    /** The checks shown before an update: quorum and backups for the cluster, and which of this node's updates are security fixes. */
    fun review(node: String) {
        val current = connection() ?: return
        if (refusal(state(), node) != null) return
        mutable.update { it.copy(cluster = it.cluster.started(), notBackedUp = it.notBackedUp.started()) }
        launch("review") {
            read("Not permitted. Reading the cluster state needs Sys.Audit.", { tools.cluster(current) },
                { section -> mutable.update { it.copy(cluster = section(it.cluster)) } })
            read("Not permitted.", { tools.notBackedUp(current) }, { section -> mutable.update { it.copy(notBackedUp = section(it.notBackedUp)) } })
        }
        val known = mutable.value.nodes[node] ?: return
        // A list that is still being read is reviewed once it is there.
        if (known.security != null || known.updates.loading) return
        val candidates = known.updates.value?.filter(::mayBeSecurityFix) ?: return
        row(node) { it.copy(security = SecurityScan(total = candidates.size)) }
        val slots = Semaphore(CHANGELOGS_AT_ONCE)
        launch("security/$node") {
            candidates.forEach { update -> launch { slots.withPermit { scan(current, node, update) } } }
        }
    }

    private suspend fun scan(current: Connection, node: String, update: PackageUpdate) {
        val fix = try {
            changelogHasSecurityFix(tools.changelog(current, node, update), update.oldVersion)
        } catch (e: CancellationException) { throw e
        } catch (e: SessionExpiredException) { throw e
        } catch (_: java.io.IOException) { null
        } catch (_: IllegalStateException) { null
        } catch (_: IllegalArgumentException) { null }
        row(node) { row ->
            val scan = row.security ?: return@row row
            row.copy(security = scan.copy(packages = if (fix == true) scan.packages + update.name else scan.packages,
                checked = scan.checked + 1, failed = scan.failed + if (fix == null) 1 else 0))
        }
    }

    private suspend fun <T> read(denied: String, read: suspend () -> T, publish: ((ReadSection<T>) -> ReadSection<T>) -> Unit) {
        try {
            val value = read()
            publish { ReadSection.loaded(value, clock()) }
        } catch (e: CancellationException) { throw e
        } catch (e: SessionExpiredException) { throw e
        } catch (_: GuestPermissionException) { publish { it.failed(denied, true) }
        } catch (e: Exception) { publish { it.failed(readableError(e)) } }
    }

    private fun row(node: String, change: (NodeUpdateRow) -> NodeUpdateRow) =
        mutable.update { it.copy(nodes = it.nodes + (node to change(it.nodes[node] ?: NodeUpdateRow()))) }

    /** One job per [key]: a newer read replaces the older one. Every job ends with the session ([reset]). */
    private fun launch(key: String, work: suspend CoroutineScope.() -> Unit) {
        val epoch = state().connectionEpoch
        jobs.put(key, scope.launch {
            try { kotlinx.coroutines.coroutineScope { work() } } catch (_: SessionExpiredException) { expire(epoch) }
        })?.cancel()
    }

    fun reset() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        readAt.clear()
        mutable.value = NodeUpdateOverview()
    }
}
