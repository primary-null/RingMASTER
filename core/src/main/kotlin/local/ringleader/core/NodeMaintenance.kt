package local.ringleader.core

import java.util.concurrent.atomic.AtomicBoolean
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

enum class NodeMaintenanceAction { Check, Upgrade }

class NodeMaintenanceConfirmation internal constructor(
    val node: String,
    val origin: String,
    val action: NodeMaintenanceAction,
    internal val epoch: Long,
) {
    internal val used = AtomicBoolean()
}

data class NodeMaintenanceStatus(val node: String, val running: Boolean, val message: String, val error: Boolean = false)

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
    return openTerminalSession(connection, target, release) {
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
) {
    private val mutableStatus = MutableStateFlow<NodeMaintenanceStatus?>(null)
    val result = mutableStatus.asStateFlow()
    private var job: Job? = null
    private val mutableUpgrade = MutableStateFlow<NodeMaintenanceConfirmation?>(null)

    /** The confirmed upgrade whose terminal is on screen. [reset] leaves it: ending the terminal would interrupt apt. */
    val activeUpgrade = mutableUpgrade.asStateFlow()

    fun startUpgrade(confirmation: NodeMaintenanceConfirmation) {
        require(confirmation.action == NodeMaintenanceAction.Upgrade)
        mutableUpgrade.compareAndSet(null, confirmation)
    }

    fun endUpgrade(confirmation: NodeMaintenanceConfirmation) {
        if (mutableUpgrade.compareAndSet(confirmation, null) && isCurrent(confirmation)) reload(confirmation.node)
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

    fun check(confirmation: NodeMaintenanceConfirmation) {
        if (mutableStatus.value?.running == true) return
        val node = confirmation.node
        val bound = try {
            claim(confirmation, NodeMaintenanceAction.Check)
        } catch (e: IllegalStateException) {
            failure(node, e.message.orEmpty())
            return
        }
        mutableStatus.value = NodeMaintenanceStatus(node, true, "Checking package repositories…")
        job = scope.launch {
            try {
                val upid = refresh(bound.connection, confirmation)
                val task = follow(bound.connection, confirmation, upid)
                if (isCurrent(confirmation)) {
                    if (task.phase == PowerPhase.Succeeded) {
                        mutableStatus.value = NodeMaintenanceStatus(node, false, "Package lists refreshed.")
                        reload(node)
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
        job?.invokeOnCompletion { bound.lease.close() }
    }

    suspend fun openUpgrade(confirmation: NodeMaintenanceConfirmation): TerminalSession {
        val bound = claim(confirmation, NodeMaintenanceAction.Upgrade)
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
            expire(confirmation.epoch)
            throw e
        } catch (e: CancellationException) {
            opened?.close()
            throw e
        } finally {
            if (opened == null) bound.lease.close()
        }
    }

    private suspend fun follow(current: Connection, c: NodeMaintenanceConfirmation, upid: String): PowerTaskStatus {
        var attempt = 0
        while (isCurrent(c)) {
            val task = try {
                status(current, c.node, upid)
            } catch (e: GuestPermissionException) {
                error("The check started, but this connection cannot read its task status. See Proxmox Tasks for the result.")
            } catch (e: java.io.IOException) {
                if (isCurrent(c)) {
                    mutableStatus.value = NodeMaintenanceStatus(c.node, true, "Could not read task status. RingMASTER will keep checking.")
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
        check(action != NodeMaintenanceAction.Upgrade || current.canOpenNodeUpgrade()) { NODE_UPGRADE_LOGIN }
        val lease = leases().acquireNodeUpdate(c.origin, c.node)
            ?: error("Another node update or scheduled action is running. Try again when it ends.")
        if (!c.used.compareAndSet(false, true)) {
            lease.close()
            error("This confirmation was already used.")
        }
        return Bound(current, lease)
    }

    private fun isCurrent(c: NodeMaintenanceConfirmation) =
        state().connected && state().connectionEpoch == c.epoch && connection()?.remoteKey == c.origin

    private fun failure(node: String, message: String) {
        mutableStatus.value = NodeMaintenanceStatus(node, false, message, true)
    }

    fun reset() {
        job?.cancel()
        mutableStatus.value = null
    }
}
