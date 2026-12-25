package local.ringleader.core.metrics

import java.io.IOException
import java.time.Instant
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.AnswerRefusedException
import local.ringleader.core.Connection
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.Guest
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.LoginRefusedException
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.RecordedMember
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.archive.OpenArchive

/** The engine's loops on virtual time, with a server that is made up here. */
@OptIn(ExperimentalCoroutinesApi::class)
class MetricEngineTest {
    private val remote = "https://example.test:8006"
    private val start = 1_000_000_000L                       // whole seconds, a multiple of ten
    private val nodes = listOf("node-a", "node-b")
    private val alpha = Guest(remote, 100, "alpha", "node-a", "VM", "running")
    private val beta = Guest(remote, 101, "beta", "node-b", "VM", "running")

    private data class Ask(val at: Long, val kind: String, val since: Double?, val history: Boolean = false)

    /** Every node has a sample every ten seconds. Its values are the source: 1 for the export, 2 for a direct read. */
    private inner class Server(val test: TestScope) : MetricGateway {
        val asks = mutableListOf<Ask>()
        var running = 0
        var most = 0
        var takes = 0L
        var ahead = 0.0
        var before: (Ask) -> Unit = {}
        var gate: CompletableDeferred<Unit>? = null
        fun kinds() = asks.map { it.kind }
        fun since(ask: Ask) = ask.since?.let { it - start - ask.at / 1000.0 }

        private suspend fun <T> answer(ask: Ask, reply: () -> T): T {
            asks += ask
            running++; most = maxOf(most, running)
            try { delay(takes); gate?.await(); before(ask); return reply() } finally { running-- }
        }

        private fun now() = start + test.currentTime / 1000.0 + ahead

        override suspend fun export(connection: Connection, since: Double?, history: Boolean, node: String?) =
            answer(Ask(test.currentTime, if (node == null) "export" else "export $node", since, history)) {
                val newest = floor(now() / 10) * 10
                val oldest = maxOf(newest - 1800, since ?: (newest - 10))
                val times = generateSequence(newest) { it - 10 }.takeWhile { it > oldest }.toList().reversed()
                val targets = (if (node == null) nodes else listOf(node)).flatMap { name ->
                    listOf<MetricTarget>(MetricTarget.Node(name)) + listOf(alpha, beta).filter { it.node == name }.map { MetricTarget.Guest(it.resource) }
                }
                MetricBatch(targets.flatMap { target -> times.map { GaugeReading(MetricKey(target, Metric.Cpu), it, 1.0) } })
            }

        override suspend fun guest(connection: Connection, guest: Guest, at: Double) =
            answer(Ask(test.currentTime, "guest ${guest.id}", at)) {
                val target = MetricTarget.Guest(guest.resource)
                MetricBatch(listOf(GaugeReading(MetricKey(target, Metric.Cpu), at, 2.0), GaugeReading(MetricKey(target, Metric.DiskRead, "scsi0"), at, 2.0)))
            }

        override suspend fun node(connection: Connection, node: String, at: Double) = answer(Ask(test.currentTime, node, at)) {
            MetricBatch(listOf(GaugeReading(MetricKey(MetricTarget.Node(node), Metric.Cpu), at, 2.0)))
        }
    }

    private class Saved(val server: String) : OpenArchive {
        val points = mutableListOf<MetricPoint>()
        var closed = 0
        var ahead = 0.0
        /** The clock difference that was known when the first points came. */
        var aheadAtFirst = Double.NaN
        override fun serverAhead(seconds: Double) { ahead = seconds }
        override fun append(points: List<MetricPoint>) { check(closed == 0); if (this.points.isEmpty()) aheadAtFirst = ahead; this.points += points }
        override suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand? = null
        override fun close() { closed++ }
    }

    private inner class Rig(val test: TestScope, direct: Boolean = true, conversion: () -> MetricConversion = plain) {
        val server = Server(test)
        val state = MutableStateFlow(WorkspaceState())
        val expired = mutableListOf<Pair<Long, String?>>()
        var inView = true
        private val open = Connection(remote, "tester@pve!read", "test-only-secret", "")
        fun instant(): Instant = Instant.ofEpochMilli(start * 1000 + test.currentTime)
        val saved = mutableListOf<Saved>()
        val engine = MetricEngine(
            test, state, { open }, { inView }, server.takeIf { direct },
            { epoch, why -> expired += epoch to why; state.value = WorkspaceState(error = why) },
            conversion = conversion,
            inventory = { overview, at -> MetricBatch(overview.guests.map { GaugeReading(MetricKey(MetricTarget.Guest(it.resource), Metric.Cpu), at, 3.0) }) },
            history = { _, _, _ -> InspectionSection(emptyList<HistoryPoint>()) }, clock = ::instant, worker = EmptyCoroutineContext,
            openArchive = { server -> Saved(server).also { saved += it } },
        )

        fun overview(vararg guests: Guest = arrayOf(alpha, beta)) =
            Overview(2, guests.toList(), members = nodes.map { RecordedMember(remote, it, "online", null, 0.2, 4.0, 1, 2, 1, 2, 9) })

        fun connect(epoch: Long = 1, kind: String = DIRECT_PVE_KIND) {
            state.value = WorkspaceState(connected = true, live = true, kind = kind, connectionEpoch = epoch)
            engine.watch(); test.runCurrent()
        }
        fun inventory(vararg guests: Guest = arrayOf(alpha, beta)) {
            state.value = state.value.copy(overview = overview(*guests), updatedAt = instant()); test.runCurrent()
        }
        fun open(epoch: Long = 1, kind: String = DIRECT_PVE_KIND) { connect(epoch, kind); inventory() }
        fun step(millis: Long) { test.advanceTimeBy(millis); test.runCurrent() }
        suspend fun line(target: MetricTarget, metric: Metric = Metric.Cpu, instance: String? = null): MetricBand {
            val key = MetricKey(target, metric, instance)
            return engine.read(MetricRequest(listOf(key), start - 20_000.0, start + 200_000.0)).bands[key] ?: MetricBand.Empty
        }
    }

    private val plain = { MetricConversion { batch, _ -> batch.gauges.map { MetricPoint(it.key, it.time, it.value) } } }

    private fun rig(direct: Boolean = true, conversion: () -> MetricConversion = plain, body: suspend Rig.() -> Unit) = runTest {
        val rig = Rig(this, direct, conversion)
        try { rig.body() } finally { rig.engine.close(); runCurrent() }
        assertEquals(0, rig.server.running)
    }

    private fun target(guest: Guest) = MetricTarget.Guest(guest.resource)

    @Test fun everySessionHasItsOwnSavedHistory() = rig {
        assertEquals(0, saved.size)
        open(epoch = 1)
        step(30_000)
        assertEquals(1, saved.size)
        assertTrue(saved[0].points.isNotEmpty())
        assertEquals(0, saved[0].closed)
        state.value = state.value.copy(connectionEpoch = 2)
        test.runCurrent()
        assertEquals(listOf(1, 0), saved.map { it.closed })
        val before = saved[0].points.size
        step(30_000)
        assertEquals(before, saved[0].points.size)
        state.value = WorkspaceState()
        test.runCurrent()
        assertEquals(listOf(1, 1), saved.map { it.closed })
        assertEquals(2, saved.map { it.server }.size)
        assertEquals(1, saved.map { it.server }.distinct().size)
    }

    @Test fun theLastFiveMinutesComeFirstThenHalfAnHourThenOnlyWhatIsNew() = rig {
        connect()
        assertEquals(emptyList(), server.asks, "nothing is read before the first inventory")
        assertEquals(MetricFeedMode.Idle, engine.feed.value.mode)
        inventory()
        assertEquals(listOf(-300.0), server.asks.map(server::since))
        assertEquals(30, line(target(alpha)).size)
        assertEquals(MetricFeedMode.Export, engine.feed.value.mode)
        val version = engine.feed.value.version
        step(1_000)
        assertEquals(listOf(-300.0, -1800.0), server.asks.map(server::since))
        assertEquals(180, line(target(alpha)).size)
        assertTrue(engine.feed.value.version > version)
        assertEquals(start.toDouble(), engine.feed.value.newest)
        step(10_000); step(10_000)
        assertEquals(listOf(start.toDouble(), start + 10.0), server.asks.drop(2).map { it.since })
        assertEquals(listOf(11_000L, 21_000L), server.asks.drop(2).map { it.at })
        assertTrue(server.asks.all { it.history })
        val band = line(MetricTarget.Node("node-b"))
        assertEquals(182, band.size)
        assertTrue(band.avg.none { it.isNaN() })
    }

    @Test fun aReplyThatIsTooLargeIsReadNodeByNode() = rig {
        server.before = { if (it.kind == "export" && it.since != null && it.since < start - 200) throw AnswerRefusedException("too large") }
        open()
        assertEquals(listOf("export", "export node-a"), server.kinds())
        step(500)
        assertEquals("export node-b", server.kinds().last())
        assertEquals(30, line(target(alpha)).size)
        assertEquals(30, line(target(beta)).size)
        step(5_000)
        assertEquals(listOf("export node-a", "export node-b"), server.kinds().drop(3), "the longer part does not try the whole again")
        assertEquals(180, line(target(beta)).size)
        step(10_000)
        assertEquals("export", server.kinds().last())
        assertEquals(1, server.most)
        assertNull(engine.feed.value.note)
    }

    @Test fun aNodeThatIsAlwaysTooLargeDoesNotStopTheNewSamples() = rig {
        server.before = { if (it.since != null && it.since < start - 60) throw AnswerRefusedException("too large") }
        open(); step(30_000)
        assertNull(server.asks.last { it.since == null }.since)
        assertTrue(line(target(alpha)).size >= 2)
        assertEquals("export", server.kinds().last())
        assertEquals(emptyList(), expired)
    }

    @Test fun withoutTheRightTheInventoryIsUsedAndTheExportIsNotAskedAgain() = rig {
        server.before = { throw GuestPermissionException() }
        open()
        assertEquals(MetricFeedMode.Inventory, engine.feed.value.mode)
        assertEquals(METRIC_NOTE_EXPORT, engine.feed.value.note)
        assertEquals(1, line(target(alpha)).size, "the inventory already read counts")
        repeat(6) { step(5_000); inventory() }
        assertEquals(1, server.asks.size)
        assertEquals(4, line(target(alpha)).size, "one sample every ten seconds, however fast the inventory is read")
        assertEquals(listOf(MetricSource.Inventory), line(target(alpha)).stretches.map { it.source })
        assertEquals(emptyList(), expired, "a refusal never ends the session")
        assertTrue(state.value.connected)
        // Pausing and going on does not ask again; a new session does.
        state.value = state.value.copy(live = false); step(1_000)
        assertEquals(MetricFeedMode.Idle, engine.feed.value.mode)
        state.value = state.value.copy(live = true); step(1_000)
        assertEquals(1, server.asks.size)
        assertEquals(METRIC_NOTE_EXPORT, engine.feed.value.note)
        open(epoch = 2)
        assertEquals(2, server.asks.size)
    }

    @Test fun anOlderServerIsNotAskedAgain() {
        for (code in listOf(400, 404, 501)) rig {
            server.before = { error("The server returned HTTP $code.") }
            open(); step(60_000)
            assertEquals(1, server.asks.size, "HTTP $code")
            assertEquals(MetricFeedMode.Inventory, engine.feed.value.mode)
        }
        rig {
            server.before = { error("The server returned HTTP 502.") }
            open(); step(60_000)
            assertTrue(server.asks.size > 1)
            assertEquals(MetricFeedMode.Idle, engine.feed.value.mode)
        }
    }

    @Test fun aServerThatAnsweredBeforeIsNotTakenForAnOlderOne() = rig {
        open(); step(1_000)
        server.before = { error("The server returned HTTP 501.") }
        step(10_000)
        server.before = {}
        step(10_000)
        assertEquals(MetricFeedMode.Export, engine.feed.value.mode)
        assertEquals(start.toDouble(), server.asks.last().since, "nothing in between is lost")
    }

    @Test fun datacenterManagerUsesTheInventory() = rig {
        open(kind = PDM_KIND)
        val owner = Any()
        engine.focus(owner, target(alpha)); step(10_000)
        assertEquals(emptyList(), server.asks)
        assertEquals(MetricFeedMode.Datacenter, engine.feed.value.mode)
        assertEquals(METRIC_NOTE_PDM, engine.feed.value.note)
        assertEquals(1, line(target(alpha)).size)
    }

    @Test fun withoutAGatewayOnlyTheInventoryIsRecorded() = rig(direct = false) {
        open()
        assertEquals(1, line(target(alpha)).size)
        assertNull(engine.feed.value.note)
        test.advanceUntilIdle()                              // no loop of its own
        assertEquals(0, test.currentTime)
    }

    @Test fun anExpiredSessionEndsAsTheLiveLoopEndsIt() {
        rig {
            open(); step(1_000)
            server.before = { throw SessionExpiredException() }
            step(10_000)
            assertEquals(listOf<Pair<Long, String?>>(1L to SessionExpiredException().message), expired)
            val asked = server.asks.size
            step(60_000)
            assertEquals(asked, server.asks.size)
            assertEquals(0, line(target(alpha)).size, "nothing of a closed session stays")
        }
        rig {
            open(); step(1_000)
            server.before = { if (it.kind.startsWith("guest")) throw LoginRefusedException("No longer valid") }
            engine.focus(this, target(alpha)); step(2_000)
            assertEquals(listOf<Pair<Long, String?>>(1L to "No longer valid"), expired)
        }
    }

    @Test fun aSessionInTheBackgroundKeepsTheExportButNotThePage() = rig {
        open(); engine.focus(this, target(alpha)); step(4_000)
        assertTrue("guest 100" in server.kinds())
        inView = false; step(1_999)
        server.asks.clear()
        step(20_000)
        assertEquals(setOf("export"), server.kinds().toSet())
        inView = true; step(2_000)
        assertEquals("guest 100", server.kinds().last { it.startsWith("guest") })
    }

    @Test fun theLastFocusedTargetIsReadAtItsOwnPace() = rig {
        open(); step(1_000)
        val first = Any()
        val second = Any()
        fun asked(millis: Long): List<String> { server.asks.clear(); step(millis); return server.kinds().filter { !it.startsWith("export") } }
        engine.focus(first, target(alpha))
        assertEquals(List(5) { "guest 100" }, asked(9_999))
        engine.focus(second, MetricTarget.Node("node-b"))
        assertEquals(List(2) { "node-b" }, asked(9_999))
        engine.release(second)
        assertEquals(List(3) { "guest 100" }, asked(5_000))
        engine.focus(second, target(beta))
        engine.focus(first, target(alpha))                   // asked for last again
        assertEquals(setOf("guest 100"), asked(4_000).toSet())
        engine.release(first)
        assertEquals(setOf("guest 101"), asked(4_000).toSet())
        engine.release(second)
        assertEquals(emptyList(), asked(20_000))
        engine.release(second)
    }

    @Test fun aGuestThatStoppedOrLeftIsNotRead() = rig {
        open(); engine.focus(this, target(alpha)); step(4_000)
        inventory(alpha.copy(status = "stopped"), beta)
        server.asks.clear(); step(8_000)
        assertTrue(server.kinds().none { it.startsWith("guest") })
        inventory(beta); step(8_000)
        assertTrue(server.kinds().none { it.startsWith("guest") })
        inventory(); step(2_000)
        assertTrue("guest 100" in server.kinds())
    }

    @Test fun aPageWithoutTheRightLeavesTheRestAlone() = rig {
        server.before = { if (it.kind.startsWith("guest")) throw GuestPermissionException() }
        open(); engine.focus(this, target(alpha)); step(30_000)
        assertEquals(1, server.kinds().count { it.startsWith("guest") })
        assertEquals(MetricFeedMode.Export, engine.feed.value.mode)
        assertTrue(state.value.connected)
    }

    @Test fun directReadingsReplaceTheExportWhileTheyLast() = rig {
        open(); step(5_000)
        val owner = Any()
        engine.focus(owner, target(alpha)); step(40_000)
        engine.release(owner); step(40_000)
        val band = line(target(alpha))
        assertEquals(listOf(MetricSource.Export, MetricSource.Live, MetricSource.Export), band.stretches.map { it.source })
        assertEquals(listOf(10.0, 2.0, 10.0), band.stretches.map { it.step })
        assertEquals(listOf(1.0, 2.0, 1.0), band.avg.toList().fold(emptyList<Double>()) { runs, v -> if (runs.lastOrNull() == v) runs else runs + v })
        assertTrue(line(target(beta)).avg.all { it == 1.0 }, "the other lines stay on the export")
        assertTrue(line(target(alpha), Metric.DiskRead, "scsi0").size > 15)
    }

    @Test fun whenDirectReadingsFailTheExportFillsIn() = rig {
        open(); step(5_000)
        engine.focus(this, target(alpha)); step(10_000)
        server.before = { if (it.kind.startsWith("guest")) throw IOException("down") }
        step(60_000)
        val band = line(target(alpha))
        assertEquals(MetricSource.Export, band.stretches.last().source)
        assertTrue(band.avg.none { it.isNaN() })
    }

    @Test fun aNewSessionStartsEmptyAndALateAnswerIsDropped() = rig {
        open(); step(1_000)
        assertTrue(line(target(alpha)).size > 100)
        val version = engine.feed.value.version
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        step(10_000)                                         // one answer on its way
        connect(epoch = 2)
        gate.complete(Unit); step(0)
        assertEquals(0, line(target(alpha)).size)
        assertTrue(engine.feed.value.version > version)
        assertNull(engine.feed.value.newest)
        server.asks.clear(); inventory()
        assertEquals(listOf(-300.0), server.asks.map(server::since), "the new session reads its own past")
    }

    @Test fun aCertificateHoldAndAPauseStopEveryRead() = rig {
        open(); engine.focus(this, target(alpha)); step(5_000)
        for (stop in listOf<(WorkspaceState) -> WorkspaceState>({ it.copy(certificateHold = true) }, { it.copy(live = false) })) {
            val before = state.value
            state.value = stop(before); step(0)
            server.asks.clear(); step(60_000)
            assertEquals(emptyList(), server.asks)
            assertTrue(line(target(alpha)).size > 100, "what was read stays")
            state.value = before; step(0)
            assertTrue(server.asks.isNotEmpty())
            step(3_000)
        }
    }

    @Test fun aSlowServerIsAskedLessOftenAndNeverTwiceAtOnce() = rig {
        server.takes = 5_000
        open(); step(200_000)
        val starts = server.asks.map { it.at }
        assertTrue(starts.zipWithNext().all { (a, b) -> b - a >= 20_000 }, "$starts")
        assertEquals(1, server.most)
        server.takes = 100; step(60_000)
        assertEquals(10_000, server.asks.takeLast(2).let { (a, b) -> b.at - a.at })
    }

    @Test fun failuresBackOffAndSaySoUntilTheReadingsReturn() = rig {
        open(); step(1_000)
        server.before = { throw IOException("down") }
        server.asks.clear(); step(200_000)
        assertEquals(listOf(10_000L, 10_000L, 20_000L, 40_000L, 60_000L), server.asks.map { it.at }.zipWithNext { a, b -> b - a }.take(5))
        assertEquals(METRIC_NOTE_WAITING, engine.feed.value.note)
        assertTrue(state.value.connected)
        server.before = {}; step(60_000)
        assertNull(engine.feed.value.note)
        assertTrue(line(target(alpha)).avg.none { it.isNaN() }, "the server kept what was missed")
    }

    @Test fun aLongPauseLeavesAGapOnlyWhereTheServerHasNothing() = rig {
        open(); step(1_000)
        state.value = state.value.copy(live = false); step(3_600_000)
        state.value = state.value.copy(live = true); step(20_000)
        val band = line(target(alpha))
        assertEquals(1, band.avg.count { it.isNaN() })
        assertTrue(band.avg.none { it == 0.0 })
    }

    @Test fun aServerWithAnotherClockIsStillReadFromItsOwnPast() = rig {
        server.ahead = -7_200.0
        open(); step(5_000)
        assertNull(server.asks[1].since, "the newest samples show the server's time")
        assertTrue(line(target(alpha)).size >= 180)
        engine.focus(this, target(alpha)); step(6_000)
        val live = assertNotNull(line(target(alpha)).stretches.lastOrNull())
        assertEquals(MetricSource.Live, live.source)
        assertTrue(live.from in start - 7_215.0..start - 7_170.0, "direct readings use the server's time: ${live.from - start}")
        assertTrue(line(target(alpha)).avg.none { it.isNaN() })
    }

    @Test fun closingEndsEveryLoop() = rig {
        open(); engine.focus(this, target(alpha)); step(3_000)
        engine.close(); server.asks.clear()
        test.advanceUntilIdle()
        assertEquals(emptyList(), server.asks)
        engine.focus(this, target(beta))
        test.advanceUntilIdle()
        assertEquals(emptyList(), server.asks)
    }

    @Test fun theServersClockIsToldToThePageAndTheArchive() = rig {
        server.ahead = 7_200.0
        open(); step(15_000)
        assertTrue(engine.feed.value.serverAhead in 7_185.0..7_200.0, "${engine.feed.value.serverAhead}")
        assertEquals(engine.feed.value.serverAhead, saved[0].ahead)
        assertTrue(saved[0].aheadAtFirst > 7_000, "known before the first sample is saved")
        state.value = WorkspaceState(); test.runCurrent()
        assertEquals(0.0, engine.feed.value.serverAhead)
    }

    @Test fun aReadStoppedWhileItIsConvertedLosesNothing() {
        var during = {}
        // Like the real conversion, this one gives every sample only once.
        rig(conversion = { val rates = MetricRates(); MetricConversion { batch, repeats -> rates.convert(batch, repeats).also { during() } } }) {
            open(); step(1_000)
            during = { during = {}; state.value = state.value.copy(live = false) }
            step(10_000)
            assertTrue(!state.value.live)
            assertTrue((start + 10.0) !in line(target(alpha)).times.toList())
            state.value = state.value.copy(live = true); step(20_000)
            val band = line(target(alpha))
            assertTrue(band.times.toList().containsAll(listOf(start + 10.0, start + 20.0)))
            assertTrue(band.avg.none { it.isNaN() })
        }
    }
}
