package local.ringleader.core

import java.net.URLEncoder
import kotlinx.serialization.json.*

/*
 * The reads behind the node updates page. All are GETs on a direct Proxmox VE connection:
 *
 *  GET /nodes/{node}/apt/versions              Sys.Audit. Installed Proxmox packages, every installed kernel, and the running kernel.
 *  GET /cluster/status                         Sys.Audit on /. Quorum, which nodes are online, and which one answers this connection.
 *  GET /cluster/config/nodes                   Sys.Audit on /. How many votes each node has.
 *  GET /cluster/config/qdevice                 Sys.Audit on /. An extra voting device, if the cluster has one. Empty without.
 *  GET /cluster/backup-info/not-backed-up      Guests that no backup job covers, limited to those this identity may see.
 *  GET /nodes/{node}/apt/changelog             Sys.Modify. The node fetches the changelog of one package version from its repository.
 */

const val NODE_VERSIONS_DENIED = "Not permitted. Reading installed versions needs Sys.Audit on the node."
private const val NO_ANSWER = "The server sent an answer RingMASTER could not read."

/** What a node runs now. [newestKernel] is the newest one installed; it starts at the next restart unless an older one is pinned. */
data class NodeVersions(val manager: String?, val runningKernel: String?, val newestKernel: String?) {
    val restartNeeded: Boolean
        get() = runningKernel != null && newestKernel != null && compareKernels(newestKernel, runningKernel) > 0
}

/** [local] is the node that answers this connection: restarting it ends the connection. */
data class ClusterHealth(val clustered: Boolean, val quorate: Boolean, val online: Int, val total: Int, val local: String?,
    /** Null when the votes could not be read. */
    val votes: ClusterVotes? = null) {
    /** Whether the rest keeps its quorum while [node] is away. Null when only the missing votes could tell. */
    fun keepsQuorumWithout(node: String): Boolean? = when {
        !clustered -> true
        votes != null -> votes.without(node) * 2 > votes.total
        (online - 1) * 2 > total -> true
        else -> null
    }
}

/** The votes of a cluster. [device] is an extra voting device that is not a node; its votes count for the total even when it is away. */
data class ClusterVotes(val nodes: Map<String, Int>, val online: Set<String>, val device: Int = 0, val deviceConnected: Boolean = false) {
    val total: Int get() = nodes.values.sum() + device
    fun without(node: String): Int = nodes.filterKeys { it in online && it != node }.values.sum() + if (deviceConnected) device else 0
}

internal fun nodeVersionsPath(node: String) = "${nodePath(node)}/apt/versions"
internal fun nodeStatusPath(node: String) = "${nodePath(node)}/status"
internal const val CLUSTER_STATUS_PATH = "/api2/json/cluster/status"
internal const val CLUSTER_VOTES_PATH = "/api2/json/cluster/config/nodes"
internal const val CLUSTER_DEVICE_PATH = "/api2/json/cluster/config/qdevice"
internal const val NOT_BACKED_UP_PATH = "/api2/json/cluster/backup-info/not-backed-up"
internal fun changelogPath(node: String, update: PackageUpdate): String =
    "${nodePath(node)}/apt/changelog?name=${query(update.name)}&version=${query(requireNotNull(update.newVersion))}"

private fun query(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
private fun nodePath(node: String): String =
    "/api2/json/nodes/" + encodePathSegment(requireNotNull(pveNodeNameOrNull(node)) { "The node name cannot be requested." })

private val kernelPackage = Regex("^(?:proxmox|pve)-kernel-(\\d+\\.\\d+\\.\\d+-\\d+-pve)(?:-signed)?$")
private val kernelRelease = Regex("^\\d+\\.\\d+\\.\\d+-\\d+-pve$")

/** Orders kernel releases such as 6.14.8-2-pve by their numbers, so 6.14.11 is newer than 6.14.8. */
internal fun compareKernels(a: String, b: String): Int {
    val left = Regex("\\d+").findAll(a).map { it.value.toBigInteger() }.toList()
    val right = Regex("\\d+").findAll(b).map { it.value.toBigInteger() }.toList()
    for (i in 0 until maxOf(left.size, right.size)) {
        val order = (left.getOrNull(i) ?: return -1).compareTo(right.getOrNull(i) ?: return 1)
        if (order != 0) return order
    }
    return 0
}

/** Whether Proxmox version [a] is older than [b]. Any text is accepted; only its numbers count. */
fun isOlderVersion(a: String, b: String): Boolean = compareKernels(a, b) < 0

private fun data(raw: String): JsonElement? = (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.get("data")
private fun rows(raw: String): List<JsonObject> = (data(raw) as? JsonArray ?: error(NO_ANSWER)).mapNotNull { it as? JsonObject }
private fun JsonObject.plain(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { text -> text.isNotBlank() && text.none { it.isISOControl() } }?.take(128)
private fun JsonObject.flag(key: String) = plain(key) == "1" || plain(key) == "true"

fun parseNodeVersions(raw: String): NodeVersions {
    val rows = rows(raw)
    val installed = rows.filter { it.plain("CurrentState").let { state -> state == null || state == "Installed" } }
    return NodeVersions(
        manager = installed.firstOrNull { it.plain("Package") == "pve-manager" }?.plain("OldVersion"),
        runningKernel = rows.firstNotNullOfOrNull { it.plain("RunningKernel") }?.takeIf(kernelRelease::matches),
        newestKernel = installed.mapNotNull { row -> row.plain("Package")?.let(kernelPackage::matchEntire)?.groupValues?.get(1) }
            .maxWithOrNull(::compareKernels),
    )
}

fun parseClusterHealth(raw: String): ClusterHealth {
    val rows = rows(raw)
    val cluster = rows.firstOrNull { it.plain("type") == "cluster" }
    val nodes = rows.filter { it.plain("type") == "node" }
    return ClusterHealth(cluster != null, cluster == null || cluster.flag("quorate"), nodes.count { it.flag("online") }, nodes.size,
        nodes.singleOrNull { it.flag("local") }?.plain("name"))
}

/** [status] is the cluster status, [config] the nodes with their votes, [device] the voting device. Null when a node has no usable vote. */
fun parseClusterVotes(status: String, config: String, device: String): ClusterVotes? {
    val online = rows(status).filter { it.plain("type") == "node" && it.flag("online") }.mapNotNullTo(mutableSetOf()) { it.plain("name") }
    val votes = rows(config).associate { row -> (row.plain("node") ?: row.plain("name") ?: return null) to (row["quorum_votes"]?.let {
        row.plain("quorum_votes")?.toIntOrNull()?.takeIf { votes -> votes in 0..1000 } ?: return null } ?: 1) }
    if (votes.isEmpty() || !votes.keys.containsAll(online)) return null
    val extra = data(device) as? JsonObject ?: return null
    if (extra.isEmpty()) return ClusterVotes(votes, online)
    // A last-man-standing device has a vote for every node but one, the usual kind has one.
    val weight = if (extra.plain("Algorithm")?.contains("lms", ignoreCase = true) == true) votes.size - 1 else 1
    return ClusterVotes(votes, online, weight, extra.plain("State").equals("Connected", ignoreCase = true))
}

fun parseNotBackedUp(raw: String): Set<Int> = rows(raw).mapNotNullTo(mutableSetOf()) { it.plain("vmid")?.toIntOrNull() }

internal fun parseChangelog(raw: String): String =
    (data(raw) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error(NO_ANSWER)

private val changelogEntry = Regex("^\\S+ \\(([^)]+)\\) ([^;]+);")

/** True when an entry newer than [installed] was released to a security suite. Older entries say nothing about this update. */
fun changelogHasSecurityFix(text: String, installed: String?): Boolean {
    for (line in text.lineSequence()) {
        val entry = changelogEntry.find(line) ?: continue
        if (entry.groupValues[1] == installed) return false
        if (entry.groupValues[2].split(' ').any { it.endsWith("-security") }) return true
    }
    return false
}

private val debianStableUpdate = Regex("[+~]deb\\d+u\\d+")

/** Proxmox's list does not say which updates are security fixes. Only Debian's stable updates can be, and their changelog says so. */
fun mayBeSecurityFix(update: PackageUpdate): Boolean =
    update.newVersion?.contains(debianStableUpdate) == true && !update.origin.equals("Proxmox", ignoreCase = true)

private val kernelUpdate = Regex("^(?:(?:proxmox|pve)-kernel-\\d.*|proxmox-default-kernel)$")
fun isKernelUpdate(update: PackageUpdate): Boolean = kernelUpdate.matches(update.name)

internal class NodeUpdateReads(private val http: ProxmoxTransport = ProxmoxTransport()) {
    private fun get(connection: Connection, path: String): String {
        requireDirectRequest(connection)
        return http.direct(connection, path, missing = "This Proxmox version does not offer this check.", badRequest = "The server refused this check.")
    }

    fun versions(connection: Connection, node: String) = parseNodeVersions(get(connection, nodeVersionsPath(node)))
    fun cluster(connection: Connection): ClusterHealth {
        val status = get(connection, CLUSTER_STATUS_PATH)
        val health = parseClusterHealth(status)
        if (!health.clustered) return health
        val votes = try { parseClusterVotes(status, get(connection, CLUSTER_VOTES_PATH), get(connection, CLUSTER_DEVICE_PATH))
        } catch (e: SessionExpiredException) { throw e
        } catch (_: GuestPermissionException) { null
        } catch (_: java.io.IOException) { null
        } catch (_: IllegalStateException) { null }
        return health.copy(votes = votes)
    }
    fun notBackedUp(connection: Connection) = parseNotBackedUp(get(connection, NOT_BACKED_UP_PATH))
    fun changelog(connection: Connection, node: String, update: PackageUpdate) = parseChangelog(get(connection, changelogPath(node, update)))
}
