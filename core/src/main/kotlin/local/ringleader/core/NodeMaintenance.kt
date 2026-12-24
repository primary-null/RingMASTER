package local.ringleader.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class NodeMaintenanceAction { Check, Upgrade, Restart }

class NodeMaintenanceConfirmation internal constructor(
    val node: String,
    val origin: String,
    val action: NodeMaintenanceAction,
    internal val epoch: Long,
) {
    internal val used = AtomicBoolean()

    /** A root@pam sign-in for this one upgrade, when the open connection is a token or another user. Closed after use. */
    internal var login: Connection? = null
}

data class NodeMaintenanceStatus(val node: String, val running: Boolean, val message: String, val error: Boolean = false,
    /** Guests are being moved: [NodeMaintenance.stopMoves] ends this after the current one, without a restart. */
    val canStop: Boolean = false)

internal const val APT_REFRESH_REFUSAL = "Refreshing the package lists is not requested. Only the cached list is read."

const val NODE_UPGRADE_LOGIN = "The upgrade terminal requires a root@pam login. With Sys.Console, open the node shell, " +
    "sign in as root and run apt-get dist-upgrade. You can also run the command as root over SSH."

internal fun Connection.canOpenNodeUpgrade() = kind == DIRECT_PVE_KIND && passwordLogin && tokenId == "root@pam"

internal fun parseNodeRefreshTask(raw: String, node: String): String {
    val data = (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)?.get("data") as? JsonPrimitive
    val upid = data?.takeIf { it.isString }?.content
    val task = upid?.let(::parseServerUpid)
    if (task == null || task.node != node || task.type != "aptupdate" || task.subjectId.isNotEmpty()) {
        throw PowerResponseUnclearException("The server did not identify the package-list task. Check Proxmox Tasks for the result.")
    }
    return checkNotNull(upid)
}

internal fun openNodeUpgrade(connection: Connection, node: String, release: () -> Unit): TerminalSession {
    require(connection.canOpenNodeUpgrade()) { NODE_UPGRADE_LOGIN }
    val target = TerminalTarget(node)
    return openTerminalSession(connection, target, release, UpgradeRun()) {
        try {
            ProxmoxTransport().direct(connection, "${target.base()}/termproxy", """{"cmd":"upgrade"}""".toByteArray())
        } catch (e: GuestPermissionException) {
            error("Opening the upgrade terminal needs Sys.Console on this node and a root@pam login.")
        } catch (e: AmbiguousPowerResultException) {
            error("The server's response was lost. Check the node before starting another upgrade terminal.")
        }
    }
}

class NodeMaintenance internal constructor(
    private val scope: CoroutineScope,
    private val state: () -> WorkspaceState,
    private val connection: () -> Connection?,
    private val leases: () -> MutationLeases,
    private val refusal: (WorkspaceState, String) -> String?,
    private val expire: (Long) -> Unit,
    private val reload: (String) -> Unit,
    private val refresh: suspend (Connection, NodeMaintenanceConfirmation) -> String = { current, confirmed ->
        runInterruptible(Dispatchers.IO) {
            parseNodeRefreshTask(ProxmoxTransport().refreshNodePackages(current, confirmed), confirmed.node)
        }
    },
    private val status: suspend (Connection, String, String) -> PowerTaskStatus = LivePowerGateway()::status,
    private val upgrade: (Connection, String, () -> Unit) -> TerminalSession = ::openNodeUpgrade,
    private val restart: suspend (Connection, String) -> Unit = { current, node ->
        runInterruptible(Dispatchers.IO) { ProxmoxTransport().direct(current, nodeStatusPath(node), """{"command":"reboot"}""".toByteArray()) }
    },
    tools: NodeToolsGateway = LiveNodeToolsGateway(),
    guestMoves: GuestMoveGateway = LiveGuestMoveGateway(),
) {
    /** What every node needs, for the updates page. */
    val updates = NodeUpdateCenter(scope, state, connection, refusal, expire, tools)

    /** Where a node's guests can go before it restarts. */
    val moves = NodeGuestMoves(scope, state, connection, refusal, expire, guestMoves)
    private enum class Stop { Possible, Asked, TooLate }
    private val stop = AtomicReference(Stop.Possible)

    private val mutableStatus = MutableStateFlow<NodeMaintenanceStatus?>(null)
    val result = mutableStatus.asStateFlow()
    private var job: Job? = null
    private val mutableUpgrade = MutableStateFlow<NodeMaintenanceConfirmation?>(null)

    /** The confirmed upgrade whose terminal is on screen. [reset] leaves it: ending the terminal would interrupt apt. */
    val activeUpgrade = mutableUpgrade.asStateFlow()

    fun startUpgrade(confirmation: NodeMaintenanceConfirmation) {
        require(confirmation.action == NodeMaintenanceAction.Upgrade)
        if (!mutableUpgrade.compareAndSet(null, confirmation)) confirmation.login?.close()
    }

    fun endUpgrade(confirmation: NodeMaintenanceConfirmation) {
        confirmation.login?.close()
        if (mutableUpgrade.compareAndSet(confirmation, null) && isCurrent(confirmation)) refreshed(confirmation.node)
    }

    private fun refreshed(node: String) {
        reload(node)
        if (node in updates.overview.value.nodes) updates.load(node)
    }

    /**
     * An upgrade confirmation that signs in as root@pam for this upgrade only. The password is not kept by the open
     * connection and is wiped once the upgrade terminal is open.
     */
    fun captureAsRoot(node: String, password: SecretChars, otp: String?): NodeMaintenanceConfirmation? {
        val current = connection() ?: return null
        val snapshot = state()
        refusal(snapshot, node)?.let { failure(node, it); return null }
        val login = password.use { Connection(current.address, "root@pam", it.concatToString(), current.fingerprint, DIRECT_PVE_KIND,
            otp?.trim()?.ifEmpty { null }, current.knownSpki) }
        return NodeMaintenanceConfirmation(node, current.remoteKey, NodeMaintenanceAction.Upgrade, snapshot.connectionEpoch).also { it.login = login }
    }

    fun upgradeAvailable() = connection()?.canOpenNodeUpgrade() == true

    fun capture(node: String, action: NodeMaintenanceAction): NodeMaintenanceConfirmation? {
        val current = connection() ?: return null
        val snapshot = state()
        val problem = refusal(snapshot, node)
            ?: NODE_UPGRADE_LOGIN.takeIf { action == NodeMaintenanceAction.Upgrade && !upgradeAvailable() }
        if (problem != null) {
            if (mutableStatus.value?.running != true) failure(node, problem)
            return null
        }
        return NodeMaintenanceConfirmation(node, current.remoteKey, action, snapshot.connectionEpoch)
    }

    fun check(confirmation: NodeMaintenanceConfirmation) = checkAll(listOf(confirmation))

    /** Refreshes the package lists of several nodes, one after the other. A node that fails does not stop the rest. */
    fun checkAll(confirmations: List<NodeMaintenanceConfirmation>) {
        if (mutableStatus.value?.running == true || confirmations.isEmpty()) return
        val failed = mutableListOf<String>()
        // The first one is claimed before returning, so a second click finds a check already running.
        val first = begin(confirmations.first()) ?: if (confirmations.size == 1) return else null
        job = scope.launch {
            confirmations.forEachIndexed { i, one ->
                val bound = if (i == 0) first else begin(one)
                if (bound != null) bound.lease.use { runCheck(one, bound) }
                if (mutableStatus.value?.error == true) failed += one.node
            }
            if (confirmations.size > 1 && isCurrent(confirmations.last())) {
                val checked = confirmations.size - failed.size
                if (failed.isEmpty()) mutableStatus.value = NodeMaintenanceStatus("", false, "Package lists refreshed on $checked nodes.")
                else failure("", "Refreshed $checked of ${confirmations.size} nodes. Not refreshed: ${failed.joinToString()}.")
            }
        }
        job?.invokeOnCompletion { first?.lease?.close() }
    }

    private fun begin(confirmation: NodeMaintenanceConfirmation): Bound? {
        val node = confirmation.node
        val bound = try {
            claim(confirmation, NodeMaintenanceAction.Check)
        } catch (e: IllegalStateException) {
            failure(node, e.message.orEmpty())
            return null
        }
        mutableStatus.value = NodeMaintenanceStatus(node, true, "Checking package repositories…")
        return bound
    }

    private suspend fun runCheck(confirmation: NodeMaintenanceConfirmation, bound: Bound) {
        val node = confirmation.node
        try {
            val upid = refresh(bound.connection, confirmation)
            val task = follow(bound.connection, confirmation, upid)
            if (isCurrent(confirmation)) {
                if (task.phase == PowerPhase.Succeeded) {
                    mutableStatus.value = NodeMaintenanceStatus(node, false, "Package lists refreshed.")
                    refreshed(node)
                } else failure(node, task.detail)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionExpiredException) {
            expire(confirmation.epoch)
        } catch (e: GuestPermissionException) {
            if (isCurrent(confirmation)) failure(node, "Checking for updates needs Sys.Modify on this node.")
        } catch (e: AmbiguousPowerResultException) {
            if (isCurrent(confirmation)) failure(node, "The check may have started. See Proxmox Tasks before trying again.")
        } catch (e: Exception) {
            if (isCurrent(confirmation)) failure(node, readableError(e))
        }
    }

    /** Stops moving guests once the current one has arrived. The node is then not restarted. */
    fun stopMoves() { stop.compareAndSet(Stop.Possible, Stop.Asked) }

    /**
     * Asks the node to restart. With a [plan] its guests are moved first, and a move that fails calls the restart off.
     * Guests that stay are stopped by the node's own shutdown rules. [shown] are the guests the confirmation named: if any
     * other one runs on the node by then, the node is not restarted.
     */
    fun restart(confirmation: NodeMaintenanceConfirmation, shown: Set<Int>, plan: NodeMovePlan? = null) {
        require(plan == null || plan.node == confirmation.node)
        if (mutableStatus.value?.running == true) return
        val node = confirmation.node
        val bound = try {
            claim(confirmation, NodeMaintenanceAction.Restart)
        } catch (e: IllegalStateException) {
            failure(node, e.message.orEmpty())
            return
        }
        stop.set(Stop.Possible)
        // Without a warning about the quorum in the dialog, or before it could show one, the quorum has to hold at the end.
        val quorumKept = updates.overview.value.cluster.let { seen -> seen.value?.let { it.keepsQuorumWithout(node) == true } ?: seen.loading }
        mutableStatus.value = NodeMaintenanceStatus(node, true, if (plan == null) "Checking the node…" else "Moving guests…")
        job = scope.launch {
            try {
                if (plan != null) {
                    moves.carryOut(bound.connection, plan, { stop.get() == Stop.Asked },
                        { if (isCurrent(confirmation)) mutableStatus.value = NodeMaintenanceStatus(node, true, it, canStop = true) }) { upid ->
                        follow(bound.connection, confirmation, upid, "The move started, but this connection cannot read its task status.")
                    }
                    if (!isCurrent(confirmation)) return@launch
                    mutableStatus.value = NodeMaintenanceStatus(node, true, "Checking the node…", canStop = true)
                }
                moves.requireOnly(bound.connection, node, plan?.staying?.mapTo(mutableSetOf()) { it.guest.id } ?: shown)
                if (quorumKept) updates.requireQuorumWithout(bound.connection, node)
                if (!isCurrent(confirmation)) return@launch
                // From here on it is too late to stop, and until here a stop always counts.
                if (!stop.compareAndSet(Stop.Possible, Stop.TooLate)) throw GuestMoveStopped("Stopped. The guests were moved. The node was not restarted.")
                mutableStatus.value = NodeMaintenanceStatus(node, true, "Asking the node to restart…")
                restart(bound.connection, node)
                if (isCurrent(confirmation)) updates.restartSent(node)
                if (isCurrent(confirmation)) mutableStatus.value = NodeMaintenanceStatus(node, false, "Restart sent. The node goes offline for a few minutes.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionExpiredException) {
                expire(confirmation.epoch)
            } catch (e: GuestMoveStopped) {
                if (isCurrent(confirmation)) failure(node, e.message.orEmpty())
            } catch (e: GuestPermissionException) {
                if (isCurrent(confirmation)) failure(node, "Restarting needs Sys.PowerMgmt on this node.")
            } catch (e: AmbiguousPowerResultException) {
                if (isCurrent(confirmation)) failure(node, "The restart may have started. Check the node before trying again.")
            } catch (e: Exception) {
                if (isCurrent(confirmation)) failure(node, readableError(e))
            }
        }
        job?.invokeOnCompletion { bound.lease.close() }
    }

    suspend fun openUpgrade(confirmation: NodeMaintenanceConfirmation): TerminalSession {
        val bound = try { claim(confirmation, NodeMaintenanceAction.Upgrade) } catch (e: IllegalStateException) {
            confirmation.login?.close()
            throw e
        }
        var opened: TerminalSession? = null
        try {
            val terminal = runInterruptible(Dispatchers.IO) {
                upgrade(bound.connection, confirmation.node, bound.lease::close).also { opened = it }
            }
            if (!isCurrent(confirmation)) {
                terminal.close()
                error("The connection changed.")
            }
            return terminal
        } catch (e: SessionExpiredException) {
            // A refused root sign-in says nothing about the session that is open.
            if (confirmation.login != null) error("Proxmox refused the root@pam sign-in. Check the password and the one-time code.")
            expire(confirmation.epoch)
            throw e
        } catch (e: LoginRefusedException) {
            error(e.message ?: "Proxmox refused the root@pam sign-in.")
        } catch (e: CancellationException) {
            opened?.close()
            throw e
        } finally {
            confirmation.login?.close()
            if (opened == null) bound.lease.close()
        }
    }

    private suspend fun follow(current: Connection, c: NodeMaintenanceConfirmation, upid: String,
        denied: String = "The check started, but this connection cannot read its task status. See Proxmox Tasks for the result."): PowerTaskStatus {
        var attempt = 0
        while (isCurrent(c)) {
            val task = try {
                status(current, c.node, upid)
            } catch (e: GuestPermissionException) {
                error(denied)
            } catch (e: java.io.IOException) {
                if (isCurrent(c)) {
                    mutableStatus.value = NodeMaintenanceStatus(c.node, true, "Could not read task status. RingMASTER will keep checking.",
                        canStop = mutableStatus.value?.canStop == true)
                }
                null
            }
            if (task != null && task.phase != PowerPhase.Accepted) return task
            delay(powerFollowDelay(attempt++))
        }
        throw CancellationException("The connection changed.")
    }

    private class Bound(val connection: Connection, val lease: AutoCloseable)

    private fun claim(c: NodeMaintenanceConfirmation, action: NodeMaintenanceAction): Bound {
        val current = connection()
        check(c.action == action && current != null && isCurrent(c)) { "The connection changed. Confirm the action again." }
        refusal(state(), c.node)?.let { error(it) }
        val used = c.login ?: current
        check(action != NodeMaintenanceAction.Upgrade || used.canOpenNodeUpgrade()) { NODE_UPGRADE_LOGIN }
        val lease = leases().acquireNodeUpdate(c.origin, c.node)
            ?: error("Another node update or scheduled action is running. Try again when it ends.")
        if (!c.used.compareAndSet(false, true)) {
            lease.close()
            error("This confirmation was already used.")
        }
        return Bound(used, lease)
    }

    private fun isCurrent(c: NodeMaintenanceConfirmation) =
        state().connected && state().connectionEpoch == c.epoch && connection()?.remoteKey == c.origin

    private fun failure(node: String, message: String) {
        mutableStatus.value = NodeMaintenanceStatus(node, false, message, true)
    }

    fun reset() {
        job?.cancel()
        moves.reset()
        updates.reset()
        mutableStatus.value = null
    }
}
