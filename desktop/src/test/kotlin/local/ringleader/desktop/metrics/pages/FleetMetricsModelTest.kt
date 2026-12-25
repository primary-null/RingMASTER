package local.ringleader.desktop.metrics.pages

import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FleetMetricsModelTest {
    private val origin = "https://pve.example:8006"

    private fun guest(
        id: Int,
        name: String,
        node: String = "pve1",
        scope: String = "",
        kind: String = "VM",
        tags: List<String> = emptyList(),
        memLimit: Long? = 4L * 1024 * 1024 * 1024,
    ) = Guest(
        remote = origin,
        id = id,
        name = name,
        node = node,
        kind = kind,
        status = "running",
        scope = scope,
        tags = tags,
        metrics = GuestListMetrics(memoryLimitBytes = memLimit),
    )

    private fun band(times: DoubleArray, vararg values: Double): MetricBand = MetricBand(times, values)

    @Test fun rankingSortsByAverageHandlesGapsAndTiesAndNeverTreatsMissingAsZero() {
        val times = doubleArrayOf(1000.0, 1010.0, 1020.0)
        val gBusy = guest(101, "api")
        val gTieB = guest(102, "beta")
        val gTieA = guest(103, "alpha")
        val gZero = guest(104, "idle")
        val gGapOnly = guest(105, "silent")
        val gMissing = guest(106, "absent")

        val bands = mapOf(
            // Average over finite points: (0.6 + 0.8) / 2 = 0.7 (gap at index 1 ignored, not 0).
            MetricKey(MetricTarget.Guest(gBusy.resource), Metric.Cpu) to band(times, 0.60, Double.NaN, 0.80),
            MetricKey(MetricTarget.Guest(gTieB.resource), Metric.Cpu) to band(times, 0.40, 0.40, 0.40),
            MetricKey(MetricTarget.Guest(gTieA.resource), Metric.Cpu) to band(times, 0.40, 0.40, 0.40),
            MetricKey(MetricTarget.Guest(gZero.resource), Metric.Cpu) to band(times, 0.0, 0.0, 0.0),
            MetricKey(MetricTarget.Guest(gGapOnly.resource), Metric.Cpu) to band(times, Double.NaN, Double.NaN, Double.NaN),
        )

        val ranked = rankGuests(
            guests = listOf(gMissing, gGapOnly, gZero, gTieB, gTieA, gBusy),
            bands = bands,
            metric = FleetMetric.Cpu,
            from = 1000.0,
            to = 1020.0,
            showCluster = false,
        )

        // Highest avg first; ties broken by name ascending; 0.0 sorts before missing/NaN; missing sorted by name.
        assertEquals(
            listOf("api", "alpha", "beta", "idle", "absent", "silent"),
            ranked.map { it.guest.name },
        )
        assertEquals(0.70, ranked[0].average!!, 1e-6)
        assertEquals(0.0, ranked[3].average!!, 1e-6)
        assertNull(ranked[4].average)
        assertFalse(ranked[4].hasReadings)
        assertNull(ranked[5].average)
        assertFalse(ranked[5].hasReadings)

        // Busiest top-5 omits guests with no readings (never treats them as zero).
        val top = topBusiestGuests(
            guests = listOf(gMissing, gGapOnly, gZero, gTieB, gTieA, gBusy),
            bands = bands,
            metric = FleetMetric.Cpu,
            from = 1000.0,
            to = 1020.0,
            showCluster = false,
        )
        assertEquals(listOf("api", "alpha", "beta", "idle"), top.map { it.guest.name })
    }

    @Test fun combineRatioAndSumPreserveGapsWithoutInventingZero() {
        val times = doubleArrayOf(100.0, 110.0, 120.0)
        val used = band(times, 2e9, Double.NaN, 3e9)
        val total = band(times, 4e9, 4e9, 0.0)
        val ratio = combineRatioBand(used, total, fallbackTotal = null)
        assertEquals(0.5, ratio.avg[0], 1e-9)
        assertTrue(ratio.avg[1].isNaN(), "NaN used stays gap")
        assertTrue(ratio.avg[2].isNaN(), "zero total stays gap")

        val read = band(times, 10e6, Double.NaN, 20e6)
        val write = band(times, 5e6, 7e6, 30e6)
        val sum = combineSumBand(read, write)
        assertEquals(15e6, sum.avg[0], 1e-6)
        assertTrue(sum.avg[1].isNaN(), "gap in one direction keeps gap")
        assertEquals(50e6, sum.avg[2], 1e-6)
    }

    @Test fun sameVmidInDifferentClustersStayDistinctAndShowClusterName() {
        val times = doubleArrayOf(2000.0, 2010.0)
        val east = guest(100, "db", node = "pve1", scope = "cluster-east")
        val west = guest(100, "db", node = "pve1", scope = "cluster-west")
        assertNotEquals(east.resource, west.resource)

        val eastTarget = FleetTarget.GuestTarget(east.resource)
        val westTarget = FleetTarget.GuestTarget(west.resource)
        assertNotEquals(eastTarget.stableId, westTarget.stableId)

        val bands = mapOf(
            MetricKey(MetricTarget.Guest(east.resource), Metric.Cpu) to band(times, 0.25, 0.25),
            MetricKey(MetricTarget.Guest(west.resource), Metric.Cpu) to band(times, 0.75, 0.75),
        )
        var slots = emptyMap<FleetTarget, Int>()
        slots = addComparisonSlot(slots, eastTarget)
        slots = addComparisonSlot(slots, westTarget)

        val snap = buildFleetSnapshot(
            runningGuests = listOf(east, west),
            nodes = listOf(FleetNodeInfo("pve1", "cluster-east"), FleetNodeInfo("pve1", "cluster-west")),
            bands = bands,
            metric = FleetMetric.Cpu,
            from = 2000.0,
            to = 2010.0,
            query = "",
            nodeFilter = null,
            showAll = false,
            comparisonSlots = slots,
            showCluster = true,
            busiestGuestsPool = listOf(east, west),
            busiestPartial = false,
            answerNote = null,
        )

        assertEquals(2, snap.visibleGuests.size)
        assertEquals("db · cluster-west", snap.visibleGuests[0].displayName)
        assertEquals("db · cluster-east", snap.visibleGuests[1].displayName)
        assertEquals(2, snap.comparison.size)
        assertEquals(0, snap.comparison[0].slot)
        assertEquals(1, snap.comparison[1].slot)
        assertEquals("db · cluster-east", snap.comparison[0].label)
        assertEquals("db · cluster-west", snap.comparison[1].label)

        // Node filter differentiates pve1 in cluster-east vs cluster-west.
        assertTrue(matchesGuestFilter(east, "", "cluster-east / pve1"))
        assertFalse(matchesGuestFilter(west, "", "cluster-east / pve1"))
    }

    @Test fun comparisonSlotsStayStickyAndCapAtSix() {
        val targets = (1..7).map { FleetTarget.GuestTarget(guest(100 + it, "g$it").resource) }
        var slots = emptyMap<FleetTarget, Int>()
        targets.forEach { slots = addComparisonSlot(slots, it) }
        assertEquals(MAX_COMPARISON_TARGETS, slots.size)
        assertFalse(targets[6] in slots, "7th target must not be added")

        // Removing slot 1 keeps slots 0, 2, 3, 4, 5 unchanged on their targets.
        slots = removeComparisonSlot(slots, targets[1])
        assertEquals(0, slots[targets[0]])
        assertEquals(2, slots[targets[2]])
        assertEquals(3, slots[targets[3]])
        assertEquals(4, slots[targets[4]])
        assertEquals(5, slots[targets[5]])

        // Adding the 7th target reuses freed slot 1 without disturbing others.
        slots = addComparisonSlot(slots, targets[6])
        assertEquals(1, slots[targets[6]])
        assertEquals(0, slots[targets[0]])
        assertEquals(2, slots[targets[2]])
    }

    @Test fun filterMatchesNameVmidNodeScopeAndTags() {
        val g = guest(204, "postgres-main", node = "pve-east", scope = "prod-cluster", tags = listOf("database", "tier1"))
        assertTrue(matchesGuestFilter(g, "postgres", null))
        assertTrue(matchesGuestFilter(g, "204", null))
        assertTrue(matchesGuestFilter(g, "pve-east", null))
        assertTrue(matchesGuestFilter(g, "prod-cluster", null))
        assertTrue(matchesGuestFilter(g, "database", null))
        assertTrue(matchesGuestFilter(g, "tier1 204", null))
        assertFalse(matchesGuestFilter(g, "redis", null))
    }
}
