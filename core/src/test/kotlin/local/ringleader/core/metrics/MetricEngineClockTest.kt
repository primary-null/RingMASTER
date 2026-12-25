package local.ringleader.core.metrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Where the next read starts when the nodes of a cluster do not agree on the moment. */
class MetricEngineClockTest {
    private val clock = ServerClock()
    private fun hear(now: Double, vararg nodes: Pair<String, Double>) =
        clock.heard(MetricBatch(nodes.map { (name, time) -> GaugeReading(MetricKey(MetricTarget.Node(name), Metric.Cpu), time, 0.1) }), now)

    @Test fun theReadStartsAtTheNodeFurthestBehind() {
        assertNull(clock.since(1000.0))
        hear(1000.0, "a" to 999.0, "b" to 991.0)
        assertEquals(991.0, clock.since(1000.0))
        assertEquals(999.0, clock.newest(1000.0))
        assertEquals(0.0, clock.offset)
    }

    @Test fun aNodeThatIsSwitchedOffIsNotWaitedFor() {
        hear(1000.0, "a" to 999.0, "b" to 991.0)
        for (i in 1..10) hear(1000.0 + i * 10, "a" to 999.0 + i * 10)
        assertEquals(1099.0, clock.since(1100.0))
    }

    @Test fun oneNodeWithAWrongClockDoesNotLeadTheOthers() {
        hear(1000.0, "a" to 999.0, "b" to 995.0, "c" to 90_000.0)
        assertEquals(995.0, clock.since(1000.0))
        assertEquals(999.0, clock.newest(1000.0))
        assertEquals(0.0, clock.offset)
        clock.clear()
        hear(1000.0, "a" to 999.0, "b" to 995.0, "c" to 10.0)
        assertEquals(995.0, clock.since(1000.0))
    }

    @Test fun aServerClockThatDiffersIsFollowedSteadily() {
        hear(10_000.0, "a" to 6400.0)
        val offset = clock.offset
        assertEquals(-3600.0, offset)
        for (i in 1..30) hear(10_000.0 + i * 10, "a" to 6400.0 + i * 10 + i % 3)
        assertEquals(offset, clock.offset, "a steady offset keeps rates exact")
    }

    @Test fun aSlowReadRestsThreeTimesAsLong() {
        val pace = MetricPace(10_000)
        assertEquals(9_000, pace.afterSuccess(1_000))
        assertEquals(7_500, pace.afterSuccess(2_500))
        assertEquals(15_000, pace.afterSuccess(5_000))
        assertEquals(90_000, pace.afterSuccess(600_000))
        assertEquals(listOf(10_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), List(6) { pace.afterFailure() })
        pace.afterSuccess(0)
        assertEquals(10_000, pace.afterFailure())
    }
}
