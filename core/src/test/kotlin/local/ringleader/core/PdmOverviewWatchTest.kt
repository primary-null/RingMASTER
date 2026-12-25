package local.ringleader.core

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PdmOverviewWatchTest {
    private inner class Rig(val test: TestScope) {
        val server = FakeDatacenter()
        val session = MutableStateFlow(WorkspaceState())
        val expired = mutableListOf<Long>()
        var inView = true
        private val open = Connection(server.origin, "tester@pdm!read", "test-only-secret", "", PDM_KIND)
        val watch = PdmOverviewWatch(test, session, { open }, { inView }, server, { Instant.ofEpochMilli(test.currentTime) }) {
            expired += it; session.value = WorkspaceState()
        }
        fun connect(epoch: Long = 1, vararg remotes: FleetRemote = arrayOf(FleetRemote("lab-a", "pve"), FleetRemote("backup-1", "pbs"))) {
            val overview = Overview(1, emptyList(), remotes.toList())
            session.value = WorkspaceState(connected = true, live = true, kind = PDM_KIND, connectionEpoch = epoch, overview = overview)
            test.runCurrent()
        }
        fun step(millis: Long) { test.advanceTimeBy(millis); test.runCurrent() }
        fun asked() = server.asks.toList().also { server.asks.clear() }
        val now get() = watch.state.value
    }

    private fun rig(body: suspend Rig.() -> Unit) = runTest {
        val rig = Rig(this)
        try { rig.body() } finally { rig.watch.close(); runCurrent() }
    }

    @Test fun itReadsOnlyWhileAPageAsks() = rig {
        server.cephs = listOf(PdmCephCluster("11111111-aaaa", "Ceph lab", scopes = listOf("lab-a")))
        connect(); step(60_000)
        assertEquals(emptyList(), asked())
        watch.show(this); step(0)
        assertEquals(listOf("collection", "backup backup-1", "ceph", "ceph 11111111-aaaa"), asked())
        assertEquals("timed out", now.collection.value!!.getValue("lab-b").error)
        assertEquals(0.3, now.backups.getValue("backup-1").value!!.cpu)
        assertEquals(PdmCephCluster("11111111-aaaa", "Ceph lab", "HEALTH_OK", 5.0, 10.0, scopes = listOf("lab-a")), now.ceph.value!!.single())
        step(PDM_OVERVIEW_PACE_MS)
        assertEquals(listOf("collection", "backup backup-1"), asked(), "Ceph is asked every other time")
        inView = false; step(PDM_OVERVIEW_PACE_MS)
        assertEquals(emptyList(), asked())
        inView = true
        watch.show("another page"); watch.hide(this); step(PDM_OVERVIEW_PACE_MS)
        assertEquals(4, asked().size)
        watch.hide("another page"); step(300_000)
        assertEquals(emptyList(), asked())
    }

    @Test fun whatTheTokenMayNotReadIsHiddenAndNotAskedAgain() = rig {
        server.before = { if (it == "ceph" || it.startsWith("backup")) throw GuestPermissionException() }
        connect(); watch.show(this); step(0)
        assertTrue(now.ceph.hidden && now.backups.getValue("backup-1").hidden)
        assertEquals("This sign-in may not see Ceph.", now.ceph.note)
        assertEquals(2, now.collection.value!!.size)
        asked(); step(PDM_OVERVIEW_PACE_MS * 2)
        assertEquals(listOf("collection", "collection"), asked())
        assertEquals(emptyList(), expired)
    }

    @Test fun noCephIsNothingToShow() = rig {
        connect(); watch.show(this); step(0)
        assertNull(now.ceph.value); assertNull(now.ceph.note)
        server.before = { if (it == "ceph") error(PDM_NOT_FOUND) }
        step(PDM_OVERVIEW_PACE_MS * 2)
        assertNull(now.ceph.value); assertNull(now.ceph.note)
    }

    @Test fun aFailureKeepsTheLastValueAndSaysWhy() = rig {
        connect(); watch.show(this); step(0)
        server.before = { if (it.startsWith("backup")) error("The server returned HTTP 502.") }
        step(PDM_OVERVIEW_PACE_MS)
        val part = now.backups.getValue("backup-1")
        assertEquals(0.3, part.value!!.cpu)
        assertEquals("Datacenter Manager cannot reach it right now.", part.note)
        assertEquals(Instant.ofEpochMilli(0), part.readAt)
    }

    @Test fun aBackupServerThatIsSilentIsNotAsked() = rig {
        connect(1, FleetRemote("backup-1", "pbs", stale = true, error = "timed out"), FleetRemote("backup-2", "pbs"))
        server.before = { server.slowly(it, "backup-2", 8_000) }
        watch.show(this); step(0)
        assertEquals("timed out", now.backups.getValue("backup-1").note)
        assertEquals(2, now.collection.value!!.size, "one that is slow does not hold up the rest")
        assertEquals(listOf("collection", "backup backup-2", "ceph"), asked())
        step(8_000)
        assertEquals(0.3, now.backups.getValue("backup-2").value!!.cpu)
        assertTrue(server.most <= 3)
    }

    @Test fun aNewSessionStartsEmptyAndALateAnswerIsDropped() = rig {
        val gate = CompletableDeferred<Unit>()
        connect(); watch.show(this); step(0)
        server.before = { gate.await() }
        connect(epoch = 2)
        assertEquals(PdmOverviewState(loading = true), now)
        server.before = {}
        connect(epoch = 3, FleetRemote("lab-z", "pve"))
        gate.complete(Unit); step(0)
        assertEquals(emptyMap(), now.backups)
        session.value = WorkspaceState(); test.runCurrent()
        assertEquals(PdmOverviewState(), now)
    }

    @Test fun aLostLoginEndsTheSessionOnce() = rig {
        server.before = { throw SessionExpiredException() }
        connect(); watch.show(this); step(60_000)
        assertEquals(listOf(1L), expired)
        assertTrue(server.asks.size <= 3)
    }
}
