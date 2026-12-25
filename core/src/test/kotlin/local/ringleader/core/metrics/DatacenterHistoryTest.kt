package local.ringleader.core.metrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.FleetRemote
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.HistoryPoint
import local.ringleader.core.InspectionSection
import local.ringleader.core.Overview
import local.ringleader.core.PdmBackupHost
import local.ringleader.core.PdmNode
import local.ringleader.core.PdmResources
import local.ringleader.core.PdmStorage
import local.ringleader.core.PdmStore
import local.ringleader.core.ResourceId

/** How often Datacenter Manager is asked for history, in what order, and what a cluster that hangs does to the others. */
@OptIn(ExperimentalCoroutinesApi::class)
class DatacenterHistoryTest {
    private val remote = "https://pdm.example.test:8443"
    private val start = 1_000_000_000.0
    private fun vm(scope: String, id: Int) = MetricTarget.Guest(ResourceId(remote, scope, "VM", id))

    private inner class Rig(val test: TestScope) {
        val asks = mutableListOf<String>()
        val silent = HashMap<String, String>()
        var takes: (MetricTarget, String) -> Long = { _, _ -> 0L }
        var error: (MetricTarget) -> String? = { null }
        var running = 0
        var most = 0
        fun now() = start + test.currentTime / 1000.0
        val history = DatacenterHistory({ target, timeframe, cf ->
            asks += "${target.cluster} $timeframe $cf"
            running++; most = maxOf(most, running)
            try { delay(takes(target, timeframe)) } finally { running-- }
            error(target)?.let { InspectionSection(error = it) } ?: InspectionSection(listOf(HistoryPoint(start - 3600, mapOf("cpu" to 0.5))))
        }, ::now) { silent[it] }
        fun count(part: String) = asks.count { part in it }
    }

    @Test fun twoHundredGuestsTakeOneCollectionForEachClusterAndOneReadEach() = runTest {
        val rig = Rig(this)
        rig.takes = { _, _ -> 10 }
        val targets = (100 until 200).flatMap { listOf(vm("lab-a", it), vm("lab-b", it)) }
        val answers = targets.map { async { rig.history.history(it, "day", true) } }.awaitAll()
        assertEquals(200, answers.size)
        assertEquals(202, rig.asks.size)
        assertEquals(2, rig.count("hour"))
        assertEquals(0, rig.count("MAX"), "a one-minute average has no highest value of its own")
        assertEquals(3, rig.most)
        // The same page again within the minute sends nothing.
        targets.map { async { rig.history.history(it, "day", true) } }.awaitAll()
        assertEquals(202, rig.asks.size)
    }

    @Test fun aClusterIsCollectedAtMostOnceAMinuteAndOnlyWhenItsNewestValuesAreMissing() = runTest {
        val rig = Rig(this)
        rig.history.history(vm("lab-a", 100), "day", false)
        assertEquals(listOf("lab-a day AVERAGE"), rig.asks)
        rig.history.history(vm("lab-a", 101), "day", true)
        rig.history.history(vm("lab-a", 102), "week", true)
        assertEquals(listOf("lab-a hour AVERAGE", "lab-a day AVERAGE", "lab-a week AVERAGE", "lab-a week MAX"), rig.asks.drop(1))
        delay(61_000)
        rig.history.history(vm("lab-a", 101), "day", true)
        assertEquals(2, rig.count("hour"))
    }

    @Test fun oneReadWaitsForEachPath() = runTest {
        val rig = Rig(this)
        rig.takes = { _, _ -> 1_000 }
        List(5) { async { rig.history.history(vm("lab-a", 100), "day", false) } }.awaitAll()
        assertEquals(1, rig.asks.size)
    }

    @Test fun clustersThatHangDoNotHoldUpTheOthers() = runTest {
        val rig = Rig(this)
        rig.takes = { target, timeframe -> if (target.cluster.startsWith("slow") && timeframe == "hour") 5_000 else 100 }
        val done = HashMap<String, Long>()
        for (name in listOf("slow-1", "slow-2", "slow-3", "lab-a")) launch {
            rig.history.history(vm(name, 100), "day", name != "lab-a")
            done[name] = currentTime
        }
        runCurrent(); advanceTimeBy(20_000)
        assertEquals(100, done["lab-a"])
        assertEquals(5_100, done["slow-1"])
        assertEquals(10_100, done["slow-3"])
        assertTrue(rig.most <= 3)
    }

    @Test fun aSilentClusterIsReadFromWhatIsKeptAndSaidSo() = runTest {
        val rig = Rig(this)
        rig.silent["lab-b"] = "connection timed out"
        assertNull(rig.history.history(vm("lab-b", 100), "day", true).error)
        assertEquals(listOf("lab-b day AVERAGE"), rig.asks)
        assertEquals("lab-b does not answer, so its newest values are missing. connection timed out", rig.history.note(listOf(vm("lab-a", 1), vm("lab-b", 1))))
        rig.silent["lab-a"] = "x"
        assertEquals("lab-a, lab-b do not answer, so their newest values are missing.", rig.history.note(listOf(vm("lab-a", 1), vm("lab-b", 1))))
        assertNull(rig.history.note(listOf(MetricTarget.Node("node-a"))))
    }

    @Test fun anErrorNamesItsCluster() = runTest {
        val rig = Rig(this)
        rig.error = { if (it.cluster == "lab-b") "Not permitted for this token" else null }
        assertEquals("lab-b: Not permitted for this token", rig.history.history(vm("lab-b", 100), "day", false).error)
        assertNull(rig.history.history(vm("lab-a", 100), "day", false).error)
    }

    @Test fun theReaderAsksForTheRightReachAndOnlyCollectsForAHoleAtTheEnd() = runTest {
        val rig = Rig(this)
        val store = MetricStore { rig.now() }
        val reader = MetricReader(store, ServerHistoryBands({ _, _, _ -> error("not direct") }, clock = rig::now), { null }, rig::now, datacenter = rig.history)
        suspend fun ask(back: Double, target: MetricTarget = vm("lab-a", 100)): List<String> {
            rig.asks.clear(); rig.history.clear()
            reader.read(MetricRequest(listOf(MetricKey(target, Metric.Cpu)), start - back, start))
            return rig.asks.map { it.substringAfter(' ') }
        }
        assertEquals(listOf("hour AVERAGE", "day AVERAGE"), ask(1_800.0))
        assertEquals(listOf("hour AVERAGE", "week AVERAGE", "week MAX"), ask(3 * 86_400.0))
        assertEquals(listOf("hour AVERAGE", "decade AVERAGE", "decade MAX"), ask(800 * 86_400.0))
        // With the last minutes in memory nothing has to be collected.
        store.record((0..70).map { MetricPoint(MetricKey(vm("lab-a", 100), Metric.Cpu), start - it * 10, 0.5) }.reversed(), MetricSource.Inventory)
        assertEquals(listOf("day AVERAGE"), ask(1_800.0))
    }

    @Test fun whatDatacenterManagerDoesNotKeepIsNotAskedFor() {
        val node = MetricTarget.Node("node-a", "lab-a")
        val store = MetricTarget.Backup("backup-1", "tank")
        fun kept(target: MetricTarget, metric: Metric) = datacenterField(MetricKey(target, metric)) != null
        for (metric in listOf(Metric.PressureCpuSome, Metric.MemoryHost, Metric.ZfsCache, Metric.DiskLatency))
            for (target in listOf(node, vm("lab-a", 100), store)) assertTrue(!kept(target, metric), "$metric")
        for (metric in listOf(Metric.Cpu, Metric.MemoryUsed, Metric.DiskUsed, Metric.DiskRead, Metric.NetIn))
            assertTrue(kept(MetricTarget.Backup("backup-1"), metric), "$metric")
        for (metric in listOf(Metric.DiskUsed, Metric.DiskTotal, Metric.DiskRead, Metric.DiskWrite)) assertTrue(kept(store, metric), "$metric")
        assertTrue(!kept(store, Metric.Cpu) && !kept(vm("lab-a", 100), Metric.DiskUsed))
        assertNull(datacenterField(MetricKey(vm("lab-a", 100), Metric.DiskRead, "scsi0")))
        assertNotNull(historyField(MetricKey(node, Metric.Load5)))
        assertNull(historyField(MetricKey(MetricTarget.Node("node-a"), Metric.Load5)), "a direct connection is unchanged")
        val row = HistoryPoint(1.0, mapOf("cpu" to 0.5, "maxcpu" to 4.0))
        assertEquals(2.0, datacenterField(MetricKey(vm("lab-a", 100), Metric.CpuCores))!!(row))
    }

    @Test fun theListGivesLiveValuesForEveryClusterThatAnswered() {
        fun guest(scope: String, cpu: Double) = Guest(remote, 100, "x", "node-a", "VM", "running", scope = scope, metrics = GuestListMetrics(cpuFraction = cpu))
        fun cluster(cpu: Double) = PdmResources(
            listOf(PdmNode("node-a", "online", cpu, 8.0, 1.0, 2.0), PdmNode("node-b", "offline", 0.0)),
            listOf(PdmStorage("node-a", "local", "available", 3.0, 4.0), PdmStorage("node-a", "gone", "unknown", 0.0, null)),
        )
        val backup = PdmResources(stores = listOf(PdmStore("tank", 5.0, 6.0), PdmStore("bad", 1.0, 2.0, problem = "x")),
            host = PdmBackupHost(0.7, 4.0, 1.0, 2.0))
        val overview = Overview(3, listOf(guest("lab-a", 0.1), guest("lab-b", 0.2), guest("lab-c", 0.3)), listOf(
            FleetRemote("lab-a", "pve", nodes = listOf("node-a"), resources = cluster(0.4)), FleetRemote("lab-b", "pve", resources = cluster(0.5)),
            FleetRemote("lab-c", "pve", stale = true, error = "x", resources = cluster(0.6)), FleetRemote("backup-1", "pbs", resources = backup),
        ))
        val values = parseInventoryMetrics(overview, 100.0).gauges.associate { it.key to it.value }
        assertEquals(listOf(0.1, 0.2, null), listOf("lab-a", "lab-b", "lab-c").map { values[MetricKey(vm(it, 100), Metric.Cpu)] })
        assertEquals(listOf(0.4, 0.5, null), listOf("lab-a", "lab-b", "lab-c").map { values[MetricKey(MetricTarget.Node("node-a", it), Metric.Cpu)] })
        assertTrue(values.keys.none { it.target == MetricTarget.Node("node-b", "lab-a") || it.target == MetricTarget.Storage("node-a", "gone", "lab-a") })
        assertEquals(3.0, values[MetricKey(MetricTarget.Storage("node-a", "local", "lab-b"), Metric.DiskUsed)])
        assertEquals(0.7, values[MetricKey(MetricTarget.Backup("backup-1"), Metric.Cpu)])
        assertEquals(6.0, values[MetricKey(MetricTarget.Backup("backup-1", "tank"), Metric.DiskTotal)])
        assertNull(values[MetricKey(MetricTarget.Backup("backup-1", "bad"), Metric.DiskUsed)])
    }
}
