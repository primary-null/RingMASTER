package local.ringleader.desktop

import kotlinx.serialization.json.*

internal enum class McpTool(
    val id: String,
    val description: String,
    val required: List<String> = emptyList(),
    val optional: List<String> = emptyList(),
) {
    CONNECTIONS("connections", "List shared connections and their reachability."),
    NODES("nodes", "List nodes and their resource usage on a shared connection.", listOf("connection")),
    GUESTS(
        "guests", "List VMs and containers, with optional filters. Name matching is case-insensitive.",
        listOf("connection"), listOf("node", "state", "kind", "name"),
    ),
    NODE_STATUS("node_status", "Read one node. Include remote for a Datacenter Manager connection.", listOf("connection", "node"), listOf("remote")),
    GUEST_STATUS(
        "guest_status", "Read one VM or container. Include remote for a Datacenter Manager connection.",
        listOf("connection", "kind", "vmid", "node"), listOf("remote"),
    ),
    STORAGE(
        "storage", "List storages and space usage on a shared connection, with optional filters.",
        listOf("connection"), listOf("node", "remote", "onlyNearlyFull"),
    ),
    TASKS(
        "tasks", "List recent tasks on a shared connection, newest first.",
        listOf("connection"), listOf("onlyFailed", "node", "vmid", "remote", "hours", "limit"),
    ),
    TASK_LOG(
        "task_log", "Read the tail of a task log using a reference from tasks. Direct Proxmox VE connection only.",
        listOf("connection", "taskRef"), listOf("lines"),
    ),
    BACKUP_HEALTH(
        "backup_health", "Read guest backup schedule coverage and recent backup task results. Direct Proxmox VE connection only.",
        listOf("connection"), listOf("days", "node", "onlyProblems"),
    );

    private val fields get() = required + optional
    val taskRead get() = this == TASKS || this == TASK_LOG || this == BACKUP_HEALTH
    val properties get() = buildJsonObject { fields.forEach { put(it, schema(it)) } }

    fun valid(arguments: JsonObject): Boolean =
        arguments.keys.containsAll(required) && arguments.all { (key, value) ->
            key in fields && value is JsonPrimitive && when (key) {
                "vmid" -> !value.isString && value.intOrNull in VMID_MIN..VMID_MAX
                "kind" -> value.isString && value.content in kinds
                "state" -> value.isString && value.content in states
                in taskNumbers -> !value.isString && value.intOrNull in 1..taskNumbers.getValue(key).last
                "onlyFailed", "onlyProblems", "onlyNearlyFull" -> !value.isString && value.booleanOrNull != null
                else -> value.isString && value.content.isNotBlank() && value.content.length <= TEXT_LIMIT &&
                    McpWire.cleanClientName(value.content) == value.content
            }
        }

    private fun schema(field: String) = buildJsonObject {
        when (field) {
            "vmid" -> {
                put("type", "integer")
                put("minimum", VMID_MIN)
                put("maximum", VMID_MAX)
            }
            "kind", "state" -> {
                put("type", "string")
                putJsonArray("enum") { (if (field == "kind") kinds else states).forEach { add(it) } }
            }
            in taskNumbers -> {
                val bounds = taskNumbers.getValue(field)
                put("type", "integer")
                put("minimum", 1)
                put("maximum", bounds.last)
                put("default", bounds.first)
            }
            "onlyFailed", "onlyProblems", "onlyNearlyFull" -> {
                put("type", "boolean")
                put("default", false)
            }
            else -> {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", TEXT_LIMIT)
            }
        }
    }

    companion object {
        private const val TEXT_LIMIT = 80
        private const val VMID_MIN = 100
        private const val VMID_MAX = 999999999
        private val kinds = listOf("qemu", "lxc")
        private val states = listOf("running", "stopped", "paused", "unknown")
        private val taskNumbers = mapOf("hours" to 24..168, "limit" to 50..200, "lines" to 100..300, "days" to 7..30)
        fun find(id: String) = entries.firstOrNull { it.id == id }
    }
}
