package local.ringleader.desktop

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import local.ringleader.core.AI_SHARING_FILE
import local.ringleader.core.AiSharingDocument
import local.ringleader.core.AiSharingStore
import org.opentest4j.TestAbortedException

class McpChannelTest {
    @Test fun wrongTokenAndOversizedFrameNeverReachHandler() = inMcpDirectory { dir ->
        val invoked = AtomicBoolean()
        channel(dir, handler = { invoked.set(true); sample }, ioTimeout = 15_000).use {
            connect(dir).use { client ->
                val frame = McpWire.request("0".repeat(64), connections)
                send(client, frame)
                assertEquals(McpReply.Error(McpError.REFUSED), client.reply())
            }
            connect(dir).use { client ->
                client.write(ByteBuffer.allocate(4).putInt(McpWire.MAX_REQUEST + 1).flip())
                assertDropped(client)
            }
            assertFalse(invoked.get())
            assertEquals(sample, McpChannel.call(dir, connections))
        }
    }

    @Test fun invalidVersionToolArgumentsAndMalformedJsonAreRejectedBeforeDispatch() = inMcpDirectory { dir ->
        val invoked = AtomicBoolean()
        channel(dir, handler = { invoked.set(true); sample }).use {
            val base = request(dir)
            val badFrames = listOf(
                JsonObject(base + ("version" to JsonPrimitive(2))),
                JsonObject(base + ("tool" to JsonPrimitive("unknown"))),
                JsonObject(base + ("arguments" to JsonNull)),
                JsonObject(base + ("arguments" to buildJsonObject { put("invented", true) })),
                JsonObject(base + ("arguments" to buildJsonObject { put("vmid", "100") }) + ("tool" to JsonPrimitive("guest_status"))),
                JsonObject(base + ("extra" to JsonNull)),
            )
            badFrames.forEach { frame ->
                connect(dir).use { client ->
                    send(client, frame)
                    assertEquals(McpReply.Error(McpError.BAD_REQUEST), client.reply())
                }
            }
            connect(dir).use { client ->
                sendBytes(client, byteArrayOf(0xc3.toByte(), 0x28))
                assertEquals(McpReply.Error(McpError.BAD_REQUEST), client.reply())
            }
            assertFalse(invoked.get())
        }
    }

    @Test fun handlerFailureAndOversizedReplyBecomeFixedErrors() = inMcpDirectory { dir ->
        channel(dir, handler = { call ->
            if (call.clientName == "oversized") {
                McpReply.Result(buildJsonObject { put("data", "x".repeat(McpWire.MAX_REPLY)) })
            } else error("planted-secret in C:/private/example")
        }).use {
            assertEquals(McpReply.Error(McpError.INTERNAL_ERROR), McpChannel.call(dir, connections))
            connect(dir).use { client ->
                val oversized = JsonObject(request(dir) + ("client" to JsonPrimitive("oversized")))
                send(client, oversized)
                assertEquals(McpReply.Error(McpError.INTERNAL_ERROR), client.reply())
            }
            assertEquals(
                McpReply.Error(McpError.BAD_REQUEST),
                McpChannel.call(dir, connections.copy(arguments = buildJsonObject { put("data", "x".repeat(McpWire.MAX_REQUEST)) })),
            )
        }
    }

    @Test fun stalledClientDoesNotBlockAnotherCallAndCanFinishItsOwnFrame() = inMcpDirectory { dir ->
        val firstAccept = CountDownLatch(1)
        channel(dir, accept = { server -> server.accept().also { firstAccept.countDown() } }, ioTimeout = 15_000).use {
            connect(dir).use { stalled ->
                val body = McpWire.bytes(request(dir))
                stalled.write(ByteBuffer.allocate(4).putInt(body.size).flip())
                assertTrue(firstAccept.await(5, SECONDS))
                assertIs<McpReply.Result>(async { McpChannel.call(dir, connections) }.get(6, SECONDS))
                val rest = ByteBuffer.wrap(body)
                while (rest.hasRemaining()) stalled.write(rest)
                assertIs<McpReply.Result>(stalled.reply())
            }
        }
    }

    @Test fun incompleteFrameTimesOutAndTheListenerRecovers() = inMcpDirectory { dir ->
        channel(dir).use {
            connect(dir).use { stalled ->
                stalled.write(ByteBuffer.wrap(byteArrayOf(0)))
                assertDropped(stalled)
            }
            assertIs<McpReply.Result>(McpChannel.call(dir, connections))
        }
    }

    @Test fun excessClientIsClosedWhileAllSlotsAreBusy() = inMcpDirectory { dir ->
        val entered = CountDownLatch(McpChannel.MAX_CLIENTS)
        channel(dir, handler = { entered.countDown(); awaitCancellation() }, ioTimeout = 15_000).use {
            val clients = mutableListOf<SocketChannel>()
            try {
                repeat(McpChannel.MAX_CLIENTS) {
                    clients += connect(dir).also { send(it, request(dir)) }
                }
                assertTrue(entered.await(5, SECONDS))
                connect(dir).use(::assertDropped)
            } finally {
                clients.forEach(SocketChannel::close)
            }
        }
    }

    @Test fun acceptFailureDoesNotStopTheListener() = inMcpDirectory { dir ->
        val failed = AtomicBoolean()
        channel(dir, accept = { server ->
            if (failed.compareAndSet(false, true)) throw IOException("injected accept failure")
            server.accept()
        }).use {
            assertIs<McpReply.Result>(async { McpChannel.call(dir, connections) }.get(6, SECONDS))
            assertTrue(failed.get())
        }
    }

    @Test fun clientCloseFailureDoesNotStopTheListenerOrLeakSlots() = inMcpDirectory { dir ->
        val closed = CountDownLatch(1)
        channel(dir, closeClient = { client ->
            client.close()
            closed.countDown()
            throw IOException("injected close failure")
        }).use {
            assertIs<McpReply.Result>(async { McpChannel.call(dir, connections) }.get(6, SECONDS))
            assertTrue(closed.await(5, SECONDS))
            repeat(McpChannel.MAX_CLIENTS) {
                assertIs<McpReply.Result>(async { McpChannel.call(dir, connections) }.get(6, SECONDS))
            }
        }
    }

    @Test fun peerDisconnectCancelsTheTool() = inMcpDirectory { dir ->
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        channel(dir, handler = waitingHandler(entered, cancelled)).use {
            connect(dir).use { client ->
                send(client, request(dir))
                assertTrue(entered.await(5, SECONDS))
            }
            assertTrue(cancelled.await(5, SECONDS))
        }
    }

    @Test fun toolMayTakeLongerThanSocketIoAndWriteHasItsOwnDeadline() = inMcpDirectory { dir ->
        val entered = CountDownLatch(1)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        channel(dir, handler = {
            entered.countDown()
            release.await()
            sample
        }).use {
            val reply = async { McpChannel.call(dir, connections) }
            assertTrue(entered.await(5, SECONDS))
            // Two expired read attempts leave the original tool waiting longer than a bridge I/O timeout.
            repeat(2) { connect(dir).use(::assertDropped) }
            assertFalse(reply.isDone)
            release.complete(Unit)
            assertEquals(sample, reply.get(5, SECONDS))
        }

        val address = UnixDomainSocketAddress.of(dir.resolve("write.sock"))
        ServerSocketChannel.open(UNIX).use { server ->
            server.bind(address)
            SocketChannel.open(UNIX).use { stalled ->
                stalled.connect(address)
                server.accept().use { sender ->
                    sender.configureBlocking(false)
                    Selector.open().use { selector ->
                        async {
                            assertFailsWith<SocketTimeoutException> { McpSocket(sender, selector).write(ByteArray(16 * 1024 * 1024), 400) }
                        }.get(5, SECONDS)
                    }
                }
            }
        }
        Files.deleteIfExists(dir.resolve("write.sock"))
    }

    @Test fun disconnectAllClosesEveryCallAndReplacesTheOwnerOnlyToken() = inMcpDirectory { dir ->
        val entered = CountDownLatch(2)
        val cancelled = CountDownLatch(2)
        channel(dir, handler = { call ->
            if (call.clientName == "hold") waitingHandler(entered, cancelled).call(call) else sample
        }).use { channel ->
            val old = request(dir)
            assertPrivateToken(dir)
            connect(dir).use { first ->
                connect(dir).use { second ->
                    val hold = JsonObject(old + ("client" to JsonPrimitive("hold")))
                    send(first, hold)
                    send(second, hold)
                    assertTrue(entered.await(5, SECONDS))
                    assertTrue(channel.disconnectAll())
                    assertTrue(cancelled.await(5, SECONDS))
                    assertDropped(first)
                    assertDropped(second)
                }
            }
            assertFalse(old["token"] == request(dir)["token"], "The token must be different")
            assertPrivateToken(dir)
            connect(dir).use { client ->
                send(client, old)
                assertEquals(McpReply.Error(McpError.REFUSED), client.reply())
            }
            assertEquals(sample, McpChannel.call(dir, connections))
        }
    }

    @Test fun closeFinishesEarlyEvenWhenCancellationCleanupIsStillRunning() = inMcpDirectory { dir ->
        val entered = CountDownLatch(1)
        val cancelling = CountDownLatch(1)
        val allowCancellationToFinish = CountDownLatch(1)
        channel(dir, handler = {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    cancelling.countDown()
                    allowCancellationToFinish.await(10, SECONDS)
                }
                entered.countDown()
            }
        }).use { channel ->
            connect(dir).use { client ->
                send(client, request(dir))
                assertTrue(entered.await(5, SECONDS))
                try {
                    val closed = CompletableFuture<Unit>()
                    Thread { channel.close(); closed.complete(Unit) }.apply { isDaemon = true; start() }
                    closed.get(McpChannel.CLOSE_LIMIT_MS / 2, MILLISECONDS)
                    assertTrue(cancelling.await(5, SECONDS))
                    assertDropped(client)
                    assertNoEndpoints(dir)
                } finally {
                    allowCancellationToFinish.countDown()
                }
            }
        }
    }

    @Test fun interruptionWhileClosingStillCleansFilesAndRestoresInterrupt() = inMcpDirectory { dir ->
        val accepting = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        channel(dir, accept = {
            accepting.countDown()
            try {
                CountDownLatch(1).await()
            } catch (_: InterruptedException) {
                closing.countDown()
                release.await(10, SECONDS)
            }
            throw IOException("injected listener shutdown")
        }).use { channel ->
            assertTrue(accepting.await(5, SECONDS))
            val interrupted = CompletableFuture<Boolean>()
            val closer = Thread { channel.close(); interrupted.complete(Thread.currentThread().isInterrupted) }
                .apply { isDaemon = true; start() }
            try {
                assertTrue(closing.await(5, SECONDS))
                closer.interrupt()
                assertTrue(interrupted.get(5, SECONDS))
                assertNoEndpoints(dir)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun offByDefaultSweepsStaleEndpointsAndLeavesOtherFiles() = inMcpDirectory { dir ->
        val normal = Files.writeString(dir.resolve("settings.txt"), "config")
        val sharingFile = dir.resolve(AI_SHARING_FILE)
        val cases = listOf<String?>(
            null,
            """{"version":1,"enabled":false,"connections":[]}""",
            "{corrupt json",
            """{"version":2,"enabled":true,"connections":[]}""",
        )
        for (payload in cases) {
            if (payload == null) Files.deleteIfExists(sharingFile) else Files.writeString(sharingFile, payload)
            staleFiles(dir)
            assertNull(McpChannel.startIfEnabled(dir))
            assertNoEndpoints(dir)
            assertFalse(Files.exists(dir.resolve(".mcp-remnant.tmp")))
            assertTrue(Files.exists(normal))
        }
        Files.deleteIfExists(sharingFile)
        AiSharingStore(sharingFile).save(AiSharingDocument(enabled = true))
        assertNotNull(McpChannel.startIfEnabled(dir, handler = SampleMcpHandler)).use {
            assertIs<McpReply.Result>(McpChannel.call(dir, connections))
        }
    }

    @Test fun endpointAndAiFilesAreExcludedFromConfigBackups() = inMcpDirectory { dir ->
        // A regular-file socket remnant would be copied by ConfigGuard without the endpoint rule.
        staleFiles(dir)
        Files.writeString(dir.resolve(AI_SHARING_FILE), """{"version":1,"enabled":true,"connections":[]}""")
        Files.writeString(dir.resolve(local.ringleader.core.AI_ACTIVITY_FILE), """{"version":1,"entries":[]}""")
        Files.writeString(dir.resolve(".ai-sharing-123.tmp"), "temp")
        Files.writeString(dir.resolve(".ai-activity-123.tmp"), "temp")
        Files.writeString(dir.resolve("settings.txt"), "config")
        val backup = assertNotNull(ConfigGuard(dir).backupNow("mcp-test"))
        assertEquals("config", Files.readString(backup.resolve("settings.txt")))
        assertNoEndpoints(backup)
        assertFalse(Files.exists(backup.resolve(".mcp-remnant.tmp")))
        assertFalse(Files.exists(backup.resolve(AI_SHARING_FILE)))
        assertFalse(Files.exists(backup.resolve(local.ringleader.core.AI_ACTIVITY_FILE)))
        assertFalse(Files.exists(backup.resolve(".ai-sharing-123.tmp")))
        assertFalse(Files.exists(backup.resolve(".ai-activity-123.tmp")))
    }

    @Test fun refusesSymlinkedDirectoryWithoutDeletingItsTargetFiles() = inMcpDirectory { dir ->
        val target = Files.createDirectory(dir.resolve("target"))
        staleFiles(target)
        val alias = symlink(dir.resolve("alias"), target)
        assertEquals(McpReply.Error(McpError.REFUSED), McpChannel.call(alias, connections))
        assertNull(McpChannel.startIfEnabled(alias, enabled = false))
        assertTrue(Files.exists(target.resolve(McpChannel.TOKEN)))
        assertTrue(Files.exists(target.resolve(McpChannel.SOCKET)))
        assertTrue(Files.exists(target.resolve(".mcp-remnant.tmp")))
    }

    @Test fun aLinkedParentFolderIsAllowed() = inMcpDirectory { dir ->
        val real = Files.createDirectory(dir.resolve("real"))
        Files.createDirectory(real.resolve("config"))
        val config = symlink(dir.resolve("alias"), real).resolve("config")
        channel(config).use { assertIs<McpReply.Result>(McpChannel.call(config, connections)) }
    }

    @Test fun refusesSymlinkedSocketWithoutConnecting() = inMcpDirectory { dir ->
        val target = Files.createDirectory(dir.resolve("target"))
        channel(target).use {
            symlink(dir.resolve(McpChannel.SOCKET), target.resolve(McpChannel.SOCKET))
            Files.copy(target.resolve(McpChannel.TOKEN), dir.resolve(McpChannel.TOKEN))
            assertEquals(McpReply.Error(McpError.REFUSED), McpChannel.call(dir, connections))
            assertIs<McpReply.Result>(McpChannel.call(target, connections))
        }
    }

    @Test fun longSocketPathFailsWithoutLeavingFilesOrReturningThePath() = inMcpDirectory { dir ->
        val long = Files.createDirectory(dir.resolve("long".repeat(30)))
        staleFiles(long)
        assertIs<McpReply.Error>(McpChannel.call(long, connections))
        assertNull(McpChannel.startIfEnabled(long, enabled = true, handler = SampleMcpHandler))
        assertNoEndpoints(long)
        assertFalse(Files.exists(long.resolve(".mcp-remnant.tmp")))
    }

    private fun assertPrivateToken(dir: Path) {
        val file = dir.resolve(McpChannel.TOKEN)
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))
        } else {
            val entry = Files.getFileAttributeView(file, AclFileAttributeView::class.java, NOFOLLOW_LINKS).acl.single()
            val owner = Files.getOwner(file, NOFOLLOW_LINKS)
            val expected = if (owner is GroupPrincipal) {
                file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            } else owner
            assertEquals(expected, entry.principal())
            assertEquals(AclEntryType.ALLOW, entry.type())
        }
    }

    private fun symlink(link: Path, target: Path): Path = try {
        Files.createSymbolicLink(link, target)
    } catch (failure: IOException) {
        throw TestAbortedException("This filesystem or account cannot create symlinks", failure)
    } catch (failure: UnsupportedOperationException) {
        throw TestAbortedException("This filesystem does not support symlinks", failure)
    }

    private fun waitingHandler(entered: CountDownLatch, cancelled: CountDownLatch) = McpHandler {
        try {
            entered.countDown()
            awaitCancellation()
        } finally {
            cancelled.countDown()
        }
    }

    private fun channel(
        dir: Path,
        handler: McpHandler = SampleMcpHandler,
        accept: (ServerSocketChannel) -> SocketChannel = { it.accept() },
        ioTimeout: Long = McpWire.IO_TIMEOUT_MS,
        closeClient: (SocketChannel) -> Unit = SocketChannel::close,
    ) = assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler, accept, ioTimeout, closeClient))

    private fun request(dir: Path) = McpWire.request(Files.readString(dir.resolve(McpChannel.TOKEN)), connections)

    private fun connect(dir: Path) = SocketChannel.open(UNIX).apply {
        connect(UnixDomainSocketAddress.of(dir.resolve(McpChannel.SOCKET)))
    }

    private fun send(client: SocketChannel, frame: JsonObject) = sendBytes(client, McpWire.bytes(frame))

    private fun sendBytes(client: SocketChannel, bytes: ByteArray) {
        val frame = ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).flip()
        while (frame.hasRemaining()) client.write(frame)
    }

    private fun SocketChannel.reply(): McpReply? = async {
        configureBlocking(false)
        Selector.open().use { selector -> McpSocket(this, selector).read(McpWire.MAX_REPLY, 5000)?.let(McpWire::decodeReply) }
    }.get(6, SECONDS)

    private fun assertDropped(client: SocketChannel) {
        val count = async {
            try {
                client.read(ByteBuffer.allocate(1))
            } catch (_: IOException) {
                -1
            }
        }
        assertEquals(-1, count.get(6, SECONDS))
    }

    private fun assertNoEndpoints(dir: Path) {
        assertFalse(Files.exists(dir.resolve(McpChannel.SOCKET), NOFOLLOW_LINKS))
        assertFalse(Files.exists(dir.resolve(McpChannel.TOKEN), NOFOLLOW_LINKS))
    }

    private fun staleFiles(dir: Path) {
        listOf(McpChannel.SOCKET, McpChannel.TOKEN, ".mcp-remnant.tmp").forEach { Files.writeString(dir.resolve(it), "stale") }
    }

    private fun <T> async(run: () -> T) = CompletableFuture.supplyAsync(run)

    private val connections = McpCall("connections", JsonObject(emptyMap()), "channel-test")
    private val sample = McpReply.Result(buildJsonObject { put("sample", true) })
}

@OptIn(ExperimentalPathApi::class)
internal fun inMcpDirectory(test: (Path) -> Unit) {
    // Some test workers have long temporary paths, which would exceed the UNIX socket address limit.
    val base = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
    val dir = Files.createTempDirectory(base, "rm")
    try {
        test(dir)
    } finally {
        // Windows refuses to delete a file that a background writer, such as the activity log, still has open.
        for (attempt in 1..50) {
            try {
                dir.deleteRecursively()
                break
            } catch (busy: java.nio.file.FileSystemException) {
                if (attempt == 50) throw busy
                Thread.sleep(100)
            }
        }
    }
}
