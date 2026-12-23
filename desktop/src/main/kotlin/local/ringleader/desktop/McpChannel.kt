package local.ringleader.desktop

import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import local.ringleader.core.AiSharingStore
import local.ringleader.core.grantOwnerOnly
import local.ringleader.core.restrictToCurrentUser
import local.ringleader.core.writeOwnerOnlyText
import local.ringleader.desktop.McpWire.string

/** The instance lock owner serves one authenticated request per local connection. */
internal class McpChannel private constructor(
    private val server: ServerSocketChannel,
    private val dir: Path,
    private var token: String?,
    private val handler: McpHandler,
    private val accept: (ServerSocketChannel) -> SocketChannel,
    private val ioTimeout: Long,
    private val closeClient: (SocketChannel) -> Unit,
) : AutoCloseable {
    private val state = Any()
    private val clients = mutableSetOf<Client>()
    private var closed = false
    private val calls = Dispatchers.IO.limitedParallelism(MAX_CLIENTS)
    private val listener = daemon("ringmaster-mcp", ::serve).apply { start() }

    private fun serve() {
        while (server.isOpen) {
            val socket = try {
                accept(server)
            } catch (_: IOException) {
                if (!server.isOpen) break
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            synchronized(state) {
                if (closed || clients.size == MAX_CLIENTS) closeQuietly { closeClient(socket) }
                else Client(socket, token).also { clients.add(it); it.thread.start() }
            }
        }
    }

    private inner class Client(private val socket: SocketChannel, private val acceptedToken: String?) {
        private val scope = CoroutineScope(SupervisorJob() + calls)
        @Volatile private var stopped = false
        val thread = daemon("ringmaster-mcp-client", ::serveOne)

        fun stop() {
            stopped = true
            thread.interrupt()
            closeQuietly { closeClient(socket) }
        }

        private fun serveOne() {
            try {
                socket.configureBlocking(false)
                Selector.open().use { selector ->
                    val peer = McpSocket(socket, selector)
                    val frame = peer.read(McpWire.MAX_REQUEST, ioTimeout)
                    val reply = dispatch(peer, frame) ?: return
                    val bytes = McpWire.bytes(McpWire.reply(reply))
                    val bounded = if (bytes.size <= McpWire.MAX_REPLY) bytes else errorBytes
                    peer.write(bounded, ioTimeout, (reply as? McpReply.Result)?.guardWrite)
                }
            } catch (_: IOException) {
                // A slow or disconnected client does not affect the listener.
            } catch (_: CancellationException) {
                // This reply is no longer needed.
            } catch (_: java.nio.channels.CancelledKeyException) {
                // The socket was closed by Disconnect AI or Quit.
            } finally {
                scope.cancel()
                closeQuietly { closeClient(socket) }
                synchronized(state) { clients.remove(this) }
            }
        }

        private fun dispatch(peer: McpSocket, frame: JsonObject?): McpReply? {
            val expected = acceptedToken ?: return McpReply.Error(McpError.SHARING_OFF)
            if (frame == null || !McpWire.versionMatches(frame) || frame.keys != requestFields) return badRequest
            val presented = frame.string("token") ?: return badRequest
            if (!MessageDigest.isEqual(expected.encodeToByteArray(), presented.encodeToByteArray())) return McpReply.Error(McpError.REFUSED)
            val tool = frame.string("tool")?.let(McpTool::find) ?: return badRequest
            val args = frame["arguments"] as? JsonObject ?: return badRequest
            val client = frame.string("client") ?: return badRequest
            if (!tool.taskRead && !tool.valid(args)) return badRequest

            val result = scope.async {
                if (stopped) throw CancellationException()
                try {
                    handler.call(McpCall(tool.id, args, McpWire.cleanClientName(client)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    McpReply.Error(McpError.INTERNAL_ERROR)
                }
            }
            result.invokeOnCompletion { peer.wake() }
            if (!peer.waitForCall { result.isCompleted }) return null
            return runBlocking { result.await() }
        }
    }

    /** End all current connections and invalidate tokens already read by bridges. */
    fun disconnectAll(): Boolean = synchronized(state) {
        if (closed) return false
        clients.forEach(Client::stop)
        token = try {
            publishToken(dir)
        } catch (failure: Exception) {
            delete(dir.resolve(TOKEN))
            null
        }
        token != null
    }

    @Synchronized override fun close() {
        synchronized(state) {
            if (closed) return
            closed = true
            clients.forEach(Client::stop)
        }
        var interrupted = Thread.interrupted()
        try {
            closeQuietly { server.close() }
            listener.interrupt()
            listener.join(CLOSE_LIMIT_MS)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            clean(dir)
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        internal const val SOCKET = "mcp.sock"
        internal const val TOKEN = "mcp.token"
        internal const val MAX_CLIENTS = 4
        internal const val CLOSE_LIMIT_MS = 2000L
        private const val TOKEN_SIZE = 64
        private val badRequest = McpReply.Error(McpError.BAD_REQUEST)
        private val errorBytes = McpWire.bytes(McpWire.reply(McpReply.Error(McpError.INTERNAL_ERROR)))
        private val requestFields = setOf("version", "token", "tool", "arguments", "client")

        // The resident calls this only after acquiring InstanceLock.
        fun startIfEnabled(
            dir: Path,
            enabled: Boolean = AiSharingStore.isEnabledIn(dir),
            handler: McpHandler = McpHandler { McpReply.Error(McpError.SHARING_OFF) },
            accept: (ServerSocketChannel) -> SocketChannel = { it.accept() },
            ioTimeout: Long = McpWire.IO_TIMEOUT_MS,
            closeClient: (SocketChannel) -> Unit = SocketChannel::close,
        ): McpChannel? {
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
            clean(dir)
            if (!enabled) return null
            var server: ServerSocketChannel? = null
            try {
                val socket = dir.resolve(SOCKET)
                server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                server.bind(UnixDomainSocketAddress.of(socket))
                grantOwnerOnly(socket)
                return McpChannel(server, dir, publishToken(dir), handler, accept, ioTimeout, closeClient)
            } catch (failure: Exception) {
                closeQuietly { server?.close() }
                clean(dir)
                System.err.println("RingMASTER MCP could not start.")
                return null
            }
        }

        fun call(dir: Path, call: McpCall): McpReply {
            val socket = dir.resolve(SOCKET)
            val tokenFile = dir.resolve(TOKEN)
            return try {
                if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(socket) || Files.isSymbolicLink(tokenFile)) {
                    return McpReply.Error(McpError.REFUSED)
                }
                if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return McpReply.Error(McpError.NOT_RUNNING)
                if (!Files.exists(socket, NOFOLLOW_LINKS) || !Files.exists(tokenFile, NOFOLLOW_LINKS)) return unavailable(dir)
                if (!Files.isRegularFile(tokenFile, NOFOLLOW_LINKS)) return McpReply.Error(McpError.REFUSED)
                val token = Files.newInputStream(tokenFile, NOFOLLOW_LINKS).use { it.readNBytes(TOKEN_SIZE + 1) }
                val tokenText = token.toString(Charsets.US_ASCII)
                if (token.size != TOKEN_SIZE || !tokenText.all { it in "0123456789abcdef" }) return McpReply.Error(McpError.REFUSED)
                val request = McpWire.bytes(McpWire.request(tokenText, call))
                if (request.size > McpWire.MAX_REQUEST) return badRequest

                SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                    client.configureBlocking(false)
                    Selector.open().use { selector ->
                        val peer = McpSocket(client, selector)
                        peer.connect(UnixDomainSocketAddress.of(socket), McpWire.IO_TIMEOUT_MS)
                        peer.write(request, McpWire.IO_TIMEOUT_MS)
                        peer.read(McpWire.MAX_REPLY)?.let(McpWire::decodeReply) ?: McpReply.Error(McpError.INTERNAL_ERROR)
                    }
                }
            } catch (_: java.net.ConnectException) {
                if (residentRunning(dir)) McpReply.Error(McpError.REFUSED) else McpReply.Error(McpError.NOT_RUNNING)
            } catch (_: java.io.EOFException) {
                McpReply.Error(McpError.REFUSED)
            } catch (_: IOException) {
                McpReply.Error(McpError.INTERNAL_ERROR)
            } catch (_: UnsupportedOperationException) {
                McpReply.Error(McpError.REFUSED)
            } catch (_: SecurityException) {
                McpReply.Error(McpError.REFUSED)
            }
        }

        private fun unavailable(dir: Path) =
            McpReply.Error(if (residentRunning(dir)) McpError.SHARING_OFF else McpError.NOT_RUNNING)

        /**
         * Connects to the resident's own socket and leaves. Testing `instance.lock` instead would hold that lock for a moment,
         * and a RingMASTER starting right then would take it for a second running copy and quit.
         */
        private fun residentRunning(dir: Path): Boolean = try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(UnixDomainSocketAddress.of(dir.resolve("instance.sock"))) }
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }

        private fun publishToken(dir: Path): String {
            val token = HexFormat.of().formatHex(ByteArray(TOKEN_SIZE / 2).also(SecureRandom()::nextBytes))
            val temp = Files.createTempFile(dir, ".mcp-", ".tmp")
            try {
                if ("posix" in temp.fileSystem.supportedFileAttributeViews()) writeOwnerOnlyText(temp, token)
                else {
                    check(restrictToCurrentUser(temp))
                    Files.writeString(temp, token)
                }
                Files.move(temp, dir.resolve(TOKEN), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
            return token
        }

        private fun clean(dir: Path) {
            delete(dir.resolve(SOCKET))
            delete(dir.resolve(TOKEN))
            try {
                Files.newDirectoryStream(dir, ".mcp-*.tmp").use { entries -> entries.forEach(::delete) }
            } catch (_: IOException) {
                // An endpoint that cannot be removed must not prevent the other removals.
            }
        }

        private fun delete(path: Path) {
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
                // Deletion is best effort when the filesystem refuses it.
            }
        }

        fun isEndpoint(name: String) = name == SOCKET || name == TOKEN || name.startsWith(".mcp-") && name.endsWith(".tmp")

        private fun closeQuietly(close: () -> Unit) {
            try {
                close()
            } catch (_: IOException) {
                // Closing one socket must not stop the listener or skip cleanup.
            }
        }

        private fun daemon(name: String, run: () -> Unit) = Thread(run, name).apply { isDaemon = true }
    }
}
