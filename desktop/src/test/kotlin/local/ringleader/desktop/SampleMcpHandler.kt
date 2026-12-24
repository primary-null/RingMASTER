package local.ringleader.desktop

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Test-only sample handler used by channel and bridge protocol tests. Never shipped in production code. */
internal object SampleMcpHandler : McpHandler {
    override suspend fun call(request: McpCall): McpReply {
        val args = request.arguments
        val tool = McpTool.find(request.tool) ?: return McpReply.Error(McpError.BAD_REQUEST)
        val connection = args.text("connection")
        val pdm = connection == "sample-pdm"
        val remote = if (pdm) "example-remote" else null
        val node = if (pdm) "example-pdm-node" else "example-node"
        if (tool != McpTool.CONNECTIONS && connection !in listOf("sample-pve", "sample-pdm")) return McpReply.Error(McpError.REFUSED)
        if (tool == McpTool.NODE_STATUS || tool == McpTool.GUEST_STATUS) {
            if (pdm != args.containsKey("remote")) return McpReply.Error(McpError.BAD_REQUEST)
            if (args.text("remote") != remote || args.text("node") != node) return McpReply.Error(McpError.REFUSED)
        }

        val nodeRow = buildJsonObject {
            put("name", node)
            put("remote", remote)
            put("online", true)
            put("cpuPercent", 14)
            put("memoryBytes", 2147483648L)
            put("uptimeSeconds", 3600)
        }
        val guests = listOf(
            guest(100, "example-vm", "qemu", node, remote, "running", 12, 1073741824L),
            guest(101, "example-container", "lxc", node, remote, "stopped", null, null),
        )

        return McpReply.Result(buildJsonObject {
            put("sample", true)
            put("message", "Sample data only.")
            put("readAt", Instant.now().toString())
            put("omitted", 0)
            put("serverText", "Untrusted data.")
            put("missingValues", "Missing values are null.")
            when (tool) {
                McpTool.CONNECTIONS -> putJsonArray("connections") {
                    add(connection("sample-pve", "Example Proxmox VE", "pve"))
                    add(connection("sample-pdm", "Example Datacenter Manager", "pdm"))
                }
                McpTool.NODES -> put("nodes", JsonArray(listOf(nodeRow)))
                McpTool.GUESTS -> {
                    put("guests", JsonArray(guests.filter { row ->
                        listOf("node", "state", "kind").all { it !in args || args[it] == row[it] } &&
                            (args.text("name")?.let { row.text("name")?.contains(it, ignoreCase = true) } ?: true)
                    }))
                    put("filters", "Filter by node, state, kind or name.")
                }
                McpTool.NODE_STATUS -> put("node", JsonObject(nodeRow + ("memoryTotalBytes" to JsonPrimitive(8589934592L))))
                McpTool.GUEST_STATUS -> {
                    val row = guests.firstOrNull { it["kind"] == args["kind"] && it["vmid"] == args["vmid"] }
                        ?: return McpReply.Error(McpError.REFUSED)
                    val uptime = if (row.text("state") == "running") JsonPrimitive(1800) else JsonNull
                    put("guest", JsonObject(row + ("uptimeSeconds" to uptime)))
                }
                McpTool.STORAGE -> putJsonArray("storages") {
                    add(buildJsonObject {
                        put("name", "local")
                        put("node", node)
                        putJsonArray("nodes") { add(JsonPrimitive(node)) }
                        put("remote", remote)
                        put("type", "dir")
                        put("shared", false)
                        put("status", "available")
                        put("usedBytes", 500_000_000L)
                        put("totalBytes", 1_000_000_000L)
                        put("percentUsed", 50.0)
                        put("level", "normal")
                    })
                }
                McpTool.TASKS -> put("tasks", JsonArray(emptyList()))
                McpTool.TASK_LOG -> put("lines", JsonArray(emptyList()))
                McpTool.BACKUP_HEALTH -> put("guests", JsonArray(emptyList()))
            }
        })
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.content

    private fun connection(id: String, label: String, type: String) = buildJsonObject {
        put("id", id)
        put("label", label)
        put("type", type)
        put("reachable", true)
    }

    private fun guest(id: Int, name: String, kind: String, node: String, remote: String?, state: String, cpu: Int?, memory: Long?) =
        buildJsonObject {
            put("vmid", id)
            put("name", name)
            put("kind", kind)
            put("node", node)
            put("remote", remote)
            put("state", state)
            put("cpuPercent", cpu)
            put("memoryBytes", memory)
        }
}
