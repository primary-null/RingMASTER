package local.ringleader.desktop

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import local.ringleader.core.profileFile

/** The only adapter that depends on the MCP SDK. The resident speaks its own local protocol. */
internal object McpBridge {
    fun start() {
        val protocolOutput = System.out
        System.setOut(System.err)
        try {
            val dir = profileFile().parent
            serve(System.`in`, protocolOutput) { McpChannel.call(dir, it) }
        } catch (e: Exception) {
            System.err.println("RingMASTER MCP bridge stopped.")
        }
    }

    fun serve(input: InputStream, output: OutputStream, call: (McpCall) -> McpReply) = runBlocking {
        val closed = CompletableDeferred<Unit>()
        val transport = StdioServerTransport(input.asSource().buffered(), output.asSink().buffered())
        transport.onClose { closed.complete(Unit) }
        val server = Server(
            serverInfo = Implementation(name = "RingMASTER", version = AppVersion.value),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                    prompts = ServerCapabilities.Prompts(listChanged = false),
                ),
            ),
        )
        for (tool in McpTool.entries) {
            server.addTool(
                name = tool.id,
                description = tool.description,
                inputSchema = ToolSchema(properties = tool.properties, required = tool.required),
                toolAnnotations = ToolAnnotations(readOnlyHint = true, openWorldHint = false),
            ) { request ->
                val arguments = request.arguments ?: JsonObject(emptyMap())
                val result = if (tool.taskRead || tool.valid(arguments)) {
                    val client = server.sessions[sessionId]?.clientVersion?.name.orEmpty()
                    runInterruptible(Dispatchers.IO) { call(McpCall(tool.id, arguments, McpWire.cleanClientName(client))) }
                } else McpReply.Error(McpError.BAD_REQUEST)
                when (result) {
                    is McpReply.Result -> CallToolResult(content = listOf(TextContent(result.data.toString())), isError = false)
                    is McpReply.Error -> CallToolResult(content = listOf(TextContent(result.error.sentence)), isError = true)
                }
            }
        }
        registerMcpPrompts(server)
        try {
            server.createSession(transport)
            closed.await()
        } finally {
            server.close()
        }
    }
}
