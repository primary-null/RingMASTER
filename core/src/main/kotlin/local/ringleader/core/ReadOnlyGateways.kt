package local.ringleader.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Read of the signed-in identity's privileges. Direct Proxmox VE only. */
interface PermissionsGateway {
    suspend fun read(connection: Connection): PermissionDump
}

class LivePermissionsGateway(private val client: PveClient = PveClient()) : PermissionsGateway {
    override suspend fun read(connection: Connection): PermissionDump {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.permissions(connection) }
    }
}

/** Read-only node calls: services, the system log, package updates and what an update needs to know, and the network list. Direct Proxmox VE only. */
interface NodeToolsGateway {
    suspend fun services(connection: Connection, node: String): List<NodeService>
    suspend fun syslog(connection: Connection, node: String, start: Int, limit: Int, service: String?): SyslogPage
    suspend fun updates(connection: Connection, node: String): List<PackageUpdate>
    suspend fun network(connection: Connection, node: String): NodeNetworkReport
    suspend fun versions(connection: Connection, node: String): NodeVersions = error("Installed versions are not available.")
    suspend fun cluster(connection: Connection): ClusterHealth = error("The cluster state is not available.")
    suspend fun notBackedUp(connection: Connection): Set<Int> = error("Backup coverage is not available.")
    suspend fun changelog(connection: Connection, node: String, update: PackageUpdate): String = error("The changelog is not available.")
}

class LiveNodeToolsGateway(private val client: PveClient = PveClient()) : NodeToolsGateway {
    private val updateReads = NodeUpdateReads()

    override suspend fun versions(connection: Connection, node: String) =
        runInterruptible(Dispatchers.IO) { updateReads.versions(connection, node) }

    override suspend fun cluster(connection: Connection) = runInterruptible(Dispatchers.IO) { updateReads.cluster(connection) }

    override suspend fun notBackedUp(connection: Connection) = runInterruptible(Dispatchers.IO) { updateReads.notBackedUp(connection) }

    override suspend fun changelog(connection: Connection, node: String, update: PackageUpdate) =
        runInterruptible(Dispatchers.IO) { updateReads.changelog(connection, node, update) }

    override suspend fun services(connection: Connection, node: String): List<NodeService> {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.nodeServices(connection, node) }
    }

    override suspend fun syslog(connection: Connection, node: String, start: Int, limit: Int, service: String?): SyslogPage {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.nodeSyslog(connection, node, start, limit, service) }
    }

    override suspend fun updates(connection: Connection, node: String): List<PackageUpdate> {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.nodeUpdates(connection, node) }
    }

    override suspend fun network(connection: Connection, node: String): NodeNetworkReport {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.nodeNetwork(connection, node) }
    }
}

/** Content list of one storage the user chose. Direct Proxmox VE only. Never the storage index. */
interface StorageContentGateway {
    suspend fun read(connection: Connection, node: String, storage: String, content: String?): List<StorageVolume>
}

class LiveStorageContentGateway(private val client: PveClient = PveClient()) : StorageContentGateway {
    override suspend fun read(connection: Connection, node: String, storage: String, content: String?): List<StorageVolume> {
        requireDirectRequest(connection)
        return runInterruptible(Dispatchers.IO) { client.storageContent(connection, node, storage, content) }
    }
}
