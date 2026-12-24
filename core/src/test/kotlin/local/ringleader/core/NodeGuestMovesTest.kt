package local.ringleader.core

import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NodeGuestMovesTest {
    private val origin = "https://127.0.0.1:18443"
    private val gib = 1L shl 30

    private fun guest(id: Int, kind: String = "VM", memory: Long = 2, lock: String? = null, ha: String? = null) =
        Guest(origin, id, "guest-$id", "node-a", kind, "running", metrics = GuestListMetrics(memoryLimitBytes = memory * gib), lock = lock, haState = ha)

    private fun member(name: String, used: Long, status: String = "online", ha: String? = null) =
        RecordedMember(origin, name, status, ha, 0.1, 4.0, used * gib, 16 * gib, 1, 10, 60)

    private fun disk(node: String, id: String, shared: Boolean) = RecordedStorage(origin, node, id, shared, 1, 10, "available", null, "images")

    private fun state(guests: List<Guest>, vararg members: RecordedMember) = WorkspaceState(connected = true, connectionEpoch = 1, address = origin,
        overview = Overview(members.size, guests, members = members.toList(),
            storage = members.flatMap { listOf(disk(it.name, "ceph", true), disk(it.name, "local", false)) } + disk("node-a", "only-a", true)))

    private val shared = Result.success(GuestMoveFacts(setOf("ceph")))

    @Test fun picksTheNodeWithTheMostRoomAndLeavesTiedGuests() {
        val guests = listOf(guest(100, memory = 8), guest(101, memory = 6), guest(102), guest(103), guest(104),
            guest(105, lock = "backup"), guest(106, memory = 30))
        val state = state(guests, member("node-a", 2), member("node-b", 4), member("node-c", 6),
            member("node-d", 0, "offline"), member("node-e", 0, ha = "maintenance"))
        val plan = planGuestMoves(state, "node-a", mapOf(100 to shared, 101 to shared, 102 to Result.success(GuestMoveFacts(setOf("ceph", "local"))),
            103 to Result.success(GuestMoveFacts(setOf("ceph"), listOf(USES_NODE_DEVICE))), 104 to Result.success(GuestMoveFacts(setOf("only-a"))),
            105 to shared, 106 to shared))
        assertEquals(mapOf(100 to "node-b", 101 to "node-c"), plan.moving.associate { it.guest.id to it.target })
        assertEquals(mapOf(102 to USES_LOCAL_DISK, 103 to USES_NODE_DEVICE, 104 to "no other node can run it", 105 to "is locked (backup)",
            106 to "no other node has enough free memory"), plan.staying.associate { it.guest.id to it.reason })
    }

    @Test fun versionsWithExtraTextStillCompare() {
        assertTrue(isOlderVersion("9.0.0~11", "9.2.4") && !isOlderVersion("9.2.21", "9.2.4"))
    }

    @Test fun aNodeTheServerRuledOutIsNotUsed() {
        val state = state(listOf(guest(100)), member("node-a", 2), member("node-b", 1), member("node-c", 9))
        val plan = planGuestMoves(state, "node-a", mapOf(100 to Result.success(GuestMoveFacts(setOf("ceph"), refused = setOf("node-b")))))
        assertEquals("node-c", plan.moving.single().target)
        assertEquals("could not be checked", planGuestMoves(state, "node-a", emptyMap()).staying.single().reason)
    }

    @Test fun readsWhatTiesAGuestToItsNode() {
        val vm = parseMoveConfig("""{"data":{"scsi0":"ceph:vm-100-disk-0,size=32G","ide2":"none,media=cdrom","efidisk0":"file=local:100/e.raw,size=1M",""" +
            """"scsihw":"virtio-scsi-single","unused0":"old:x"}}""", "VM")
        assertEquals(setOf("ceph", "local"), vm.storages); assertTrue(vm.ties.isEmpty())
        assertEquals(listOf(USES_LOCAL_DISK), parseMoveConfig("""{"data":{"scsi1":"/dev/disk/by-id/fixture,size=1T"}}""", "VM").ties)
        val container = parseMoveConfig("""{"data":{"rootfs":"ceph:vm-101-disk-0,size=8G","mp0":"/srv/media,mp=/media",""" +
            """"dev0":"/dev/dri/card0"}}""", "Container")
        assertEquals(setOf("ceph"), container.storages); assertEquals(setOf(USES_LOCAL_DISK, USES_NODE_DEVICE), container.ties.toSet())
        assertTrue(parseMoveConfig("""{"data":{"mp0":"/mnt/nas,mp=/nas,shared=1"}}""", "Container").ties.isEmpty())
        val check = parseMoveCheck("""{"data":{"running":1,"local_disks":[],"local_resources":["hostpci0"],"not_allowed_nodes":{"node-c":{}}}}""")
        assertEquals(GuestMoveFacts(emptySet(), listOf(USES_NODE_DEVICE), setOf("node-c")), check)
    }

    @Test fun sendsALiveMoveForAVmAndARestartForAContainer() {
        assertEquals("""{"target":"node-b","online":true}""", moveBody(GuestMove(guest(100), "node-b")))
        assertEquals("""{"target":"node-b","restart":true}""", moveBody(GuestMove(guest(101, "Container"), "node-b")))
        assertEquals("/api2/json/nodes/node-a/lxc/101/migrate", moveGuestPath("node-a", guest(101, "Container"), "migrate"))
        val upid = sampleUpid("qmigrate", "100", "node-a")
        assertEquals(upid, parseMoveTask("""{"data":"$upid"}""", "node-a", 100))
        assertFailsWith<PowerResponseUnclearException> { parseMoveTask("""{"data":"$upid"}""", "node-a", 101) }
        assertFailsWith<PowerResponseUnclearException> { parseMoveTask("""{"data":null}""", "node-a", 100) }
    }

    private inner class Moves(
        val events: MutableList<String>, val arrives: (Int) -> Boolean = { true }, val left: List<Guest> = emptyList(),
        val lastLook: () -> Unit = {},
    ) : GuestMoveGateway {
        private var looks = 0
        override suspend fun facts(connection: Connection, guest: Guest) = GuestMoveFacts(setOf("ceph"))
        override suspend fun move(connection: Connection, move: GuestMove): String {
            events += "move ${move.guest.id} ${move.target}"
            return sampleUpid("qmigrate", move.guest.id.toString(), "node-a")
        }
        override suspend fun runsOn(connection: Connection, guest: Guest, node: String) = arrives(guest.id)
        // The first look fills the dialog, the second comes right before the restart.
        override suspend fun running(connection: Connection, node: String): List<Guest> =
            if (looks++ == 0) listOf(guest(100), guest(101)) else { lastLook(); left }
    }

    private fun run(
        moves: (MutableList<String>, () -> Unit) -> GuestMoveGateway, task: PowerPhase = PowerPhase.Succeeded, stopAt: Int? = null,
        withPlan: Boolean = true, shown: Set<Int> = emptySet(),
        check: (events: List<String>, result: NodeMaintenanceStatus) -> Unit,
    ) = runTest {
        Connection(origin, "fixture@pve!test", "fixture-only", "").use { connection ->
            val events = mutableListOf<String>()
            val state = state(listOf(guest(100), guest(101)), member("node-a", 2), member("node-b", 1))
            lateinit var workbench: NodeMaintenance
            workbench = NodeMaintenance(this, { state }, { connection }, { MutationLeases() }, { _, _ -> null }, { error("Unexpected expiry") }, {},
                status = { _, _, upid ->
                    if (parseServerUpid(upid)?.subjectId == stopAt?.toString()) workbench.stopMoves()
                    PowerTaskStatus(task, "fixture failure")
                },
                restart = { _, node -> events += "restart $node" }, guestMoves = moves(events) { workbench.stopMoves() })
            workbench.moves.load("node-a"); runCurrent()
            val plan = assertNotNull(workbench.moves.plan.value.value)
            assertEquals(2, plan.moving.size)
            workbench.restart(assertNotNull(workbench.capture("node-a", NodeMaintenanceAction.Restart)), shown, plan.takeIf { withPlan })
            advanceUntilIdle()
            check(events, assertNotNull(workbench.result.value))
        }
    }

    @Test fun movesOneByOneThenRestarts() = run({ it, _ -> Moves(it) }) { events, result ->
        assertEquals(listOf("move 100 node-b", "move 101 node-b", "restart node-a"), events)
        assertFalse(result.error || result.running)
    }

    @Test fun aFailedMoveCallsTheRestartOff() = run({ it, _ -> Moves(it) }, PowerPhase.Unsuccessful) { events, result ->
        assertEquals(listOf("move 100 node-b"), events)
        assertTrue(result.error && "guest-100 did not move" in result.message && "not restarted" in result.message, result.message)
    }

    @Test fun aGuestThatNeverArrivesCallsTheRestartOff() = run({ it, _ -> Moves(it, { id -> id == 100 }) }) { events, result ->
        assertEquals(listOf("move 100 node-b", "move 101 node-b"), events)
        assertTrue(result.error && "Guests already moved: 1." in result.message, result.message)
    }

    @Test fun aGuestThatAppearedMeanwhileCallsTheRestartOff() = run({ it, _ -> Moves(it, left = listOf(guest(140))) }) { events, result ->
        assertFalse(events.any { it.startsWith("restart") })
        assertTrue(result.error && "140" in result.message, result.message)
    }

    @Test fun stoppingEndsAfterTheCurrentGuestWithoutARestart() = run({ it, _ -> Moves(it) }, stopAt = 100) { events, result ->
        assertEquals(listOf("move 100 node-b"), events)
        assertTrue(result.error && result.message.startsWith("Stopped."), result.message)
    }

    @Test fun stoppingDuringTheLastCheckStillCounts() = run({ it, stop -> Moves(it, lastLook = stop) }) { events, result ->
        assertEquals(listOf("move 100 node-b", "move 101 node-b"), events)
        assertTrue(result.error && result.message.startsWith("Stopped. The guests were moved."), result.message)
    }

    @Test fun withoutMovesOnlyTheGuestsThatWereShownMayStop() {
        val two = listOf(guest(100), guest(101))
        run({ it, _ -> Moves(it, left = two) }, withPlan = false, shown = setOf(100, 101)) { events, result ->
            assertEquals(listOf("restart node-a"), events); assertFalse(result.error)
        }
        run({ it, _ -> Moves(it, left = two + guest(102).copy(status = "unknown")) }, withPlan = false, shown = setOf(100, 101)) { events, result ->
            assertTrue(events.isEmpty())
            assertTrue(result.error && "guest-102 (102)" in result.message && "not restarted" in result.message, result.message)
        }
        run({ it, _ -> Moves(it, lastLook = { error("no answer") }) }, withPlan = false) { events, result ->
            assertTrue(events.isEmpty() && result.error && "could not be checked" in result.message, result.message)
        }
    }

    @Test fun thePlanCoversWhatTheNodeRunsNowNotTheOldInventory() = runTest {
        Connection(origin, "fixture@pve!test", "fixture-only", "").use { connection ->
            val state = state(listOf(guest(100, ha = "started"), guest(105)), member("node-a", 2), member("node-b", 1))
            val moves = NodeGuestMoves(this, { state }, { connection }, { _, _ -> null }, { error("Unexpected expiry") }, Moves(mutableListOf()))
            moves.load("node-a"); runCurrent()
            val guests = assertNotNull(moves.plan.value.value).guests.map { it.guest }
            assertEquals(listOf(100, 101), guests.map { it.id })
            assertEquals("started", guests.first().haState)
        }
    }

    @Test fun onlyAGuestKnownToBeStoppedIsLeftOut() {
        Connection(origin, "fixture@pve!test", "fixture-only", "").use { connection ->
            val guests = parseNodeGuests("""{"data":[{"vmid":100,"name":"a","status":"running","maxmem":2147483648},{"vmid":"101","status":"stopped"},
                {"vmid":102,"status":"unknown"},{"vmid":103},{"vmid":104,"status":"running","template":1}]}""", connection, "node-a", "VM")
            assertEquals(listOf(100 to "running", 102 to "unknown", 103 to "unknown"), guests.map { it.id to it.status })
            assertEquals(2 * gib, guests.first().metrics?.memoryLimitBytes)
        }
        val state = state(listOf(guest(100).copy(status = "unknown")), member("node-a", 2), member("node-b", 1))
        assertEquals("its state is not known", planGuestMoves(state, "node-a", mapOf(100 to shared)).staying.single().reason)
    }
}
