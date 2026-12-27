package local.ringleader.core

import local.ringleader.core.backups.BackupReader
import local.ringleader.core.firewall.FirewallSession
import local.ringleader.core.sitelinks.ProxmoxSdn

/** The signed-in connection when it goes straight to a Proxmox VE server. */
private fun Workspace.directConnection(): Connection? =
    connection?.takeIf { it.kind == DIRECT_PVE_KIND && state.value.connected }

/** Backup jobs, runs and copies of this connection, or null without a direct one. */
fun Workspace.backupReader(): BackupReader? = directConnection()?.let(BackupReader::forConnection)

/** Firewall configuration of this connection, or null without a direct one. */
fun Workspace.firewallSession(): FirewallSession? = directConnection()?.let(::FirewallSession)

/** The cluster's own software-defined network. It stops reading when the connection changes or its certificate is refused. */
fun Workspace.siteLinksSdn(nodes: List<String>): ProxmoxSdn? {
    val mine = directConnection() ?: return null
    val epoch = state.value.connectionEpoch
    return ProxmoxSdn(mine, nodes) { connection === mine && state.value.connectionEpoch == epoch && !state.value.certificateHold }
}
