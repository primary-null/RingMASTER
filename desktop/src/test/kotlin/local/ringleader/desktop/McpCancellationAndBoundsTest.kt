package local.ringleader.desktop

import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import local.ringleader.core.AI_ACTIVITY_FILE
import local.ringleader.core.AI_INVENTORY_ROW_LIMIT
import local.ringleader.core.AI_NAME_MAX_LENGTH
import local.ringleader.core.AiActivityLog
import local.ringleader.core.AiActivityOutcome
import local.ringleader.core.AiActivityStore
import local.ringleader.core.AiGuestDetail
import local.ringleader.core.AiGuestFilters
import local.ringleader.core.AiGuestKind
import local.ringleader.core.AiGuestList
import local.ringleader.core.AiGuestState
import local.ringleader.core.AiGuestSummary
import local.ringleader.core.AiInventoryFailure
import local.ringleader.core.AiInventoryResult
import local.ringleader.core.AiInventoryService
import local.ringleader.core.AiNodeList
import local.ringleader.core.AiNodeSummary
import local.ringleader.core.AiShareOutcome
import local.ringleader.core.AiSharingService
import local.ringleader.core.AiSharingStore
import local.ringleader.core.Connection
import local.ringleader.core.ConnectionProfile
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.LiveAiInventoryService
import local.ringleader.core.LiveReadOnlyTokenGateway
import local.ringleader.core.PDM_KIND
import local.ringleader.core.ReadOnlyPermissionsVerdict
import local.ringleader.core.ReadOnlyTokenGateway

class McpCancellationAndBoundsTest {
    private val idA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa").toString()
    private val idB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb").toString()
    private val fixedNow = Instant.parse("2026-12-13T12:00:00Z")
    private val loginToken = "ops@pve!desk"
    private val aiToken = "ai-reader@pve!mcp"
    private val aiSecret = "cancel-test-ai-secret"

    private fun pvePermissions() = """{"data":{"/":{"VM.Audit":1,"Sys.Audit":1}}}"""
    private fun pveResources(node: String) = """{"data":[{"type":"node","node":"$node","status":"online"}]}"""

    @Test fun disconnectAiSwitchOffQuitAndPeerCloseEndCallInProgressAndCloseSocket() = inMcpDirectory { dir ->
        val cases = listOf("disconnect", "switchOff", "quit", "peerClose")
        for (mode in cases) {
            val subDir = Files.createDirectory(dir.resolve(mode))
            val arrived = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            FakeHttpsFixture(McpTlsFixture.primary, { req ->
                when (req.target) {
                    "/api2/json/access/permissions" -> FakeHttpReply(body = pvePermissions())
                    "/api2/json/cluster/resources" -> {
                        arrived.countDown()
                        releaseServer.await(15, SECONDS)
                        FakeHttpReply(body = pveResources("pve-1"))
                    }
                    else -> FakeHttpReply(404)
                }
            }).use { server ->
                val profile = ConnectionProfile(idA, "Server $mode", DIRECT_PVE_KIND, server.address, loginToken, server.pin)
                val vault = McpFakeVault()
                val sharing = AiSharingService(
                    store = AiSharingStore(AiSharingStore.inDirectory(subDir)),
                    vault = vault,
                    gateway = LiveReadOnlyTokenGateway(3_000, 5_000),
                    profiles = { listOf(profile) },
                    io = Dispatchers.IO,
                )
                runBlocking {
                    assertIs<AiShareOutcome.Shared>(sharing.share(profile, aiToken, aiSecret.toCharArray()))
                    assertTrue(sharing.setEnabled(true).isSuccess)
                }
                val activity = AiActivityLog(AiActivityStore(AiActivityStore.inDirectory(subDir)), logScope, coalesceMs = 0L)
                val owner = assertIs<InstanceLock.Outcome.Owner>(InstanceLock.acquire(subDir))
                val runtime = ResidentRuntime(
                    engine = null,
                    engineProblem = null,
                    lock = owner.lock,
                    engineScope = null,
                    preferences = MotionPreferences(subDir.resolve("motion.txt")),
                    trayFactory = { _, _, _ -> noopTray() },
                    aiSharing = sharing,
                    aiActivity = activity,
                    aiInventory = LiveAiInventoryService(3_000, 15_000, { fixedNow }),
                )
                sharing.onEnabledChanged = { on -> runtime.syncMcpChannel(on) }
                val exited = CountDownLatch(1)
                runtime.attach { exited.countDown() }
                runtime.serve(subDir)
                try {
                    val callArgs = buildJsonObject { put("connection", idA) }
                    val request = McpCall("nodes", callArgs, "CancelApp")
                    if (mode == "peerClose") {
                        val token = Files.readString(subDir.resolve(McpChannel.TOKEN))
                        val rawFrame = McpWire.bytes(McpWire.request(token, request))
                        SocketChannel.open(UNIX).use { client ->
                            client.connect(UnixDomainSocketAddress.of(subDir.resolve(McpChannel.SOCKET)))
                            val buf = ByteBuffer.allocate(4 + rawFrame.size).putInt(rawFrame.size).put(rawFrame).flip()
                            while (buf.hasRemaining()) client.write(buf)
                            assertTrue(arrived.await(5, SECONDS), "Request must reach fake server ($mode)")
                        }
                        // Wait for activity log to record Cancelled (no sleep: await state flow).
                        runBlocking {
                            kotlinx.coroutines.withTimeout(5_000) {
                                while (activity.state.value.entries.none { it.outcome == AiActivityOutcome.Cancelled }) {
                                    kotlinx.coroutines.yield()
                                }
                            }
                        }
                    } else {
                        val replyFuture = CompletableFuture.supplyAsync { McpChannel.call(subDir, request) }
                        assertTrue(arrived.await(5, SECONDS), "Request must reach fake server ($mode)")
                        val startedCancelAt = System.nanoTime()
                        when (mode) {
                            "disconnect" -> runBlocking {
                                AiSharingController(sharing, runtime::disconnectMcp, activity = activity).disconnectAi()
                            }
                            "switchOff" -> runBlocking { sharing.setEnabled(false) }
                            "quit" -> runtime.quit()
                        }
                        val reply = replyFuture.get(5, SECONDS)
                        val elapsedMs = MILLISECONDS.convert(System.nanoTime() - startedCancelAt, java.util.concurrent.TimeUnit.NANOSECONDS)
                        assertIs<McpReply.Error>(reply, "Cancelled call must return no data ($mode)")
                        assertTrue(elapsedMs < 3_000L, "Cancellation must end call promptly ($mode took ${elapsedMs}ms)")
                        if (mode == "quit") {
                            assertTrue(exited.await(5, SECONDS))
                            val persisted = AiActivityStore(AiActivityStore.inDirectory(subDir)).load()
                            assertTrue(
                                persisted.any { it.outcome == AiActivityOutcome.Cancelled },
                                "Quit must flush Cancelled entry to ai-activity.json",
                            )
                        } else {
                            runBlocking {
                                kotlinx.coroutines.withTimeout(5_000) {
                                    while (activity.state.value.entries.none { it.outcome == AiActivityOutcome.Cancelled }) {
                                        kotlinx.coroutines.yield()
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    releaseServer.countDown()
                    if (mode != "quit") {
                        runtime.quit()
                        assertTrue(exited.await(5, SECONDS))
                    }
                    logScope.cancel()
                }
            }
        }
    }

    @Test fun stopSharingEndsOnlyThatConnectionsCallAndLeavesOtherConnectionRunning() = inMcpDirectory { dir ->
        val arrivedA = CountDownLatch(1)
        val arrivedB = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        FakeHttpsFixture(McpTlsFixture.primary, { req ->
            when (req.target) {
                "/api2/json/access/permissions" -> FakeHttpReply(body = pvePermissions())
                "/api2/json/cluster/resources" -> {
                    arrivedA.countDown()
                    releaseA.await(15, SECONDS)
                    FakeHttpReply(body = pveResources("node-a"))
                }
                else -> FakeHttpReply(404)
            }
        }).use { serverA ->
            FakeHttpsFixture(McpTlsFixture.primary, { req ->
                when (req.target) {
                    "/api2/json/access/permissions" -> FakeHttpReply(body = pvePermissions())
                    "/api2/json/cluster/resources" -> {
                        arrivedB.countDown()
                        releaseB.await(15, SECONDS)
                        FakeHttpReply(body = pveResources("node-b"))
                    }
                    else -> FakeHttpReply(404)
                }
            }).use { serverB ->
                val profileA = ConnectionProfile(idA, "Conn A", DIRECT_PVE_KIND, serverA.address, loginToken, serverA.pin)
                val profileB = ConnectionProfile(idB, "Conn B", DIRECT_PVE_KIND, serverB.address, loginToken, serverB.pin)
                val vault = McpFakeVault()
                val sharing = AiSharingService(
                    store = AiSharingStore(AiSharingStore.inDirectory(dir)),
                    vault = vault,
                    gateway = LiveReadOnlyTokenGateway(3_000, 5_000),
                    profiles = { listOf(profileA, profileB) },
                    io = Dispatchers.IO,
                )
                runBlocking {
                    assertIs<AiShareOutcome.Shared>(sharing.share(profileA, aiToken, aiSecret.toCharArray()))
                    assertIs<AiShareOutcome.Shared>(sharing.share(profileB, aiToken, aiSecret.toCharArray()))
                    assertTrue(sharing.setEnabled(true).isSuccess)
                }
                val activity = AiActivityLog(AiActivityStore(AiActivityStore.inDirectory(dir)), logScope, coalesceMs = 0L)
                val handler = LiveMcpHandler(sharing, LiveAiInventoryService(3_000, 15_000, { fixedNow }), activity)
                sharing.onProfileRevoked = { handler.cancelConnection(it) }

                try {
                    assertNotNull(McpChannel.startIfEnabled(dir, enabled = true, handler = handler)).use {
                        val futureA = CompletableFuture.supplyAsync {
                            McpChannel.call(dir, McpCall("nodes", buildJsonObject { put("connection", idA) }, "ClientA"))
                        }
                        val futureB = CompletableFuture.supplyAsync {
                            McpChannel.call(dir, McpCall("nodes", buildJsonObject { put("connection", idB) }, "ClientB"))
                        }
                        assertTrue(arrivedA.await(5, SECONDS))
                        assertTrue(arrivedB.await(5, SECONDS))

                        // Stop sharing ONLY Connection A.
                        val cancelStart = System.nanoTime()
                        runBlocking { assertTrue(sharing.stopSharing(idA).isSuccess) }
                        val replyA = futureA.get(5, SECONDS)
                        val elapsedMs = MILLISECONDS.convert(System.nanoTime() - cancelStart, java.util.concurrent.TimeUnit.NANOSECONDS)
                        assertEquals(McpReply.Error(McpError.NOT_SHARED), replyA)
                        assertTrue(elapsedMs < 3_000L, "Stop sharing must cancel A promptly (took ${elapsedMs}ms)")

                        // Connection B must still be alive and complete normally when released!
                        assertFalse(futureB.isDone, "Stop sharing A must not end call on B")
                        releaseB.countDown()
                        val replyB = assertIs<McpReply.Result>(futureB.get(5, SECONDS))
                        assertEquals("node-b", replyB.data["nodes"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
                    }
                } finally {
                    releaseA.countDown()
                    releaseB.countDown()
                    logScope.cancel()
                }
            }
        }
    }

    @Test fun dataAlreadyReadIsDroppedIfSharingStopsOrProfileChangesBeforeReply() = inMcpDirectory { dir ->
        runBlocking {
            var profiles = listOf(
                ConnectionProfile(idA, "Conn A", DIRECT_PVE_KIND, "https://127.0.0.1:8006", loginToken, McpTlsFixture.primary.pin),
            )
            val vault = McpFakeVault()
            val alwaysOkGateway = object : ReadOnlyTokenGateway {
                override suspend fun check(connection: Connection) = ReadOnlyPermissionsVerdict.ReadOnly
            }
            val sharing = AiSharingService(
                store = AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault = vault,
                gateway = alwaysOkGateway,
                profiles = { profiles },
                io = Dispatchers.Unconfined,
            )
            runBlocking {
                assertIs<AiShareOutcome.Shared>(sharing.share(profiles[0], aiToken, aiSecret.toCharArray()))
                assertTrue(sharing.setEnabled(true).isSuccess)
            }

            // Case 1: sharing turned off right after read completes -> data dropped, returns SHARING_OFF.
            var onAfterRead: () -> Unit = {}
            val hookInventory = object : AiInventoryService {
                override suspend fun nodes(connection: Connection): AiInventoryResult<AiNodeList> {
                    val result = AiInventoryResult.Ok(
                        AiNodeList(listOf(AiNodeSummary("secret-node", null, true, 10.0, 100L, 1000L, 60L)), 0),
                        fixedNow,
                    )
                    onAfterRead()
                    return result
                }
                override suspend fun guests(connection: Connection, filters: AiGuestFilters) =
                    AiInventoryResult.Ok(AiGuestList(emptyList(), 0), fixedNow)
                override suspend fun nodeStatus(connection: Connection, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
                override suspend fun guestStatus(connection: Connection, kind: AiGuestKind, vmid: Int, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
            }
            val handler = LiveMcpHandler(sharing, hookInventory, clock = { fixedNow })

            onAfterRead = { runBlocking { sharing.setEnabled(false) } }
            val offReply = runBlocking { handler.call(McpCall("nodes", buildJsonObject { put("connection", idA) }, "App")) }
            assertEquals(McpReply.Error(McpError.SHARING_OFF), offReply)

            // Case 2: profile edited right after read completes -> data dropped, returns NEEDS_ATTENTION.
            runBlocking { assertTrue(sharing.setEnabled(true).isSuccess) }
            onAfterRead = { profiles = listOf(profiles[0].copy(origin = "https://127.0.0.1:9999")) }
            val changedReply = runBlocking { handler.call(McpCall("nodes", buildJsonObject { put("connection", idA) }, "App")) }
            assertEquals(McpReply.Error(McpError.NEEDS_ATTENTION), changedReply)
        }
    }

    @Test fun connectionsCapsConcurrencyAtFourIsolatesSlowServerAndToolTimeoutCancels() = inMcpDirectory { dir ->
        runBlocking {
            val profiles = (1..6).map { i ->
                ConnectionProfile(
                    UUID.fromString("00000000-0000-0000-0000-00000000000$i").toString(),
                    "Conn $i",
                    DIRECT_PVE_KIND,
                    "https://127.0.0.1:${8100 + i}",
                    loginToken,
                    McpTlsFixture.primary.pin,
                )
            }
            val vault = McpFakeVault()
            val sharing = AiSharingService(
                store = AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault = vault,
                gateway = object : ReadOnlyTokenGateway {
                    override suspend fun check(connection: Connection) = ReadOnlyPermissionsVerdict.ReadOnly
                },
                profiles = { profiles },
                io = Dispatchers.Unconfined,
            )
            for (p in profiles) {
                assertIs<AiShareOutcome.Shared>(sharing.share(p, aiToken, aiSecret.toCharArray()))
            }
            assertTrue(sharing.setEnabled(true).isSuccess)

            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val slowPort = "8103"
            val slowEntered = CompletableDeferred<Unit>()
            val probeInventory = object : AiInventoryService {
                override suspend fun nodes(connection: Connection): AiInventoryResult<AiNodeList> {
                    slowEntered.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                override suspend fun guests(connection: Connection, filters: AiGuestFilters) =
                    AiInventoryResult.Ok(AiGuestList(emptyList(), 0), fixedNow)
                override suspend fun nodeStatus(connection: Connection, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
                override suspend fun guestStatus(connection: Connection, kind: AiGuestKind, vmid: Int, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
                override suspend fun checkReachability(connection: Connection): AiInventoryResult<Unit> {
                    val now = active.incrementAndGet()
                    peak.accumulateAndGet(now, ::maxOf)
                    try {
                        if (connection.address.endsWith(slowPort)) {
                            kotlinx.coroutines.awaitCancellation()
                        }
                        return AiInventoryResult.Ok(Unit, fixedNow)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }

            val handler = LiveMcpHandler(
                sharing = sharing,
                inventory = probeInventory,
                connectionsTimeoutMs = 200L,
                toolTimeoutMs = 150L,
                clock = { fixedNow },
            )
            val connsReply = assertIs<McpReply.Result>(
                handler.call(McpCall("connections", JsonObject(emptyMap()), "Client")),
            ).data["connections"]!!.jsonArray.map { it.jsonObject }
            assertEquals(6, connsReply.size, "One slow server must not hide any other connection")
            assertTrue(peak.get() <= LiveMcpHandler.CONNECTIONS_MAX_CONCURRENCY, "Peak concurrency ${peak.get()} exceeded 4")
            val slowRow = connsReply.first { it["id"]!!.jsonPrimitive.content == profiles[2].id }
            assertFalse(slowRow["reachable"]!!.jsonPrimitive.boolean)
            assertEquals(McpError.TIMED_OUT.sentence, slowRow["reason"]!!.jsonPrimitive.content)
            assertEquals(5, connsReply.count { it["reachable"]!!.jsonPrimitive.boolean })

            // Tool timeout returns TIMED_OUT cleanly.
            val timeoutReply = handler.call(McpCall("nodes", buildJsonObject { put("connection", profiles[0].id) }, "Client"))
            assertEquals(McpReply.Error(McpError.TIMED_OUT), timeoutReply)
        }
    }

    @Test fun twoHundredRowsWithLongestAllowedNamesStayUnderMaxReply() = inMcpDirectory { dir ->
        runBlocking {
            val maxName = "\"".repeat(20) + "\uD83D\uDE80".repeat(30) + "a".repeat(30) // 80 code points, heavy UTF-8 + escaping
            val maxNode = "n".repeat(63)
            val maxRemote = "r".repeat(32)
            assertEquals(AI_NAME_MAX_LENGTH, maxName.codePointCount(0, maxName.length))

            val pdmProfile = ConnectionProfile(
                idA, "M".repeat(AI_NAME_MAX_LENGTH), PDM_KIND, "https://127.0.0.1:8443", "ops@pam!desk", McpTlsFixture.primary.pin,
            )
            val vault = McpFakeVault()
            val sharing = AiSharingService(
                store = AiSharingStore(AiSharingStore.inDirectory(dir)),
                vault = vault,
                gateway = object : ReadOnlyTokenGateway {
                    override suspend fun check(connection: Connection) = ReadOnlyPermissionsVerdict.ReadOnly
                },
                profiles = { listOf(pdmProfile) },
                io = Dispatchers.Unconfined,
            )
            assertIs<AiShareOutcome.Shared>(sharing.share(pdmProfile, "ai@pam!mcp", aiSecret.toCharArray()))
            assertTrue(sharing.setEnabled(true).isSuccess)

            val missingRemotes = (1..AI_INVENTORY_ROW_LIMIT).map { i -> "r" + i.toString().padStart(31, '0') }
            val heavyInventory = object : AiInventoryService {
                override suspend fun nodes(connection: Connection) = AiInventoryResult.Ok(
                    AiNodeList(
                        nodes = (1..AI_INVENTORY_ROW_LIMIT).map {
                            AiNodeSummary(maxNode, maxRemote, true, 99.99, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
                        },
                        omitted = 15,
                        missingRemotes = missingRemotes,
                    ),
                    fixedNow,
                )
                override suspend fun guests(connection: Connection, filters: AiGuestFilters) = AiInventoryResult.Ok(
                    AiGuestList(
                        guests = (1..AI_INVENTORY_ROW_LIMIT).map { idx ->
                            AiGuestSummary(
                                vmid = 100 + idx,
                                name = maxName,
                                kind = AiGuestKind.Qemu,
                                node = maxNode,
                                remote = maxRemote,
                                state = AiGuestState.Running,
                                template = false,
                                cpuPercent = 99.99,
                                memoryUsedBytes = Long.MAX_VALUE,
                                memoryTotalBytes = Long.MAX_VALUE,
                            )
                        },
                        omitted = 42,
                        missingRemotes = missingRemotes,
                    ),
                    fixedNow,
                )
                override suspend fun nodeStatus(connection: Connection, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
                override suspend fun guestStatus(connection: Connection, kind: AiGuestKind, vmid: Int, node: String, remote: String?) =
                    AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, fixedNow)
            }
            val handler = LiveMcpHandler(sharing, heavyInventory, clock = { fixedNow })

            val guestsReply = assertIs<McpReply.Result>(
                handler.call(McpCall("guests", buildJsonObject { put("connection", idA) }, "SizeCheck")),
            )
            val guestsBytes = McpWire.bytes(McpWire.reply(guestsReply))
            assertTrue(
                guestsBytes.size <= McpWire.MAX_REPLY,
                "200 worst-case guests (${guestsBytes.size} bytes) must stay under ${McpWire.MAX_REPLY}",
            )
            assertEquals(42, guestsReply.data["omitted"]!!.jsonPrimitive.int)
            assertNotNull(guestsReply.data["filters"])

            val nodesReply = assertIs<McpReply.Result>(
                handler.call(McpCall("nodes", buildJsonObject { put("connection", idA) }, "SizeCheck")),
            )
            val nodesBytes = McpWire.bytes(McpWire.reply(nodesReply))
            assertTrue(
                nodesBytes.size <= McpWire.MAX_REPLY,
                "200 worst-case nodes (${nodesBytes.size} bytes) must stay under ${McpWire.MAX_REPLY}",
            )
            assertEquals(15, nodesReply.data["omitted"]!!.jsonPrimitive.int)
            assertNotNull(nodesReply.data["filters"])
        }
    }

    private fun noopTray() = object : TrayPort {
        override fun install() = TrayStatus.Installed
        override fun update(tooltip: String, line: String) {}
        override fun notify(title: String, text: String) {}
        override fun remove() {}
    }
}
