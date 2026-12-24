package local.ringleader.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.ringleader.core.*

class McpVisibilityTest {
    private val now = Instant.parse("2026-12-13T12:00:00Z")
    private val visible = "pve-public"
    private val hiddenNode = "pve-confidential"
    private val hiddenGuest = 735921
    private val inheritedGuest = 846317
    private val guestName = "vault-hummingbird"
    private val inheritedName = "archive-toucan"
    private val publicTask = upid(visible, 120, "qmstart", "00123401")
    private val privateTask = upid(visible, hiddenGuest, "qmstart", "00123402")
    private val inheritedTask = upid(hiddenNode, inheritedGuest, "qmstart", "00123403")
    private val job = upid(visible, null, "vzdump", "00123404")
    private val revealingJob = upid(visible, null, "startall", "00123405")
    private val nodeChoice = AiHiddenItem.Node(null, hiddenNode)
    private val guestChoice = AiHiddenItem.Guest(null, AiGuestKind.Qemu, hiddenGuest)

    @Test fun everyPveToolUsesTheSameVisibilityRules() = inMcpDirectory { dir ->
        runBlocking {
            val moved = AtomicBoolean()
            FakeHttpsFixture { request -> pve(request.target, moved.get()) }.use { server ->
                shared(dir, server) {
                    val oldJob = call("tasks").rows("tasks").single { it.text("type") == "vzdump" }.text("taskRef")
                    val traceStart = Trace.snapshot().lastOrNull()?.id ?: 0L
                    for (hidden in listOf(setOf(nodeChoice), setOf(guestChoice), setOf(nodeChoice, guestChoice))) {
                        val nodeHidden = nodeChoice in hidden
                        val guestHidden = guestChoice in hidden
                        sharing.setHiddenItems(id, hidden).getOrThrow()
                        val replies = mutableListOf<McpReply>()
                        val toolsRead = mutableSetOf<String>()
                        val requestStart = server.seen.size
                        suspend fun read(tool: String, fields: JsonObjectBuilder.() -> Unit = {}): McpReply {
                            toolsRead += tool
                            return call(tool, fields).also(replies::add)
                        }

                        assertTrue(read("connections").rows("connections").single().getValue("reachable").jsonPrimitive.boolean)
                        val nodes = read("nodes").rows("nodes")
                        assertEquals(if (nodeHidden) listOf(visible) else listOf(hiddenNode, visible), nodes.map { it.text("name") })
                        val guests = read("guests").rows("guests").map { it.getValue("vmid").jsonPrimitive.int }
                        assertEquals(listOfNotNull(120, hiddenGuest.takeUnless { guestHidden }, inheritedGuest.takeUnless { nodeHidden }), guests)
                        val missing = read("node_status") { put("node", "missing-node") }
                        val privateNode = read("node_status") { put("node", hiddenNode) }
                        if (nodeHidden) assertEquals(missing, privateNode) else assertIs<McpReply.Result>(privateNode)
                        assertIs<McpReply.Result>(read("node_status") { put("node", visible) })
                        val privateGuest = read("guest_status") { guestArgs(hiddenGuest, visible) }
                        if (guestHidden) assertEquals(missing, privateGuest) else assertIs<McpReply.Result>(privateGuest)
                        val inherited = read("guest_status") { guestArgs(inheritedGuest, hiddenNode) }
                        if (nodeHidden) assertEquals(missing, inherited) else assertIs<McpReply.Result>(inherited)
                        assertIs<McpReply.Result>(read("guest_status") { guestArgs(120, visible) })

                        val storage = read("storage")
                        val shared = storage.rows("storages").single { it.text("name") == "shared-disk" }
                        val members = shared.getValue("nodes").jsonArray.map { it.jsonPrimitive.content }
                        assertEquals(if (nodeHidden) listOf(visible) else listOf(hiddenNode, visible), members)
                        val totals = storage.data().getValue("totals").jsonObject
                        assertEquals(if (nodeHidden) 1000L else 15600L, totals.getValue("totalBytes").jsonPrimitive.long)
                        if (nodeHidden) assertTrue(read("storage") { put("node", hiddenNode) }.rows("storages").isEmpty())
                        if (nodeHidden) assertTrue(read("guests") { put("node", hiddenNode) }.rows("guests").isEmpty())
                        if (guestHidden) assertTrue(read("guests") { put("name", guestName) }.rows("guests").isEmpty())

                        val tasks = read("tasks").rows("tasks")
                        assertEquals(JsonNull, tasks.single { it.text("type") == "vzdump" }["taskRef"])
                        if (guestHidden) assertTrue(tasks.none { it.text("type") == "startall" })
                        assertEquals(McpReply.Error(McpError.TASK_NOT_FOUND), read("task_log") { put("taskRef", oldJob) })
                        if (nodeHidden) assertEquals(missing, read("tasks") { put("node", hiddenNode) })
                        if (guestHidden) assertTrue(read("tasks") { put("vmid", hiddenGuest) }.rows("tasks").isEmpty())
                        val logRef = tasks.single { it.text("subjectId") == "120" }.text("taskRef")
                        val log = read("task_log") { put("taskRef", logRef) }.data().getValue("lines").jsonArray
                        assertEquals(listOf("<redacted>", "finished normally"), log.map { it.jsonPrimitive.content })
                        val backup = read("backup_health")
                        assertEquals(guests, backup.rows("guests").map { it.getValue("vmid").jsonPrimitive.int })
                        assertEquals(nodeHidden, "history is incomplete" in backup.data()["historyIssue"].toString())
                        if (nodeHidden) assertEquals(missing, read("backup_health") { put("node", hiddenNode) })
                        assertEquals(McpTool.entries.mapTo(HashSet()) { it.id }, toolsRead)
                        val requests = server.seen.drop(requestStart)
                        if (nodeHidden) assertTrue(requests.none { hiddenNode in it.target })
                        if (guestHidden) assertTrue(requests.none { "$hiddenGuest" in it.target })

                        val raw = replies.joinToString("\n") { McpWire.reply(it).toString() }
                        val hiddenTerms = buildList {
                            if (nodeHidden) addAll(listOf(hiddenNode, inheritedName, "$inheritedGuest", "private-disk"))
                            if (guestHidden) addAll(listOf(guestName, "$hiddenGuest"))
                        }
                        for (term in hiddenTerms) assertFalse(raw.contains(term), "Unexpected hidden value in raw reply: $term")
                        assertContains(raw, AI_HIDDEN_NOTICE)
                    }

                    moved.set(true)
                    val first = server.seen.size
                    assertEquals(McpReply.Error(McpError.NOT_FOUND), call("guest_status") { guestArgs(hiddenGuest, "pve-new") })
                    assertTrue(call("guests").rows("guests").none { it.text("name") == "renamed-guest" })
                    call("tasks") { put("vmid", hiddenGuest) }
                    assertTrue(server.seen.drop(first).all { hiddenNode !in it.target && "$hiddenGuest" !in it.target })
                    activity.flush()
                    val artifacts = Files.readString(AiActivityStore.inDirectory(dir)) +
                        Trace.snapshot().filter { it.id > traceStart }.joinToString("\n") + activity.state.value
                    for (term in listOf(hiddenNode, "$hiddenGuest", "$inheritedGuest", guestName, inheritedName)) {
                        assertFalse(artifacts.contains(term), "Unexpected hidden value in activity or diagnostics: $term")
                    }
                }
            }
        }
    }

    @Test fun pdmIdentityKeepsTheSameGuestNumberVisibleOnAnotherRemote() = inMcpDirectory { dir ->
        runBlocking {
            val a = "site-a"
            val b = "site-b"
            FakeHttpsFixture { request ->
                when {
                    request.target.startsWith("/api2/json/resources/list") -> list(
                        group(a, "$guestName-first"), group(b, "same-number-visible"),
                    )
                    request.target.startsWith("/api2/json/remotes/tasks/list") ->
                        list(task(privateTask, "OK", a), task(privateTask, "OK", b))
                    request.target.endsWith("/status") && "/$b/nodes/" in request.target -> FakeHttpReply(body = """{"data":{"uptime":42}}""")
                    request.target.substringBefore('?').endsWith("/status") && "/$b/" in request.target -> FakeHttpReply(
                        body = """{"data":{"vmid":$hiddenGuest,"status":"running","name":"same-number-visible"}}""",
                    )
                    else -> common(request.target, PDM_KIND)
                }
            }.use { server ->
                shared(dir, server, PDM_KIND) {
                    sharing.setHiddenItems(id, setOf(AiHiddenItem.Guest(a, AiGuestKind.Qemu, hiddenGuest), AiHiddenItem.Node(a, hiddenNode)))
                        .getOrThrow()
                    for (tool in listOf("nodes", "guests", "storage", "tasks")) {
                        val got = call(tool)
                        val key = if (tool == "storage") "storages" else tool
                        assertTrue(got.rows(key).any { it.text("remote") == b })
                        assertFalse(got.data().toString().contains("$guestName-first"))
                        if (tool != "nodes") assertTrue(got.rows(key).none { it.text("remote") == a })
                    }
                    val none = call("guest_status") { guestArgs(hiddenGuest, visible); put("remote", a) }
                    assertEquals(McpReply.Error(McpError.NOT_FOUND), none)
                    assertIs<McpReply.Result>(call("guest_status") { guestArgs(hiddenGuest, visible); put("remote", b) })
                    assertEquals(McpReply.Error(McpError.NOT_FOUND), call("node_status") { put("node", hiddenNode); put("remote", a) })
                    assertIs<McpReply.Result>(call("node_status") { put("node", hiddenNode); put("remote", b) })
                    assertTrue(server.seen.none { "/$a/" in it.target || "vmid=$hiddenGuest" in it.target })
                }
            }
        }
    }

    @Test fun hiddenAndMissingItemsFailTheSameWayWhenTheServerCannotAnswer() = inMcpDirectory { dir ->
        runBlocking {
            val broken = AtomicBoolean()
            FakeHttpsFixture { request ->
                if (broken.get() && request.target.endsWith("cluster/resources")) FakeHttpReply(body = "{") else pve(request.target)
            }.use { server ->
                shared(dir, server) {
                    sharing.setHiddenItems(id, setOf(nodeChoice, guestChoice)).getOrThrow()
                    for (state in listOf(false, true)) {
                        broken.set(state)
                        val node = call("node_status") { put("node", "missing-node") }
                        assertEquals(if (state) McpError.ANSWER_NOT_UNDERSTOOD else McpError.NOT_FOUND, assertIs<McpReply.Error>(node).error)
                        assertEquals(node, call("node_status") { put("node", hiddenNode) })
                        assertEquals(node, call("guest_status") { guestArgs(999, visible) })
                        assertEquals(node, call("guest_status") { guestArgs(hiddenGuest, visible) })
                        assertEquals(node, call("guest_status") { guestArgs(inheritedGuest, hiddenNode) })
                    }
                }
            }
        }
    }

    @Test fun editingTheListCancelsAnInFlightReadAndInvalidatesAlreadyReadReplies() = inMcpDirectory { dir ->
        runBlocking {
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val pause = AtomicBoolean()
            FakeHttpsFixture { request ->
                if (request.target.endsWith("cluster/resources") && pause.get()) {
                    entered.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                }
                pve(request.target)
            }.use { server ->
                shared(dir, server) {
                    val previous = assertIs<McpReply.Result>(call("guests"))
                    assertNotNull(previous.guardWrite)
                    pause.set(true)
                    val pending = async { call("guests") }
                    try {
                        assertTrue(withContext(Dispatchers.IO) { entered.await(7, TimeUnit.SECONDS) })
                        sharing.setHiddenItems(id, setOf(guestChoice)).getOrThrow()
                        assertNull(previous.guardWrite.invoke { error("A stale reply must never write bytes.") })
                        assertEquals(McpReply.Error(McpError.NOT_SHARED), withTimeout(7_000) { pending.await() })
                    } finally {
                        resume.countDown()
                        pause.set(false)
                    }
                    assertFalse(call("guests").data().toString().contains(guestName))
                }
            }
        }
    }

    @Test fun invalidAndUnreadableListsFailClosedAndOversizedEditsKeepThePreviousList() = inMcpDirectory { dir ->
        runBlocking {
            FakeHttpsFixture { request -> pve(request.target) }.use { server ->
                shared(dir, server) {
                    sharing.setHiddenItems(id, setOf(guestChoice)).getOrThrow()
                    val file = AiSharingStore.inDirectory(dir)
                    val good = Files.readString(file)
                    val tooMany = (100..(100 + AI_HIDDEN_LIMIT)).mapTo(HashSet()) { AiHiddenItem.Guest(null, AiGuestKind.Qemu, it) }
                    assertTrue(sharing.setHiddenItems(id, tooMany).isFailure)
                    assertEquals(good, Files.readString(file))
                    val before = server.seen.size
                    Files.writeString(file, good.replace("735921", "0"))
                    assertEquals(McpReply.Error(McpError.SHARING_OFF), call("guests"))
                    Files.writeString(file, "{broken")
                    assertEquals(McpReply.Error(McpError.SHARING_OFF), call("nodes"))
                    assertEquals(before, server.seen.size)
                    Files.writeString(file, good)
                    sharing.stopSharing(id).getOrThrow()
                    assertTrue(AiSharingStore(file).load().connections.isEmpty())
                }
            }
        }
    }

    private inner class Shared(val id: String, val sharing: AiSharingService, val activity: AiActivityLog, val handler: LiveMcpHandler) {
        suspend fun call(tool: String, fields: JsonObjectBuilder.() -> Unit = {}): McpReply = handler.call(
            McpCall(tool, buildJsonObject { if (tool != "connections") put("connection", id); fields() }, "Fixture"),
        )
    }

    private suspend fun shared(
        dir: Path, server: FakeHttpsFixture, kind: String = DIRECT_PVE_KIND, block: suspend Shared.() -> Unit,
    ) {
        val profile = ConnectionProfile(UUID.randomUUID().toString(), "Fixture", kind, server.address, "ops@pam!login", server.pin)
        val sharing = AiSharingService(AiSharingStore(AiSharingStore.inDirectory(dir)), McpFakeVault(), profiles = { listOf(profile) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activity = AiActivityLog(AiActivityStore(AiActivityStore.inDirectory(dir)), scope)
        try {
            assertIs<AiShareOutcome.Shared>(sharing.share(profile, "ai@pam!mcp", "fixture-secret".toCharArray()))
            sharing.setEnabled(true).getOrThrow()
            activity.load()
            val handler = LiveMcpHandler(sharing, activity = activity, clock = { now })
            sharing.onProfileRevoked = handler::cancelConnection
            Shared(profile.id, sharing, activity, handler).block()
        } finally {
            scope.cancel()
        }
    }

    private fun pve(path: String, moved: Boolean = false): FakeHttpReply = when {
        path.endsWith("cluster/resources") -> list(
            node(hiddenNode), guest(visible, 120, "public-guest"),
            if (moved) node("pve-new") else node(visible),
            guest(if (moved) "pve-new" else visible, hiddenGuest, if (moved) "renamed-guest" else guestName),
            guest(hiddenNode, inheritedGuest, inheritedName),
            disk(visible, "shared-disk", true, 1000), disk(hiddenNode, "shared-disk", true, 9000),
            disk(hiddenNode, "private-disk", false, 6600),
        )
        "permissions?path=" in path -> FakeHttpReply(body = """{"data":{"/nodes/${path.substringAfterLast("%2F")}":{"Sys.Audit":1}}}""")
        "/$visible/tasks?" in path -> list(task(publicTask, "OK"), task(privateTask, "OK"), task(job, "OK"), task(revealingJob, "VM $hiddenGuest"))
        "/$hiddenNode/tasks?" in path -> list(task(inheritedTask, "OK"))
        path == taskStatusPath(visible, publicTask) -> FakeHttpReply(
            body = """{"data":{"upid":"$publicTask","node":"$visible","status":"stopped","exitstatus":"OK"}}""",
        )
        path == taskLogPath(visible, publicTask, 0, 1) -> log(2, "1" to "details")
        path == taskLogPath(visible, publicTask, 0, 100) -> log(2,
            "1" to "$hiddenNode $inheritedName $inheritedGuest $guestName $hiddenGuest", "2" to "finished normally")
        path.endsWith("not-backed-up") -> list()
        path.endsWith("status/current") -> FakeHttpReply(
            body = """{"data":{"vmid":${path.split('/')[6]},"status":"running"}}""",
        )
        path.endsWith("/status") && "/tasks/" !in path -> FakeHttpReply(body = """{"data":{"uptime":42}}""")
        else -> common(path, DIRECT_PVE_KIND)
    }

    private fun common(path: String, kind: String): FakeHttpReply = when (path) {
        "/api2/json/access/permissions" -> FakeHttpReply(
            body = """{"data":{"/":{"${if (kind == PDM_KIND) "Resource.Audit" else "Sys.Audit"}":1}}}""",
        )
        "/api2/json/version" -> FakeHttpReply(body = """{"data":{"version":"9.1"}}""")
        else -> FakeHttpReply(404)
    }

    private fun group(remote: String, name: String) = buildJsonObject {
        put("remote", remote)
        putJsonArray("resources") {
            add(node(visible, "pve-"))
            add(node(hiddenNode, "pve-"))
            add(guest(visible, hiddenGuest, name, "pve-"))
            add(disk(hiddenNode, "local-disk", false, 1000, "pve-"))
        }
    }

    private fun node(name: String, prefix: String = "") =
        Json.parseToJsonElement("""{"type":"${prefix}node","node":"$name","status":"online"}""")

    private fun guest(node: String, id: Int, name: String, prefix: String = "") =
        Json.parseToJsonElement("""{"type":"${prefix}qemu","node":"$node","vmid":$id,"name":"$name","status":"running"}""")

    private fun disk(node: String, name: String, shared: Boolean, bytes: Int, prefix: String = "") = buildJsonObject {
        put("type", "${prefix}storage")
        put("node", node)
        put("storage", name)
        put("shared", shared)
        put("disk", 10)
        put("maxdisk", bytes)
    }

    private fun upid(node: String, vmid: Int?, type: String, pid: String) =
        "UPID:$node:$pid:00000010:693E9900:$type:${vmid ?: ""}:ops@pve:"

    private fun task(upid: String, status: String, remote: String? = null) = buildJsonObject {
        val parts = checkNotNull(parseServerUpid(upid))
        put("upid", if (remote == null) upid else "pve:$remote!$upid")
        put("node", parts.node)
        put(if (remote == null) "id" else "worker_id", parts.subjectId)
        put("starttime", now.epochSecond - 60)
        put("endtime", now.epochSecond - 55)
        put("status", status)
    }

    private fun list(vararg rows: JsonElement) = FakeHttpReply(body = JsonObject(mapOf("data" to JsonArray(rows.toList()))).toString())
    private fun log(total: Int, vararg rows: Pair<String, String>) = FakeHttpReply(body = buildJsonObject {
        put("total", total)
        putJsonArray("data") { for ((n, line) in rows) add(buildJsonObject { put("n", n.toInt()); put("t", line) }) }
    }.toString())

    private fun JsonObjectBuilder.guestArgs(vmid: Int, node: String) {
        put("vmid", vmid)
        put("node", node)
        put("kind", "qemu")
    }

    private fun McpReply.data() = assertIs<McpReply.Result>(this).data
    private fun McpReply.rows(key: String) = data().getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}
