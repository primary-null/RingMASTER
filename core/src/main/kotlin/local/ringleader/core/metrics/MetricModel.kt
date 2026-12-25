package local.ringleader.core.metrics

import kotlinx.coroutines.flow.StateFlow
import local.ringleader.core.ResourceId

/** How a value is written. [Fraction] is 0..1 and shown as a percentage; [Percent] is already 0..100. */
enum class MetricUnit {
    Fraction, Percent, Bytes, BytesPerSecond, OpsPerSecond, Milliseconds, Load, Cores, Celsius, Megahertz, TurnsPerMinute, MegabitsPerSecond,
}

/** Every value a chart can draw. Rates and latency are derived from the server's counters by [MetricRates]. */
enum class Metric(val unit: MetricUnit) {
    /** A guest: the share of its own cores. A node: the share of all its threads. */
    Cpu(MetricUnit.Fraction),
    /** A guest's CPU as cores of its node, so guests can be stacked. */
    CpuCores(MetricUnit.Cores),
    CpuWait(MetricUnit.Fraction),
    Load1(MetricUnit.Load), Load5(MetricUnit.Load), Load15(MetricUnit.Load),
    /** Guest memory as the server reports it. It can include the guest's own cache. */
    MemoryUsed(MetricUnit.Bytes), MemoryTotal(MetricUnit.Bytes),
    /** What a VM takes on its host. */
    MemoryHost(MetricUnit.Bytes),
    MemoryAvailable(MetricUnit.Bytes),
    ZfsCache(MetricUnit.Bytes),
    SwapUsed(MetricUnit.Bytes), SwapTotal(MetricUnit.Bytes), KsmShared(MetricUnit.Bytes),
    NetIn(MetricUnit.BytesPerSecond), NetOut(MetricUnit.BytesPerSecond),
    DiskRead(MetricUnit.BytesPerSecond), DiskWrite(MetricUnit.BytesPerSecond),
    DiskReadOps(MetricUnit.OpsPerSecond), DiskWriteOps(MetricUnit.OpsPerSecond),
    /** Mean time of one read or write between two samples. A gap when the disk did nothing. */
    DiskLatency(MetricUnit.Milliseconds),
    /** Pressure stall: the percentage of time something waited. Not utilisation. */
    PressureCpuSome(MetricUnit.Percent), PressureCpuFull(MetricUnit.Percent),
    PressureIoSome(MetricUnit.Percent), PressureIoFull(MetricUnit.Percent),
    PressureMemorySome(MetricUnit.Percent), PressureMemoryFull(MetricUnit.Percent),
    DiskUsed(MetricUnit.Bytes), DiskTotal(MetricUnit.Bytes),

    // Only the RingMASTER Engine reports these ([MetricTarget.Inside]).
    /** One core's busy share. The instance is the core's number. */
    CoreBusy(MetricUnit.Fraction),
    /** What the processors do, each as a share of all threads: programs of the system itself, its kernel, interrupts, guests,
     * and time the host gave to others (in a VM). Together with [CpuWait] they stack. */
    CpuPrograms(MetricUnit.Fraction), CpuKernel(MetricUnit.Fraction), CpuInterrupts(MetricUnit.Fraction),
    CpuGuests(MetricUnit.Fraction), CpuStolen(MetricUnit.Fraction),
    CpuClock(MetricUnit.Megahertz),
    /** The share of time a disk had work. */
    DiskBusy(MetricUnit.Fraction),
    Temperature(MetricUnit.Celsius), FanSpeed(MetricUnit.TurnsPerMinute),
    LinkSpeed(MetricUnit.MegabitsPerSecond),
    NetErrors(MetricUnit.OpsPerSecond), NetDrops(MetricUnit.OpsPerSecond),
    /** Windows: memory promised to programs, and how much it can promise. */
    CommitUsed(MetricUnit.Bytes), CommitTotal(MetricUnit.Bytes),
}

sealed interface MetricTarget {
    /** [scope] is the cluster's name in Datacenter Manager, and empty on a direct connection. */
    data class Node(val name: String, val scope: String = "") : MetricTarget
    data class Guest(val resource: ResourceId) : MetricTarget
    data class Storage(val node: String, val storage: String, val scope: String = "") : MetricTarget
    /** What the RingMASTER Engine on [of] (a node or a guest) reports. It has its own names for disks and ports. */
    data class Inside(val of: MetricTarget) : MetricTarget
    /** A Proxmox Backup Server in Datacenter Manager, or one of its stores. */
    data class Backup(val scope: String, val store: String? = null) : MetricTarget
}

/** One line: [instance] names a disk ("scsi0") or a network card ("net0"); null is the whole target. */
data class MetricKey(val target: MetricTarget, val metric: Metric, val instance: String? = null)

/** What the server counts. [Metric] rates come from these; a counter is never drawn. */
enum class MetricCounter { NetIn, NetOut, DiskRead, DiskWrite, DiskReadOps, DiskWriteOps, DiskReadNanos, DiskWriteNanos }

/** One value read from the server at [time], epoch seconds on the server's clock where it sends one. */
data class GaugeReading(val key: MetricKey, val time: Double, val value: Double)

/**
 * One counter reading. [life] changes when the counter starts again from zero for a known reason (the guest's process,
 * its node, or a restart): two readings with a different life never make a rate, even when the number grew.
 */
data class CounterReading(
    val target: MetricTarget, val counter: MetricCounter, val instance: String?, val time: Double, val count: Double, val life: Any?,
)

/** What one read brought back. */
data class MetricBatch(val gauges: List<GaugeReading> = emptyList(), val counters: List<CounterReading> = emptyList())

/** One value ready to draw. Only finite values; a missing value is simply not there. */
data class MetricPoint(val key: MetricKey, val time: Double, val value: Double)

enum class MetricSource { Export, Live, Inventory, Archive, ServerHistory, Engine }

/** Part of an answer that has one resolution. [step] is in seconds. */
data class MetricStretch(val from: Double, val to: Double, val step: Double, val source: MetricSource)

/**
 * A line over time in primitive arrays of one length, times rising. [Double.NaN] in [avg] is a gap. [min] and [max] are the
 * lowest and highest finer samples inside each point; null, or [Double.NaN] at one point, when nothing finer is known.
 */
class MetricBand(
    val times: DoubleArray, val avg: DoubleArray, val min: DoubleArray? = null, val max: DoubleArray? = null,
    val stretches: List<MetricStretch> = emptyList(),
) {
    init {
        require(avg.size == times.size && (min == null || min.size == times.size) && (max == null || max.size == times.size))
    }
    val size get() = times.size
    companion object { val Empty = MetricBand(DoubleArray(0), DoubleArray(0)) }
}

/** [from] and [to] are epoch seconds. */
data class MetricRequest(val keys: List<MetricKey>, val from: Double, val to: Double)

/** Keys without data have no entry. [note] says in plain words why something is missing or coarser than usual. */
data class MetricAnswer(
    val bands: Map<MetricKey, MetricBand>, val note: String? = null,
    /** A history read failed, so the gap may fill when it is asked again. */
    val historyFailed: Boolean = false,
)

/** Export: 10 s samples for the whole cluster. Inventory: the ordinary list, when the export cannot be read. Datacenter: the
 * list of a Datacenter Manager and the one-minute history it keeps of every cluster. */
enum class MetricFeedMode { Idle, Export, Inventory, Datacenter }

/** [version] rises with every recorded batch, so a view knows when to read again. [newest] is epoch seconds. */
data class MetricFeedState(
    val version: Long = 0, val mode: MetricFeedMode = MetricFeedMode.Idle, val note: String? = null, val newest: Double? = null,
    /** Seconds the server's clock is ahead of this computer's (behind when negative); 0 while they agree or it is not known. */
    val serverAhead: Double = 0.0,
)

/** How the RingMASTER Engine paired with a node or guest is doing. */
enum class EngineMetricStatus { Reading, Waiting, Outdated, Unreachable, CertificateChanged, TokenRefused }

/** What is known of one paired Engine. [note] is a sentence for the person, or null when all is well. */
data class EngineMetricState(
    val status: EngineMetricStatus, val version: String, val note: String? = null,
    /** Threads it counts, its oldest kept sample and its newest one (epoch seconds); null before its first answer. */
    val cores: Int? = null, val oldest: Double? = null, val newest: Double? = null,
    /** The highest temperature each sensor should reach, by instance, where the hardware says so. */
    val limits: Map<String, Double> = emptyMap(),
)

/** What the screens use. Implemented by the metric engine; tests use a fake. Call on the UI dispatcher. */
interface MetricData {
    val feed: StateFlow<MetricFeedState>
    suspend fun read(request: MetricRequest): MetricAnswer
    /** Every key of [target] with a sample in memory, so a page knows which disks, cards and sensors there are. */
    fun keys(target: MetricTarget): Set<MetricKey>
    /** The paired Engines of this session by the node or guest they run on (not wrapped in [MetricTarget.Inside]). */
    val engines: StateFlow<Map<MetricTarget, EngineMetricState>>
    /** The page that shows [target] in detail is open: read it more often until [release] is called with the same owner. */
    fun focus(owner: Any, target: MetricTarget)
    fun release(owner: Any)
}

/** The server reads behind the engine. Each is one GET that changes nothing. */
interface MetricGateway {
    /** Cluster samples strictly after [since] (epoch seconds); null asks for the newest only. */
    suspend fun export(connection: local.ringleader.core.Connection, since: Double?, history: Boolean, node: String? = null): MetricBatch
    suspend fun guest(connection: local.ringleader.core.Connection, guest: local.ringleader.core.Guest, at: Double): MetricBatch
    suspend fun node(connection: local.ringleader.core.Connection, node: String, at: Double): MetricBatch
}
