package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*

/*
 * Moving guests off a node before it restarts. Only guests that can move without copying a disk are moved:
 *
 *  GET  /nodes/{node}/qemu/{vmid}/migrate      VM.Migrate. Local disks, local devices and nodes the VM cannot go to.
 *  GET  /nodes/{node}/{qemu|lxc}/{vmid}/config VM.Audit. Which storages the guest uses.
 *  POST /nodes/{node}/{qemu|lxc}/{vmid}/migrate VM.Migrate. A VM moves live, a container restarts on the other node.
 *  GET  /nodes/{target}/{qemu|lxc}/{vmid}/status/current  Whether the guest runs on the other node.
 *  GET  /nodes/{node}/{qemu|lxc}               Which guests run on the node now, when the dialog opens and before the restart.
 */

/** What ties a guest to its node. [ties] are reasons it cannot leave at all, [refused] the nodes the server ruled out. */
data class GuestMoveFacts(val storages: Set<String>, val ties: List<String> = emptyList(), val refused: Set<String> = emptySet())

/** One running guest and where it goes. Without a [target] it stays, for the given [reason], and stops with the node. */
data class GuestMove(val guest: Guest, val target: String?, val reason: String? = null) {
    val restarts: Boolean get() = target != null && guest.kind == "Container"
}

data class NodeMovePlan(val node: String, val guests: List<GuestMove>) {
    val moving: List<GuestMove> get() = guests.filter { it.target != null }
    val staying: List<GuestMove> get() = guests.filter { it.target == null }
}

internal const val USES_LOCAL_DISK = "uses a local disk"
internal const val USES_NODE_DEVICE = "uses a device of this node"
private const val SPARE_MEMORY = 1L shl 30

/** Whether a restart of its node could stop this guest. Only a guest known to be stopped is safe to leave out. */
fun Guest.mayBeRunning(): Boolean = !template && status != "stopped"

internal fun runningGuests(state: WorkspaceState, node: String): List<Guest> =
    state.overview?.guests.orEmpty().filter { it.remote == state.address && it.node == node && it.mayBeRunning() }

/** Picks a node for every running guest: the one with the most free memory among those that reach all of its storages. */
internal fun planGuestMoves(
    state: WorkspaceState, node: String, facts: Map<Int, Result<GuestMoveFacts>>, guests: List<Guest> = runningGuests(state, node),
): NodeMovePlan {
    val storage = state.overview?.storage.orEmpty().filter { it.remote == state.address }.associateBy { it.node to it.id }
    val free = state.overview?.members.orEmpty()
        .filter { it.remote == state.address && it.name != node && it.status == "online" && it.haState != "maintenance" }
        .associateTo(mutableMapOf()) { it.name to it.maxMemoryBytes?.let { max -> it.memoryBytes?.let { used -> max - used - SPARE_MEMORY } } }
    fun decide(guest: Guest): GuestMove {
        fun stays(reason: String) = GuestMove(guest, null, reason)
        val known = facts[guest.id] ?: return stays("could not be checked")
        val fact = known.getOrElse { return stays(if (it is GuestPermissionException) "moving it needs VM.Migrate" else "could not be checked") }
        if (guest.status != "running") return stays("its state is not known")
        guest.lock?.let { return stays("is locked ($it)") }
        fact.ties.firstOrNull()?.let { return stays(it) }
        if (fact.storages.any { storage[node to it]?.shared != true }) return stays(USES_LOCAL_DISK)
        if (free.isEmpty()) return stays("no other node is available")
        val reachable = free.keys.filter { target ->
            target !in fact.refused && fact.storages.all { id -> storage[target to id]?.let { it.shared == true && it.status == "available" } == true }
        }
        if (reachable.isEmpty()) return stays("no other node can run it")
        val need = guest.metrics?.memoryLimitBytes ?: return stays("its memory size is not known")
        val target = reachable.filter { (free[it] ?: -1) >= need }.maxByOrNull { free[it] ?: 0 }
            ?: return stays("no other node has enough free memory")
        free[target] = checkNotNull(free[target]) - need
        return GuestMove(guest, target)
    }
    // The largest first, so a small guest does not take the only place a large one fits.
    val decided = guests.sortedByDescending { it.metrics?.memoryLimitBytes ?: 0 }.map(::decide)
    return NodeMovePlan(node, decided.sortedWith(compareBy({ it.target == null }, { it.guest.id })))
}

private fun data(raw: String): JsonElement =
    (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.get("data") ?: error("The server sent an answer RingMASTER could not read.")
private fun JsonObject.plain(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonElement?.filled(): Boolean = (this as? JsonArray)?.isNotEmpty() == true || (this as? JsonObject)?.isNotEmpty() == true

private val vmDisk = Regex("^(?:ide|sata|scsi|virtio|efidisk|tpmstate)\\d+$")
private val containerVolume = Regex("^(?:rootfs|mp\\d+)$")
private val containerDevice = Regex("^dev\\d+$")
private val volumeStorage = Regex("^([A-Za-z][A-Za-z0-9._-]*):.+$")

/** Reads the storages out of a guest's configuration. A path instead of a storage is a disk or folder of this node. */
internal fun parseMoveConfig(raw: String, kind: String): GuestMoveFacts {
    val config = data(raw) as? JsonObject ?: error("The server sent an answer RingMASTER could not read.")
    val storages = mutableSetOf<String>()
    val ties = mutableListOf<String>()
    val volume = if (kind == "VM") vmDisk else containerVolume
    for (key in config.keys) {
        if (kind != "VM" && containerDevice.matches(key)) ties += USES_NODE_DEVICE
        if (!volume.matches(key)) continue
        val value = config.plain(key) ?: continue
        val options = value.split(',')
        val source = options.firstOrNull { '=' !in it } ?: options.first().substringAfter('=')
        val storage = volumeStorage.matchEntire(source)?.groupValues?.get(1)
        when {
            storage != null -> storages += storage
            source == "none" || "shared=1" in options -> Unit
            else -> ties += USES_LOCAL_DISK
        }
    }
    return GuestMoveFacts(storages, ties.distinct())
}

internal fun parseMoveCheck(raw: String): GuestMoveFacts {
    val row = data(raw) as? JsonObject ?: error("The server sent an answer RingMASTER could not read.")
    val ties = buildList {
        if (row["local_disks"].filled()) add(USES_LOCAL_DISK)
        if (row["local_resources"].filled() || row["mapped-resources"].filled()) add(USES_NODE_DEVICE)
    }
    return GuestMoveFacts(emptySet(), ties, (row["not_allowed_nodes"] as? JsonObject)?.keys.orEmpty())
}

private val MOVE_TASKS = setOf("qmigrate", "vzmigrate", "hamigrate")

internal fun parseMoveTask(raw: String, node: String, vmid: Int): String {
    val upid = (data(raw) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val task = upid?.let(::parseServerUpid)
    if (task == null || task.node != node || task.type !in MOVE_TASKS || task.subjectId != vmid.toString()) {
        throw PowerResponseUnclearException("The server did not identify the move.")
    }
    return checkNotNull(upid)
}

internal fun moveGuestPath(node: String, guest: Guest, leaf: String): String {
    require(guest.id > 0 && pveNodeNameOrNull(node) != null) { "The guest route is not usable." }
    val api = when (guest.kind) { "VM" -> "qemu"; "Container" -> "lxc"; else -> error("Unknown guest type.") }
    return "/api2/json/nodes/${encodePathSegment(node)}/$api/${guest.id}/$leaf"
}

internal fun moveBody(move: GuestMove): String = buildJsonObject {
    put("target", requireNotNull(move.target))
    put(if (move.guest.kind == "VM") "online" else "restart", true)
}.toString()

/** The guests of one node that its own list does not call stopped. */
internal fun parseNodeGuests(raw: String, connection: Connection, node: String, kind: String): List<Guest> {
    val rows = data(raw) as? JsonArray ?: error("The server sent an answer RingMASTER could not read.")
    return rows.mapNotNull { it as? JsonObject }.mapNotNull { row ->
        val id = row.plain("vmid")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        Guest(connection.remoteKey, id, row.plain("name").orEmpty().filterNot(Char::isISOControl).take(128), node, kind,
            row.plain("status") ?: "unknown", template = row.plain("template") == "1", lock = row.plain("lock")?.takeIf { it.isNotBlank() },
            metrics = GuestListMetrics(memoryLimitBytes = row.plain("maxmem")?.toLongOrNull()))
    }.filter(Guest::mayBeRunning)
}

interface GuestMoveGateway {
    suspend fun facts(connection: Connection, guest: Guest): GuestMoveFacts
    suspend fun move(connection: Connection, move: GuestMove): String
    suspend fun runsOn(connection: Connection, guest: Guest, node: String): Boolean
    suspend fun running(connection: Connection, node: String): List<Guest>
}

class LiveGuestMoveGateway internal constructor(private val http: ProxmoxTransport = ProxmoxTransport()) : GuestMoveGateway {
    private suspend fun send(connection: Connection, path: String, body: String? = null): String {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { http.direct(connection, path, body?.toByteArray()) }
    }

    override suspend fun facts(connection: Connection, guest: Guest): GuestMoveFacts {
        requireDirectRequest(connection, guest)
        val config = parseMoveConfig(send(connection, moveGuestPath(guest.node, guest, "config")), guest.kind)
        if (guest.kind != "VM") return config
        val check = parseMoveCheck(send(connection, moveGuestPath(guest.node, guest, "migrate")))
        return config.copy(ties = check.ties + config.ties, refused = check.refused)
    }

    override suspend fun move(connection: Connection, move: GuestMove): String {
        requireDirectRequest(connection, move.guest)
        val guest = move.guest
        return parseMoveTask(send(connection, moveGuestPath(guest.node, guest, "migrate"), moveBody(move)), guest.node, guest.id)
    }

    override suspend fun runsOn(connection: Connection, guest: Guest, node: String): Boolean =
        (data(send(connection, moveGuestPath(node, guest, "status/current"))) as? JsonObject)?.plain("status") == "running"

    override suspend fun running(connection: Connection, node: String): List<Guest> = listOf("qemu" to "VM", "lxc" to "Container").flatMap { (api, kind) ->
        parseNodeGuests(send(connection, "/api2/json/nodes/${encodePathSegment(node)}/$api"), connection, node, kind)
    }
}

/** Why the guests were not all moved. The node is not restarted after this. */
internal class GuestMoveStopped(message: String) : Exception(message)

private const val ARRIVAL_CHECK_MS = 3_000L
private const val ARRIVAL_CHECKS = 20
/** High availability moves a guest on its own, after the request ends, so it gets ten minutes. */
private const val HA_ARRIVAL_CHECKS = 200

/** Plans the moves for the restart dialog and carries out a confirmed plan, one guest at a time. */
class NodeGuestMoves internal constructor(
    private val scope: CoroutineScope,
    private val state: () -> WorkspaceState,
    private val connection: () -> Connection?,
    private val refusal: (WorkspaceState, String) -> String?,
    private val expire: (Long) -> Unit,
    private val gateway: GuestMoveGateway,
    private val clock: () -> Instant = Instant::now,
) {
    private val mutable = MutableStateFlow(ReadSection<NodeMovePlan>())
    val plan = mutable.asStateFlow()
    private var job: Job? = null

    fun load(node: String) {
        val current = connection() ?: return
        val snapshot = state()
        job?.cancel()
        mutable.value = ReadSection<NodeMovePlan>().started()
        refusal(snapshot, node)?.let { mutable.value = mutable.value.failed(it); return }
        job = scope.launch {
            try {
                // The inventory may be a moment old, so the node says itself which guests it runs.
                val known = snapshot.overview?.guests.orEmpty().filter { it.remote == snapshot.address }.associateBy { it.id }
                val guests = try { gateway.running(current, node) } catch (e: CancellationException) { throw e
                } catch (e: SessionExpiredException) { throw e
                } catch (e: Exception) { mutable.value = mutable.value.failed(readableError(e)); return@launch }
                    .map { live -> known[live.id]?.copy(node = node, status = live.status, lock = live.lock) ?: live }
                val facts = guests.associate { guest ->
                    guest.id to try { Result.success(gateway.facts(current, guest)) } catch (e: CancellationException) { throw e
                    } catch (e: SessionExpiredException) { throw e } catch (e: Exception) { Result.failure(e) }
                }
                mutable.value = ReadSection.loaded(planGuestMoves(snapshot, node, facts, guests), clock())
            } catch (_: SessionExpiredException) { expire(snapshot.connectionEpoch) }
        }
    }

    /** Moves every guest of [plan] that has a target. Throws [GuestMoveStopped] at the first one that did not arrive. */
    internal suspend fun carryOut(
        connection: Connection, plan: NodeMovePlan, stopping: () -> Boolean, say: (String) -> Unit, follow: suspend (String) -> PowerTaskStatus,
    ) {
        plan.moving.forEachIndexed { i, move ->
            fun stop(why: String): Nothing = throw GuestMoveStopped("$why The node was not restarted." + if (i > 0) " Guests already moved: $i." else "")
            if (stopping()) stop("Stopped.")
            val name = move.guest.name.ifBlank { "Guest ${move.guest.id}" }
            val target = checkNotNull(move.target)
            say("Moving $name to $target, ${i + 1} of ${plan.moving.size}…")
            try {
                val task = follow(gateway.move(connection, move))
                if (task.phase != PowerPhase.Succeeded) stop("$name did not move: ${task.detail}.")
            } catch (e: CancellationException) { throw e
            } catch (e: SessionExpiredException) { throw e
            } catch (e: GuestMoveStopped) { throw e
            } catch (_: GuestPermissionException) { stop("Moving $name needs VM.Migrate.")
            } catch (_: AmbiguousPowerResultException) { stop("The server did not confirm the move of $name. See Proxmox Tasks.")
            } catch (_: PowerResponseUnclearException) { stop("The server did not confirm the move of $name. See Proxmox Tasks.")
            } catch (e: Exception) { stop("The move of $name was not confirmed. ${readableError(e)}") }
            arrivalProblem(connection, move.guest, target)?.let { stop("$name was not seen running on $target: $it") }
        }
    }

    /** The last look before a restart. Throws [GuestMoveStopped] when the node runs a guest that was not [shown], or cannot be read. */
    internal suspend fun requireOnly(connection: Connection, node: String, shown: Set<Int>) {
        val others = try { gateway.running(connection, node).filter { it.id !in shown } } catch (e: CancellationException) { throw e
        } catch (e: SessionExpiredException) { throw e
        } catch (e: Exception) { throw GuestMoveStopped("The node's guests could not be checked. It was not restarted. ${readableError(e)}") }
        if (others.isEmpty()) return
        val names = others.sortedBy { it.id }.joinToString { if (it.name.isBlank()) "${it.id}" else "${it.name} (${it.id})" }
        throw GuestMoveStopped("Also running on $node now: $names. The node was not restarted. Choose Restart again to see every guest.")
    }

    /** Null once [guest] runs on [target], otherwise what the last look there found. */
    private suspend fun arrivalProblem(connection: Connection, guest: Guest, target: String): String? {
        var problem = "it is not running."
        repeat(if (guest.haState != null) HA_ARRIVAL_CHECKS else ARRIVAL_CHECKS) {
            problem = try { if (gateway.runsOn(connection, guest, target)) return null else "it is not running." } catch (e: CancellationException) { throw e
            } catch (e: SessionExpiredException) { throw e
            // Until the move ends, the other node does not know the guest and answers with an error.
            } catch (e: Exception) { readableError(e) }
            delay(ARRIVAL_CHECK_MS)
        }
        return problem
    }

    fun reset() {
        job?.cancel()
        mutable.value = ReadSection()
    }
}
