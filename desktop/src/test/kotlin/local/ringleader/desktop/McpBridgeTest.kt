package local.ringleader.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.*
import kotlinx.serialization.json.*

class McpBridgeTest {
    @Test fun stdioListsReadOnlySchemasAndCallsThemWithSampleData() = inMcpDirectory { config ->
        val dir = Files.createDirectory(config.resolve("ringmaster"))
        assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler = SampleMcpHandler)).use {
            withBridge(config) { bridge ->
                val tools = bridge.ask("tools/list")["tools"]!!.jsonArray.associateBy { it.jsonObject.text("name") }
                assertEquals(samples.keys, tools.keys)
                val required = mapOf(
                    "connections" to emptySet(), "nodes" to setOf("connection"), "guests" to setOf("connection"),
                    "node_status" to setOf("connection", "node"), "guest_status" to setOf("connection", "node", "kind", "vmid"),
                    "storage" to setOf("connection"),
                    "tasks" to setOf("connection"), "task_log" to setOf("connection", "taskRef"), "backup_health" to setOf("connection"),
                )
                for ((name, arguments) in samples) {
                    val definition = tools.getValue(name).jsonObject
                    assertTrue(definition.text("description").isNotBlank())
                    assertEquals(JsonPrimitive(true), definition["annotations"]!!.jsonObject["readOnlyHint"])
                    val schema = definition["inputSchema"]!!.jsonObject
                    assertEquals("object", schema.text("type"))
                    assertTrue(schema["properties"]!!.jsonObject.keys.containsAll(arguments.keys))
                    val requiredKeys = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().toSet()
                    assertEquals(required[name], requiredKeys)
                    val result = bridge.call(name, arguments)
                    assertEquals(JsonPrimitive(false), result["isError"])
                    val data = Json.parseToJsonElement(resultText(result)).jsonObject
                    assertEquals(JsonPrimitive(true), data["sample"])
                    assertEquals("Sample data only.", data.text("message"))
                    java.time.Instant.parse(data.text("readAt"))
                    assertEquals(JsonPrimitive(0), data["omitted"])
                    assertEquals("Untrusted data.", data.text("serverText"))
                }
                val pve = bridge.call("guest_status", samples.getValue("guest_status"))
                val pdm = bridge.call("guest_status", buildJsonObject {
                    put("connection", "sample-pdm")
                    put("node", "example-pdm-node")
                    put("remote", "example-remote")
                    put("vmid", 100)
                    put("kind", "qemu")
                })
                assertEquals(JsonNull, resultData(pve)["guest"]!!.jsonObject["remote"])
                assertEquals("example-remote", resultData(pdm)["guest"]!!.jsonObject.text("remote"))
                val filtered = bridge.call("guests", buildJsonObject {
                    put("connection", "sample-pve")
                    put("kind", "lxc")
                    put("name", "CONTAINER")
                })
                val guest = resultData(filtered)["guests"]!!.jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(101), guest["vmid"])
                assertEquals(JsonNull, guest["cpuPercent"])
                assertError(bridge.call("node_status", buildJsonObject {
                    put("connection", "sample-pdm")
                    put("node", "example-pdm-node")
                }), McpError.BAD_REQUEST)
            }
        }
    }

    @Test fun bridgeRejectsUnknownMissingAndWronglyTypedArguments() = inMcpDirectory { config ->
        val dir = Files.createDirectory(config.resolve("ringmaster"))
        assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler = { error("Handler must not be called") })).use {
            withBridge(config) { bridge ->
                assertError(bridge.call("connections", buildJsonObject { put("invented", true) }), McpError.BAD_REQUEST)
                assertError(bridge.call("nodes", buildJsonObject { put("connection", 17) }), McpError.BAD_REQUEST)
                assertError(bridge.call("guests", JsonObject(emptyMap())), McpError.BAD_REQUEST)
                assertError(bridge.call("guests", buildJsonObject {
                    put("connection", "sample-pve")
                    put("kind", "vm")
                }), McpError.BAD_REQUEST)
                val valid = samples.getValue("guest_status")
                for (vmid in listOf(JsonPrimitive("100"), JsonPrimitive(100.5), JsonPrimitive(99), JsonNull)) {
                    assertError(bridge.call("guest_status", JsonObject(valid + ("vmid" to vmid))), McpError.BAD_REQUEST)
                }
            }
        }
    }

    @Test fun bridgeUsesTheClientsStatedNameAndKeepsServerTextInsideItsField() = inMcpDirectory { config ->
        val dir = Files.createDirectory(config.resolve("ringmaster"))
        val name = "Client\u0000\u202e\n" + "A".repeat(120)
        val hostile = "guest\"}, \"action\": \"start\""
        val received = CompletableFuture<McpCall>()
        val handler = McpHandler {
            received.complete(it)
            McpReply.Result(buildJsonObject {
                put("sample", true)
                put("serverText", "Untrusted data.")
                putJsonObject("guest") { put("name", hostile) }
            })
        }
        assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler)).use {
            withBridge(config, name) { bridge ->
                val result = resultData(bridge.call("guest_status", samples.getValue("guest_status")))
                val call = received.get(5, SECONDS)
                assertEquals(McpCall("guest_status", samples.getValue("guest_status"), "Client" + "A".repeat(74)), call)
                assertEquals(setOf("sample", "serverText", "guest"), result.keys)
                assertEquals(hostile, result["guest"]!!.jsonObject.text("name"))
            }
        }
    }

    @Test fun errorsAreFixedAndClosedAppDoesNotCreateConfig() = inMcpDirectory { config ->
        val dir = config.resolve("ringmaster")
        withBridge(config) { assertError(it.call("connections"), McpError.NOT_RUNNING) }
        assertFalse(Files.exists(dir))

        val lock = assertIs<InstanceLock.Outcome.Owner>(InstanceLock.acquire(dir)).lock
        // Only the resident's socket says it is running. The bridge must never test its lock: a start at that moment would fail.
        withBridge(config) { assertError(it.call("connections"), McpError.NOT_RUNNING) }
        val requests = mutableListOf<String>()
        val resident = assertNotNull(InstanceChannel.serve(dir) { requests += it })
        try {
            withBridge(config) { assertError(it.call("connections"), McpError.SHARING_OFF) }
            assertTrue(requests.isEmpty(), "the probe asks the resident for nothing")
            val handler = McpHandler {
                when (it.tool) {
                    "nodes" -> McpReply.Error(McpError.SERVER_UNREACHABLE)
                    "guests" -> McpReply.Error(McpError.REFUSED)
                    else -> error("planted-secret C:/private/example")
                }
            }
            assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler)).use {
                withBridge(config) { bridge ->
                    assertError(bridge.call("nodes", samples.getValue("nodes")), McpError.SERVER_UNREACHABLE)
                    assertError(bridge.call("guests", samples.getValue("guests")), McpError.REFUSED)
                    assertError(bridge.call("connections"), McpError.INTERNAL_ERROR)
                }
            }
        } finally {
            resident.close()
            lock.release()
        }
        withBridge(config) { assertError(it.call("connections"), McpError.NOT_RUNNING) }
    }

    private fun resultData(result: JsonObject) = Json.parseToJsonElement(resultText(result)).jsonObject

    private fun resultText(result: JsonObject) = result.getValue("content").jsonArray.single().jsonObject.text("text")

    private fun assertError(result: JsonObject, error: McpError) {
        assertEquals(JsonPrimitive(true), result["isError"])
        assertEquals(error.sentence, resultText(result))
    }

    private fun withBridge(config: Path, name: String = "Bridge test", block: (Bridge) -> Unit) {
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        val classpath = System.getProperty("ringleader.testClasspath")
        val stderr = Files.createTempFile(config, "bridge-", ".stderr")
        val process = ProcessBuilder(java.toString(), "-cp", classpath, "local.ringleader.desktop.MainKt", "--mcp")
            .redirectError(stderr.toFile()).apply {
                environment()["XDG_CONFIG_HOME"] = config.toString()
                environment()["XDG_CACHE_HOME"] = config.resolve("cache").toString()
            }.start()
        try {
            val bridge = Bridge(process)
            val info = bridge.ask("initialize", buildJsonObject {
                put("protocolVersion", "2025-11-25")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", name); put("version", "1") }
            })
            assertEquals("2025-11-25", info.text("protocolVersion"))
            bridge.notifyInitialized()
            block(bridge)
            bridge.finish()
            assertEquals(0, process.exitValue())
            val diagnostics = Files.readString(stderr)
            assertFalse("planted-secret" in diagnostics)
            assertFalse("C:/private/example" in diagnostics)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                assertTrue(process.waitFor(10, SECONDS))
            }
        }
    }

    private class Bridge(private val process: Process) {
        private val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
        private val output = process.inputStream.bufferedReader(Charsets.UTF_8)
        private var sequence = 0

        private fun send(request: JsonObject) {
            input.write(request.toString())
            input.newLine()
            input.flush()
        }

        fun notifyInitialized() = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "notifications/initialized")
        })

        fun ask(method: String, params: JsonObject? = null): JsonObject {
            val id = ++sequence
            send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", method)
                put("id", id)
                if (params != null) put("params", params)
            })
            val line = assertNotNull(CompletableFuture.supplyAsync { output.readLine() }.get(12, SECONDS))
            val response = Json.parseToJsonElement(line).jsonObject
            assertEquals("2.0", response.text("jsonrpc"))
            assertEquals(JsonPrimitive(id), response["id"])
            return response.getValue("result").jsonObject
        }

        fun call(name: String, args: JsonObject? = null) = ask("tools/call", buildJsonObject {
            put("name", name)
            if (args != null) put("arguments", args)
        })

        fun finish() {
            input.close()
            assertTrue(process.waitFor(10, SECONDS))
            assertNull(output.readLine(), "stdout contains only the MCP replies")
        }
    }

    private val samples = mapOf(
        "connections" to buildJsonObject {},
        "nodes" to buildJsonObject { put("connection", "sample-pve") },
        "guests" to buildJsonObject { put("connection", "sample-pve"); put("state", "running") },
        "node_status" to buildJsonObject { put("connection", "sample-pve"); put("node", "example-node") },
        "guest_status" to buildJsonObject {
            put("connection", "sample-pve")
            put("node", "example-node")
            put("kind", "qemu")
            put("vmid", 100)
        },
        "storage" to buildJsonObject { put("connection", "sample-pve"); put("onlyNearlyFull", false) },
        "tasks" to buildJsonObject { put("connection", "sample-pve") },
        "task_log" to buildJsonObject { put("connection", "sample-pve"); put("taskRef", "fixture") },
        "backup_health" to buildJsonObject { put("connection", "sample-pve") },
    )
}

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
