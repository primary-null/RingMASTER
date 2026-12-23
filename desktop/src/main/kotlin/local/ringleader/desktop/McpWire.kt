package local.ringleader.desktop

import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*

internal enum class McpError(val code: String, val sentence: String) {
    NOT_RUNNING("not_running", "RingMASTER is not running. Open it and try again."),
    SHARING_OFF("sharing_off", "RingMASTER AI sharing is off."),
    NOT_SHARED("not_shared", "This connection is not shared with AI apps."),
    NEEDS_ATTENTION("needs_attention", "This connection needs attention. Open Settings > AI apps in RingMASTER."),
    CERTIFICATE_PROBLEM("certificate_problem", "The server certificate does not match what RingMASTER trusts."),
    NOT_FOUND("not_found", "The requested node or guest was not found."),
    ANSWER_NOT_UNDERSTOOD("answer_not_understood", "The server returned an answer that could not be understood."),
    TIMED_OUT("timed_out", "The server took too long to answer."),
    REFUSED("refused", "RingMASTER refused the AI request."),
    DIRECT_PVE_ONLY("direct_pve_only", "This tool is for a direct Proxmox VE connection only."),
    TASK_NOT_FOUND("task_not_found", "The task reference is unknown or expired, or the task could not be found."),
    SERVER_UNREACHABLE("server_unreachable", "RingMASTER could not reach the server."),
    BAD_REQUEST("bad_request", "RingMASTER received an invalid tool request."),
    INTERNAL_ERROR("internal_error", "RingMASTER could not complete the tool request."),
}

internal sealed interface McpReply {
    data class Result(val data: JsonObject, val guardWrite: ((() -> Int) -> Int?)? = null) : McpReply
    data class Error(val error: McpError) : McpReply
}

internal data class McpCall(val tool: String, val arguments: JsonObject, val clientName: String)

internal fun interface McpHandler {
    suspend fun call(request: McpCall): McpReply
}

internal object McpWire {
    const val MAX_REQUEST = 8 * 1024
    const val MAX_REPLY = 256 * 1024
    const val IO_TIMEOUT_MS = 2000L
    const val VERSION = 1
    const val CLIENT_NAME_LIMIT = 80

    fun cleanClientName(name: String): String = name.codePoints()
        .filter { !Character.isISOControl(it) && Character.getType(it) !in hiddenTypes }
        .limit(CLIENT_NAME_LIMIT.toLong()).toArray().let { String(it, 0, it.size).trim() }

    private val hiddenTypes = setOf(
        Character.FORMAT.toInt(), Character.SURROGATE.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
    )

    fun request(token: String, call: McpCall): JsonObject = buildJsonObject {
        put("version", VERSION)
        put("token", token)
        put("tool", call.tool)
        put("arguments", call.arguments)
        put("client", cleanClientName(call.clientName))
    }

    fun reply(reply: McpReply): JsonObject = buildJsonObject {
        put("version", VERSION)
        when (reply) {
            is McpReply.Result -> put("result", reply.data)
            is McpReply.Error -> put("error", reply.error.code)
        }
    }

    fun decodeReply(frame: JsonObject): McpReply? {
        if (!versionMatches(frame)) return null
        if (frame.keys == setOf("version", "result")) return (frame["result"] as? JsonObject)?.let { McpReply.Result(it) }
        if (frame.keys != setOf("version", "error")) return null
        return McpError.entries.firstOrNull { it.code == frame.string("error") }?.let { McpReply.Error(it) }
    }

    fun versionMatches(frame: JsonObject) = frame["version"] == JsonPrimitive(VERSION)
    fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun bytes(frame: JsonObject) = frame.toString().encodeToByteArray()
}

internal class McpSocket(private val channel: SocketChannel, private val selector: Selector) {
    private val key = channel.register(selector, 0)

    fun connect(address: java.net.UnixDomainSocketAddress, timeout: Long) {
        val until = deadline(timeout)
        if (!channel.connect(address)) {
            while (!channel.finishConnect()) await(SelectionKey.OP_CONNECT, until)
        }
    }

    fun read(max: Int, timeout: Long? = null): JsonObject? {
        val size = ByteBuffer.allocate(Int.SIZE_BYTES)
        // A tool call owns its own deadline. Start the reply I/O clock when the first byte arrives.
        val until = if (timeout == null) {
            fill(size.limit(1), null)
            size.limit(Int.SIZE_BYTES)
            deadline(McpWire.IO_TIMEOUT_MS)
        } else deadline(timeout)
        fill(size, until)
        val length = size.getInt(0)
        if (length !in 1..max) throw IOException("Invalid frame length")
        val body = ByteBuffer.allocate(length)
        fill(body, until)
        return try {
            Json.parseToJsonElement(body.array().decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    fun write(bytes: ByteArray, timeout: Long, guardWrite: ((() -> Int) -> Int?)? = null) {
        val frame = ByteBuffer.allocate(Int.SIZE_BYTES + bytes.size).putInt(bytes.size).put(bytes).flip()
        val until = deadline(timeout)
        while (frame.hasRemaining()) {
            val written = if (guardWrite == null) channel.write(frame)
                else guardWrite { channel.write(frame) } ?: throw kotlinx.coroutines.CancellationException("Sharing changed.")
            if (written == 0) await(SelectionKey.OP_WRITE, until)
        }
    }

    fun wake() { selector.wakeup() }

    // No further client bytes are allowed after the request. EOF or another byte ends the call.
    fun waitForCall(complete: () -> Boolean): Boolean {
        key.interestOps(SelectionKey.OP_READ)
        val extra = ByteBuffer.allocate(1)
        while (channel.read(extra) == 0) {
            if (complete()) return true
            select(null)
        }
        return false
    }

    private fun fill(buffer: ByteBuffer, until: Long?) {
        while (buffer.hasRemaining()) {
            when (channel.read(buffer)) {
                -1 -> throw EOFException()
                0 -> await(SelectionKey.OP_READ, until)
            }
        }
    }

    private fun await(operation: Int, until: Long?) {
        key.interestOps(operation)
        select(until)
    }

    private fun select(until: Long?) {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        if (until == null) selector.select()
        else {
            val remaining = until - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException()
            selector.select(maxOf(1, TimeUnit.NANOSECONDS.toMillis(remaining)))
        }
        selector.selectedKeys().clear()
    }

    private fun deadline(timeout: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
}
