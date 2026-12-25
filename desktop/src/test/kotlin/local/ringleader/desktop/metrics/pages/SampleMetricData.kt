package local.ringleader.desktop.metrics.pages

import java.time.Instant
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import local.ringleader.core.ClusterTask
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.Overview
import local.ringleader.core.RecordedMember
import local.ringleader.core.SAMPLE_ADDRESS
import local.ringleader.core.TaskOutcome
import local.ringleader.core.WorkspaceState
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricAnswer
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricFeedMode
import local.ringleader.core.metrics.MetricFeedState
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricRequest
import local.ringleader.core.metrics.MetricSource
import local.ringleader.core.metrics.MetricStretch
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.sampleUpid

private const val GIB = 1073741824.0
private const val MIB = 1048576.0
/** The ten-second samples of the made-up server reach this far back; before that it only has its history. */
private const val FINE_SECONDS = 2400.0

/**
 * Made-up metrics for the website demo and the picture tests. It lives with the tests, so the app cannot contain it. The same
 * question always has the same answer: a value depends only on its key and its time. During [busy] the disks have more to do.
 */
internal class SampleMetricData(
    private val now: Double, guests: List<Guest>, private val members: List<RecordedMember>,
    private val busy: List<ClosedRange<Double>> = emptyList(), engines: Map<MetricTarget, EngineMetricState> = emptyMap(),
) : MetricData {
    private val running = guests.filter { it.status == "running" && !it.template }
    private val lines: Map<MetricTarget, Map<Pair<Metric, String?>, (Double) -> Double>> = buildMap {
        running.forEach { put(MetricTarget.Guest(it.resource), guestLines(it)) }
        members.forEach { put(MetricTarget.Node(it.name), nodeLines(it)) }
        for (target in engines.keys) put(MetricTarget.Inside(target), when (target) {
            is MetricTarget.Guest -> insideLines(running.first { it.resource == target.resource }.metrics?.maxCpu?.toInt() ?: 2, node = false)
            is MetricTarget.Node -> insideLines(members.first { it.name == target.name }.maxCpu?.toInt() ?: 8, node = true)
            else -> emptyMap()
        })
    }

    override val feed = MutableStateFlow(MetricFeedState(1, MetricFeedMode.Export, null, now))
    override val engines = MutableStateFlow(engines)
    override fun focus(owner: Any, target: MetricTarget) = Unit
    override fun release(owner: Any) = Unit
    override fun keys(target: MetricTarget): Set<MetricKey> =
        lines[target].orEmpty().keys.mapTo(HashSet()) { (metric, name) -> MetricKey(target, metric, name) }

    override suspend fun read(request: MetricRequest) = MetricAnswer(request.keys.mapNotNull { key ->
        lines[key.target]?.get(key.metric to key.instance)?.let { key to band(key, it, request.from, request.to) }
    }.toMap())

    /** Ten-second samples (two seconds from an Engine) near now, and coarser averages with their highest value before that. */
    private fun band(key: MetricKey, line: (Double) -> Double, from: Double, to: Double): MetricBand {
        val end = minOf(to, now)
        val span = now - from
        val inside = key.target is MetricTarget.Inside
        val coarse = when { span <= 86_500 -> 60.0; span <= 605_000 -> 1800.0; span <= 2_600_000 -> 21_600.0; else -> 604_800.0 }
        val split = floor((now - FINE_SECONDS) / coarse) * coarse
        val old = grid(from, minOf(end, split - coarse), coarse)
        val fine = grid(maxOf(from, split), end, 10.0)
        val times = old + fine
        fun around(i: Int) = List(5) { line(times[i] + it * coarse / 5) }
        fun source(proxmox: MetricSource) = if (inside) MetricSource.Engine else proxmox
        return MetricBand(times, DoubleArray(times.size) { if (it < old.size) around(it).average() else line(times[it]) },
            max = DoubleArray(times.size) { if (it < old.size && coarse > 60) around(it).max() else Double.NaN },
            stretches = listOfNotNull(
                old.takeIf { it.isNotEmpty() }?.let { MetricStretch(it.first(), it.last(), coarse, source(MetricSource.ServerHistory)) },
                fine.takeIf { it.isNotEmpty() }?.let { MetricStretch(it.first(), it.last(), 10.0, source(MetricSource.Export)) }))
    }

    private fun grid(from: Double, to: Double, step: Double): DoubleArray {
        val first = kotlin.math.ceil(from / step) * step
        return if (to < first) DoubleArray(0) else DoubleArray(((to - first) / step).toInt() + 1) { first + it * step }
    }

    private fun load(t: Double) = if (busy.any { t in it }) 1.0 else 0.0

    /** A line around [level]: slow and quick waves and a little noise, all from the time alone. */
    private fun wave(level: Double, seed: Int, swing: Double = .35, extra: Double = 0.0, top: Double = Double.MAX_VALUE): (Double) -> Double = { t ->
        val noise = sin(floor(t / 10) * 12.9898 + seed * 78.233) * 43_758.5453
        val shape = sin(t / 190 + seed) * .5 + sin(t / 47 + seed * 2.1) * .3 + (noise - floor(noise) - .5) * .5
        (level * (1 + swing * shape) + extra * load(t)).coerceIn(0.0, top)
    }
    private fun flat(value: Double): (Double) -> Double = { value }

    private fun cpu(guest: Guest) = wave(guest.metrics?.cpuFraction ?: .05, guest.id, .5, if (guest.id % 5 == 0) .3 else .02, 1.0)
    private fun cores(guest: Guest) = guest.metrics?.maxCpu ?: 2.0

    private fun MutableMap<Pair<Metric, String?>, (Double) -> Double>.pressure(seed: Int) {
        put(Metric.PressureCpuSome to null, wave(2.0, seed, .9)); put(Metric.PressureIoSome to null, wave(1.4, seed + 1, .9, 26.0))
        put(Metric.PressureIoFull to null, wave(.8, seed + 1, .9, 17.0)); put(Metric.PressureMemorySome to null, wave(.3, seed + 2, .9))
        put(Metric.PressureMemoryFull to null, wave(.1, seed + 2, .9))
    }

    private fun MutableMap<Pair<Metric, String?>, (Double) -> Double>.disk(name: String, seed: Int, mib: Double, ms: Double) {
        put(Metric.DiskRead to name, wave(mib * MIB, seed, .9, 86 * MIB)); put(Metric.DiskWrite to name, wave(mib * 1.4 * MIB, seed + 1, .9, 30 * MIB))
        put(Metric.DiskReadOps to name, wave(mib * 22, seed, .8, 700.0)); put(Metric.DiskWriteOps to name, wave(mib * 30, seed + 1, .8, 260.0))
        put(Metric.DiskLatency to name, wave(ms, seed + 2, .7, ms * 8))
    }

    private fun guestLines(guest: Guest) = buildMap<Pair<Metric, String?>, (Double) -> Double> {
        val vm = guest.kind == "VM"
        val used = (guest.metrics?.memoryBytes ?: 0L).toDouble()
        val total = (guest.metrics?.memoryLimitBytes ?: 0L).toDouble()
        val cpu = cpu(guest)
        put(Metric.Cpu to null, cpu); put(Metric.CpuCores to null) { t -> cpu(t) * cores(guest) }
        put(Metric.MemoryUsed to null, wave(used, guest.id, .04)); put(Metric.MemoryTotal to null, flat(total))
        if (vm) put(Metric.MemoryHost to null, wave(minOf(used * 1.18, total * 1.02), guest.id + 1, .015))
        else { put(Metric.SwapUsed to null, wave(38 * MIB, guest.id, .1)); put(Metric.SwapTotal to null, flat(512 * MIB)) }
        pressure(guest.id)
        val disks = if (guest.id % 5 == 0) listOf("scsi0" to 2.0, "scsi1" to 9.0) else listOf("scsi0" to 1.0)
        val parts = LinkedHashMap<Pair<Metric, String?>, (Double) -> Double>()
        disks.forEachIndexed { i, (name, mib) -> parts.disk(name, guest.id * 3 + i, mib, .9 + i * .8) }
        if (vm) putAll(parts)
        for (metric in listOf(Metric.DiskRead, Metric.DiskWrite)) put(metric to null) { t -> disks.sumOf { (name, _) -> parts.getValue(metric to name)(t) } }
        val cards = if (guest.id % 5 == 0) listOf("net0" to 4.0, "net1" to 1.2) else listOf("net0" to .6)
        cards.forEachIndexed { i, (name, mib) ->
            put(Metric.NetIn to name, wave(mib * MIB, guest.id * 7 + i, .9))
            put(Metric.NetOut to name, wave(mib * 1.6 * MIB, guest.id * 7 + i + 3, .9, 3 * MIB))
        }
        for (metric in listOf(Metric.NetIn, Metric.NetOut)) {
            val each = cards.map { (name, _) -> getValue(metric to name) }
            put(metric to null) { t -> each.sumOf { it(t) } }
        }
    }

    private fun nodeLines(member: RecordedMember) = buildMap<Pair<Metric, String?>, (Double) -> Double> {
        val seed = member.name.last().code
        val threads = member.maxCpu ?: 8.0
        val mine = running.filter { it.node == member.name }.map { it to cpu(it) }
        val host = wave(.35, seed, .6, .8)
        val busy: (Double) -> Double = { t -> minOf(threads, mine.sumOf { (guest, cpu) -> cpu(t) * cores(guest) } + host(t)) }
        val total = (member.maxMemoryBytes ?: 0L).toDouble()
        val cache = wave(total * .2, seed, .05, total * .05)
        val used = wave((member.memoryBytes ?: 0L).toDouble(), seed + 1, .02)
        put(Metric.Cpu to null) { t -> busy(t) / threads }
        put(Metric.CpuWait to null, wave(.018, seed, .9, .13))
        put(Metric.Load1 to null) { t -> busy(t) * 1.15 + load(t) * 3 }
        put(Metric.Load5 to null) { t -> List(5) { busy(t - it * 60) }.average() * 1.12 + load(t - 150) * 2 }
        put(Metric.Load15 to null) { t -> List(5) { busy(t - it * 180) }.average() * 1.1 + load(t - 400) }
        put(Metric.MemoryUsed to null) { t -> used(t) + cache(t) }; put(Metric.MemoryTotal to null, flat(total))
        put(Metric.MemoryAvailable to null) { t -> total - used(t) }; put(Metric.ZfsCache to null, cache)
        put(Metric.SwapUsed to null, wave(.4 * GIB, seed, .05)); put(Metric.SwapTotal to null, flat(8 * GIB))
        put(Metric.KsmShared to null, wave(1.1 * GIB, seed + 4, .08))
        put(Metric.NetIn to null, wave(18 * MIB, seed, .9)); put(Metric.NetOut to null, wave(12 * MIB, seed + 3, .9, 40 * MIB))
        put(Metric.DiskUsed to null, wave((member.rootBytes ?: 0L).toDouble(), seed, .01))
        put(Metric.DiskTotal to null, flat((member.maxRootBytes ?: 0L).toDouble()))
        pressure(seed)
    }

    private fun insideLines(threads: Int, node: Boolean) = buildMap<Pair<Metric, String?>, (Double) -> Double> {
        for (core in 0 until threads) put(Metric.CoreBusy to "$core", wave(if (core == 3) .46 else if (core < threads / 2) .22 else .09, core * 5, 1.1,
            if (core == 3) .45 else .04, .99))
        if (node) put(Metric.CpuGuests to null, wave(.24, 3, .5, .08))
        put(Metric.CpuPrograms to null, wave(if (node) .03 else .2, 4, .8, .09)); put(Metric.CpuKernel to null, wave(.04, 5, .6, .06))
        put(Metric.CpuInterrupts to null, wave(.006, 6, .6)); put(Metric.CpuWait to null, wave(.015, 7, .9, .15))
        val disks = if (node) listOf(Triple("nvme0n1", 6.0, .3), Triple("nvme1n1", 14.0, .4), Triple("sda", 2.0, 3.0))
            else listOf(Triple("sda", 2.0, .8), Triple("sdb", 9.0, 1.4))
        disks.forEachIndexed { i, (name, mib, ms) ->
            disk(name, 40 + i * 4, mib, ms)
            put(Metric.DiskBusy to name, wave(.05 + i * .02, 60 + i, .9, if (name == "sda") .82 else .25, .97))
        }
        val ports = if (node) listOf("nic0" to 18.0, "nic1" to 3.0) else listOf("eth0" to 4.0)
        ports.forEachIndexed { i, (name, mib) ->
            put(Metric.NetIn to name, wave(mib * MIB, 70 + i, .9)); put(Metric.NetOut to name, wave(mib * .7 * MIB, 73 + i, .9, 30 * MIB))
            put(Metric.NetErrors to name, flat(0.0)); put(Metric.NetDrops to name, flat(0.0))
            if (node) put(Metric.LinkSpeed to name, flat(if (i == 0) 10_000.0 else 1000.0))
        }
        if (node) {
            put(Metric.Temperature to "coretemp.0/Package id 0", wave(54.0, 80, .06, 21.0))
            put(Metric.Temperature to "nvme0/Composite", wave(43.0, 81, .04, 4.0))
            put(Metric.Temperature to "nvme1/Composite", wave(45.0, 82, .04, 14.0))
            put(Metric.CpuClock to null, wave(4100.0, 83, .06)); put(Metric.FanSpeed to "nct6798/fan1", wave(980.0, 84, .05, 400.0))
            put(Metric.FanSpeed to "nct6798/fan2", wave(720.0, 85, .05, 150.0))
        } else {
            val total = 16 * GIB
            put(Metric.MemoryTotal to null, flat(total)); put(Metric.MemoryAvailable to null, wave(total * .42, 86, .04))
            put(Metric.MemoryUsed to null, wave(total * .58, 87, .03))
            pressure(88)
        }
    }
}

/** A small invented cluster with a backup that ran in the last half hour. */
internal class SampleMetricPages(val now: Instant = Instant.parse("2026-12-24T14:50:00Z")) {
    private val at = now.epochSecond.toDouble()
    private fun guest(id: Int, name: String, node: Char, vm: Boolean, cpu: Double, cores: Int, used: Double, total: Int) = Guest(SAMPLE_ADDRESS, id, name,
        "demo-node-$node", if (vm) "VM" else "Container", "running", metrics = GuestListMetrics(cpuFraction = cpu, maxCpu = cores.toDouble(),
            memoryBytes = (used * GIB).toLong(), memoryLimitBytes = (total * GIB).toLong(), uptimeSeconds = 912_000))

    val database = guest(125, "database", 'b', true, .27, 8, 11.1, 16)
    val dns = guest(121, "dns-service", 'a', false, .08, 2, .3, 1)
    val guests = listOf(guest(120, "debian-workbench", 'a', true, .2, 4, 2.6, 8), dns, guest(122, "build-runner", 'a', true, .55, 8, 9.8, 16),
        guest(123, "metrics", 'a', false, .3, 2, 1.7, 4), guest(124, "gateway", 'a', true, .07, 2, .9, 2), database,
        guest(126, "web", 'a', false, .18, 2, .8, 2),
        guest(128, "media-library", 'a', true, .02, 4, 3.1, 8))
    val node = member('a', .3, 31.0)
    private fun member(id: Char, cpu: Double, used: Double) = RecordedMember(SAMPLE_ADDRESS, "demo-node-$id", "online", null, cpu, 16.0, (used * GIB).toLong(),
        (64 * GIB).toLong(), (12 * GIB).toLong(), (94 * GIB).toLong(), 1_209_600L)
    private val members = listOf(node, member('b', .2, 22.0))
    private val backup = now.minusSeconds(1080)
    private val tasks = listOf("125" to "demo-node-b", "122" to "demo-node-a").mapIndexed { i, (id, on) ->
        ClusterTask(SAMPLE_ADDRESS, sampleUpid("vzdump", id, on, i), on, "vzdump", id, "demo@pve", backup, backup.plusSeconds(540), "OK", TaskOutcome.Succeeded)
    }
    val state = WorkspaceState(overview = Overview(2, guests, members = members), tasks = tasks)
    val reading = EngineMetricState(EngineMetricStatus.Reading, "0.42.0", cores = 16,
        limits = mapOf("coretemp.0/Package id 0" to 90.0, "nvme1/Composite" to 84.0))

    fun source(engines: Map<MetricTarget, EngineMetricState> = everyEngine): MetricPageSource =
        MetricPageSource(SampleMetricData(at, guests, members, listOf(at - 1080..at - 540), engines)) { at }
    val everyEngine: Map<MetricTarget, EngineMetricState>
        get() = mapOf(MetricTarget.Node(node.name) to reading,
            MetricTarget.Guest(database.resource) to reading.copy(cores = 8, limits = emptyMap()))
}
