package local.ringleader.core.metrics

import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.guesthelper.GUEST_HELPER_OUTDATED
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperPlace

/** When the paired Engines are asked, for what, and when never again. */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineMetricFeedTest {
    private val start = 1_000_000_020L                       // whole seconds, a multiple of sixty
    private val minute = 60_000L

    private inner class Rig(val test: TestScope) {
        val engines = FakeEngines(test, start)
        var inView = true
        val off = HashSet<MetricTarget>()
        var shift = 0.0
        var recorded = 0
        val feed = EngineMetricFeed(
            engines, targetOf = { engineTarget(it.place, FAKE_SERVER) }, running = { it !in off }, allowed = { inView },
            clock = { start + test.currentTime / 1000.0 }, shift = { shift }, worker = EmptyCoroutineContext, recorded = { recorded++ },
        )
        fun target(id: Int) = engineTarget(guestPlace(id), FAKE_SERVER)!!
        fun open(vararg ids: Int) {
            engines.pair(*ids.map { fakeLink(guestPlace(it), "$it") }.toTypedArray())
            feed.start(test); test.runCurrent()
        }
        fun step(millis: Long) { test.advanceTimeBy(millis); test.runCurrent() }
        fun line(id: Int, metric: Metric, instance: String? = null) =
            feed.store.rows(MetricKey(MetricTarget.Inside(target(id)), metric, instance), 0.0, 2e9)
        fun state(id: Int) = feed.engines.value.getValue(target(id))
        fun MetricRows.times() = (0 until size).filter(::hasValue).map { time(it) }
        fun MetricRows.values() = (0 until size).filter(::hasValue).map { avg(it) }
    }

    private fun rig(body: suspend Rig.() -> Unit) = runTest {
        val rig = Rig(this)
        try { rig.body() } finally { rig.feed.stop(); runCurrent() }
        assertEquals(0, rig.engines.running.values.sum(), "nothing is left under way")
    }

    @Test fun firstWhoItIsThenHalfAnHourThenADay() = rig {
        engines.page = 500
        open(100); step(10_000)
        val asks = engines.of("100")
        assertNull(asks[0].step, "who it is comes first")
        assertEquals(10, asks[1].step)
        assertTrue(asks[1].since!! in start * 1000 - 30 * minute..start * 1000 - 29 * minute)
        val day = asks.filter { it.step == 60 }
        assertEquals(0L, day.first().since)
        assertEquals(3, day.size, "1441 rows in parts of 500")
        assertEquals(day.map { it.since }.sortedBy { it }, day.map { it.since })
        assertEquals(1, asks.count { it.step == 10 }, "nobody looks, so the fine rows are read once")
        val load = line(100, Metric.Load1).times()
        assertTrue(load.first() <= start - 86_300 && load.last() >= start, "${load.first()} ${load.last()}")
        assertEquals(load.sorted().distinct(), load, "no moment twice")
        assertEquals(EngineMetricStatus.Reading, state(100).status)
        assertEquals(listOf("0.3.1", 8, mapOf("cpu" to 90.0), null), state(100).let { listOf(it.version, it.cores, it.limits, it.note) })
        assertTrue(recorded > 0)
    }

    @Test fun theOpenPageIsReadEveryTwoSecondsAndTheOthersOnceAMinute() = rig {
        open(100, 101); step(minute)
        engines.asks.clear()
        feed.look(target(100)); step(minute)
        assertEquals(setOf(60), engines.of("101").map { it.step }.toSet())
        assertEquals(1, engines.of("101").size)
        val fine = engines.of("100").filter { it.step == 10 }
        assertTrue(fine.size in 29..31, "${fine.size}")
        assertTrue(fine.zipWithNext().all { (a, b) -> b.at - a.at >= 2000 })
        engines.asks.clear()
        feed.look(null); step(2 * minute)
        assertTrue(engines.asks.all { it.step == 60 } && engines.of("100").size in 2..3, engines.asks.toString())
    }

    @Test fun ratesAreExactAcrossAnswers() = rig {
        open(100); feed.look(target(100)); step(5 * minute)
        val rates = line(100, Metric.NetIn, "eno1").values()
        assertTrue(rates.size > 1400 && rates.all { kotlin.math.abs(it - 100) < 1e-6 }, "${rates.size} ${rates.minOrNull()} ${rates.maxOrNull()}")
    }

    @Test fun threeAtOnceAndOneOfThemIsForTheOpenPage() = rig {
        engines.takes = 400
        open(*(100..109).toList().toIntArray()); step(200)
        assertEquals(2, engines.most, "in the background")
        feed.look(target(109)); step(10)
        assertEquals("109", engines.asks.last().id, "the open page does not wait for the others")
        step(2 * minute)
        assertEquals(3, engines.most)
        assertEquals(10, engines.asks.map { it.id }.toSet().size)
    }

    @Test fun aRefusedTokenOrAnotherCertificateIsNeverTriedAgain() {
        for (failure in listOf(GuestHelperFailure.WrongToken, GuestHelperFailure.LockedOut, GuestHelperFailure.CertificateChanged)) rig {
            engines.refuse = { failure }
            open(100); feed.look(target(100))
            step(120 * minute); feed.look(null); feed.look(target(100)); step(minute)
            assertEquals(1, engines.asks.size, "$failure")
            val expected = if (failure == GuestHelperFailure.CertificateChanged) EngineMetricStatus.CertificateChanged else EngineMetricStatus.TokenRefused
            assertEquals(expected, state(100).status)
            assertTrue(state(100).note!!.contains("pair it again", ignoreCase = true))
            // Paired anew: another record.
            engines.refuse = { null }
            engines.pair(fakeLink(guestPlace(100), "new")); step(5000)
            assertEquals(EngineMetricStatus.Reading, state(100).status)
        }
    }

    @Test fun aTokenRefusedInTheMiddleEndsTheReadingToo() = rig {
        open(100); feed.look(target(100)); step(minute)
        engines.refuse = { GuestHelperFailure.WrongToken }
        engines.asks.clear(); step(60 * minute)
        assertEquals(1, engines.asks.size)
    }

    @Test fun aSafeWithoutTheTokenIsAskedAgainOnlyWhenAPageOpens() = rig {
        engines.refuse = { GuestHelperFailure.NoToken }
        open(100); step(60 * minute)
        assertEquals(1, engines.asks.size)
        assertEquals(ENGINE_NOTE_NO_TOKEN, state(100).note)
        engines.refuse = { null }
        feed.look(target(100)); step(5000)
        assertEquals(EngineMetricStatus.Reading, state(100).status)
    }

    @Test fun anOldEngineSaysWhatToDoAndIsAskedRarely() = rig {
        open(100)
        engines.refuse = { GuestHelperFailure.Outdated }
        feed.look(target(100)); step(60 * minute)
        assertEquals(EngineMetricStatus.Outdated, state(100).status)
        assertEquals(GUEST_HELPER_OUTDATED, state(100).note)
        assertTrue(engines.asks.size in 2..12, "${engines.asks.size}")
    }

    @Test fun anEngineThatDoesNotAnswerIsAskedLessAndLess() = rig {
        engines.refuse = { GuestHelperFailure.Unreachable }
        open(100); step(1)
        assertEquals(EngineMetricStatus.Unreachable, state(100).status)
        step(60 * minute)
        assertTrue(engines.asks.size in 5..61, "${engines.asks.size}")
        engines.refuse = { null }; step(10 * minute)
        assertEquals(EngineMetricStatus.Reading, state(100).status)
        assertNull(state(100).note)
    }

    @Test fun nothingIsAskedWhenNobodySeesTheWindowOrTheGuestIsOff() = rig {
        inView = false
        off += target(101)
        open(100, 101); step(10 * minute)
        assertTrue(engines.asks.isEmpty())
        inView = true; step(10_000)
        assertEquals(setOf("100"), engines.asks.map { it.id }.toSet())
        assertEquals(ENGINE_NOTE_GUEST_OFF, state(101).note)
        off.clear(); step(10_000)
        assertEquals(EngineMetricStatus.Reading, state(101).status)
    }

    @Test fun anotherServersEngineAndWslAreNotAsked() = rig {
        val places = listOf(guestPlace(100, "https://other.test:8006"), GuestHelperPlace.Node("node-a", remote = "https://other.test:8006"),
            GuestHelperPlace.Node("node-a"))
        engines.pair(*places.map { fakeLink(it) }.toTypedArray(), fakeLink(GuestHelperPlace.Wsl("Lab")))
        feed.start(test); step(10 * minute)
        assertTrue(engines.asks.isEmpty() && feed.engines.value.isEmpty())
        engines.pair(fakeLink(GuestHelperPlace.Node("node-a", remote = FAKE_SERVER))); step(1000)
        assertEquals(setOf<MetricTarget>(MetricTarget.Node("node-a")), feed.engines.value.keys)
        assertTrue(engines.asks.isNotEmpty())
    }

    @Test fun theEnginesTimesArePutOnThisComputersClock() = rig {
        engines.ahead = 3600.0
        open(100); step(5000)
        val times = line(100, Metric.Load1).times()
        assertTrue(times.last() in start - 1.0..start + 6.0, "${times.last() - start}")
        assertTrue(kotlin.math.abs(state(100).newest!! - times.last()) < 1.0)
        assertTrue(times.first() >= start - 86_460)
    }

    @Test fun aRestartMakesNoRateAndTheReadingGoesOn() = rig {
        open(100); feed.look(target(100)); step(minute)
        val before = line(100, Metric.NetIn, "eno1").values().size
        // It starts again: another run, and its counter from zero.
        engines.run = "b"; engines.born = start + 60
        step(minute)
        val rates = line(100, Metric.NetIn, "eno1").values()
        assertTrue(rates.size > before)
        assertTrue(rates.all { kotlin.math.abs(it - 100) < 1e-6 }, "${rates.minOrNull()} ${rates.maxOrNull()}")
        assertEquals(EngineMetricStatus.Reading, state(100).status)
    }

    @Test fun anAnswerWithoutAnEndIsStopped() = rig {
        engines.endless = true; engines.page = 1
        open(100)
        var seconds = 0
        while (state(100).status != EngineMetricStatus.Unreachable && seconds++ < 180) step(1000)
        assertEquals(EngineMetricStatus.Unreachable, state(100).status)
        assertTrue(engines.asks.size in 65..200, "${engines.asks.size}")
        val asked = engines.asks.size; step(30_000)
        assertEquals(asked, engines.asks.size, "and then it is left alone for a while")
    }

    @Test fun unpairingAndTheEndOfTheSessionForgetEverything() = rig {
        open(100, 101); step(minute)
        engines.pair(fakeLink(guestPlace(101), "101")); step(1)
        assertEquals(setOf(target(101)), feed.engines.value.keys)
        assertEquals(0, line(100, Metric.Load1).size)
        assertTrue(line(101, Metric.Load1).size > 0)
        feed.stop()
        engines.asks.clear(); step(10 * minute)
        assertTrue(engines.asks.isEmpty() && feed.engines.value.isEmpty())
        assertEquals(0, line(101, Metric.Load1).size)
    }
}
