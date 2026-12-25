package local.ringleader.core.metrics

import local.ringleader.core.ResourceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricRatesTest {
    private val remote = "https://pve.example.test:8006"
    private val guest = MetricTarget.Guest(ResourceId(remote, "", "VM", 100))
    private val otherGuest = MetricTarget.Guest(ResourceId(remote, "", "VM", 101))
    private val node = MetricTarget.Node("pve1")

    @Test fun exactRatesAndDiskLatencyByHand() {
        val rates = MetricRates()
        val life1 = CounterLife(node = "pve1", pid = 1000L, startTime = 900.0, uptime = 100.0)
        val life2 = CounterLife(node = "pve1", pid = 1000L, startTime = 900.0, uptime = 104.0)

        // First reading yields no rates or latency.
        val first = rates.convert(
            MetricBatch(
                counters = listOf(
                    CounterReading(guest, MetricCounter.NetIn, "net0", 1000.0, 10_000.0, life1),
                    CounterReading(guest, MetricCounter.NetOut, "net0", 1000.0, 2_000.0, life1),
                    CounterReading(guest, MetricCounter.DiskRead, "scsi0", 1000.0, 100_000.0, life1),
                    CounterReading(guest, MetricCounter.DiskWrite, "scsi0", 1000.0, 50_000.0, life1),
                    CounterReading(guest, MetricCounter.DiskReadOps, "scsi0", 1000.0, 100.0, life1),
                    CounterReading(guest, MetricCounter.DiskWriteOps, "scsi0", 1000.0, 50.0, life1),
                    CounterReading(guest, MetricCounter.DiskReadNanos, "scsi0", 1000.0, 100_000_000.0, life1),
                    CounterReading(guest, MetricCounter.DiskWriteNanos, "scsi0", 1000.0, 200_000_000.0, life1),
                ),
            ),
        )
        assertTrue(first.isEmpty())

        // 4 seconds later:
        // net0 in: +4000 / 4 = 1000 B/s; out: +1000 / 4 = 250 B/s
        // scsi0 read: +80000 / 4 = 20000 B/s; write: +40000 / 4 = 10000 B/s
        // scsi0 read ops: +20 / 4 = 5 ops/s; write ops: +30 / 4 = 7.5 ops/s
        // scsi0 latency: (100_000_000 ns + 150_000_000 ns) / (20 + 30 ops) = 5_000_000 ns = 5.0 ms
        val second = rates.convert(
            MetricBatch(
                counters = listOf(
                    CounterReading(guest, MetricCounter.NetIn, "net0", 1004.0, 14_000.0, life2),
                    CounterReading(guest, MetricCounter.NetOut, "net0", 1004.0, 3_000.0, life2),
                    CounterReading(guest, MetricCounter.DiskRead, "scsi0", 1004.0, 180_000.0, life2),
                    CounterReading(guest, MetricCounter.DiskWrite, "scsi0", 1004.0, 90_000.0, life2),
                    CounterReading(guest, MetricCounter.DiskReadOps, "scsi0", 1004.0, 120.0, life2),
                    CounterReading(guest, MetricCounter.DiskWriteOps, "scsi0", 1004.0, 80.0, life2),
                    CounterReading(guest, MetricCounter.DiskReadNanos, "scsi0", 1004.0, 200_000_000.0, life2),
                    CounterReading(guest, MetricCounter.DiskWriteNanos, "scsi0", 1004.0, 350_000_000.0, life2),
                ),
            ),
        )
        val byKey = second.associate { it.key to it.value }
        assertTrue(second.all { it.time == 1004.0 })
        assertEquals(1000.0, byKey[MetricKey(guest, Metric.NetIn, "net0")]!!, 1e-9)
        assertEquals(250.0, byKey[MetricKey(guest, Metric.NetOut, "net0")]!!, 1e-9)
        assertEquals(20_000.0, byKey[MetricKey(guest, Metric.DiskRead, "scsi0")]!!, 1e-9)
        assertEquals(10_000.0, byKey[MetricKey(guest, Metric.DiskWrite, "scsi0")]!!, 1e-9)
        assertEquals(5.0, byKey[MetricKey(guest, Metric.DiskReadOps, "scsi0")]!!, 1e-9)
        assertEquals(7.5, byKey[MetricKey(guest, Metric.DiskWriteOps, "scsi0")]!!, 1e-9)
        assertEquals(5.0, byKey[MetricKey(guest, Metric.DiskLatency, "scsi0")]!!, 1e-9)

        // Next interval with zero operations finished: ops/s are 0.0, DiskLatency has NO point (gap).
        val life3 = CounterLife(node = "pve1", pid = 1000L, startTime = 900.0, uptime = 108.0)
        val idle = rates.convert(
            MetricBatch(
                counters = listOf(
                    CounterReading(guest, MetricCounter.DiskReadOps, "scsi0", 1008.0, 120.0, life3),
                    CounterReading(guest, MetricCounter.DiskWriteOps, "scsi0", 1008.0, 80.0, life3),
                    CounterReading(guest, MetricCounter.DiskReadNanos, "scsi0", 1008.0, 200_000_000.0, life3),
                    CounterReading(guest, MetricCounter.DiskWriteNanos, "scsi0", 1008.0, 350_000_000.0, life3),
                ),
            ),
        )
        val idleByKey = idle.associate { it.key to it.value }
        assertEquals(0.0, idleByKey[MetricKey(guest, Metric.DiskReadOps, "scsi0")])
        assertEquals(0.0, idleByKey[MetricKey(guest, Metric.DiskWriteOps, "scsi0")])
        assertNull(idleByKey[MetricKey(guest, Metric.DiskLatency, "scsi0")])
    }

    @Test fun counterResetMigrationPidChangeAndNodeRestartYieldNoRate() {
        val rates = MetricRates()
        val life = CounterLife(node = "pve1", pid = 100L, startTime = 500.0, uptime = 500.0)

        // Baseline
        fun netIn(target: MetricTarget, t: Double, count: Double, l: Any?) =
            MetricBatch(counters = listOf(CounterReading(target, MetricCounter.NetIn, null, t, count, l)))
        fun netOut(target: MetricTarget, t: Double, count: Double, l: Any?) =
            MetricBatch(counters = listOf(CounterReading(target, MetricCounter.NetOut, null, t, count, l)))

        assertTrue(rates.convert(netIn(guest, 1000.0, 50_000.0, life)).isEmpty())

        // Counter reset (count went down with same life): no rate, updates baseline.
        assertTrue(rates.convert(netIn(guest, 1010.0, 1_000.0, life.copy(uptime = 510.0))).isEmpty())

        // Rising after reset produces rate from the new baseline (1000 -> 2000 over 10 s = 100 B/s).
        val afterReset = rates.convert(netIn(guest, 1020.0, 2_000.0, life.copy(uptime = 520.0)))
        assertEquals(100.0, afterReset.single().value, 1e-9)

        // Live migration to pve2 where the counter STILL GREW (2000 -> 9000): different node => no rate!
        val migrated = CounterLife(node = "pve2", pid = 100L, startTime = 500.0, uptime = 530.0)
        assertTrue(rates.convert(netIn(guest, 1030.0, 9_000.0, migrated)).isEmpty())

        // PID changed on same node even while counter grew: no rate!
        val newPid = CounterLife(node = "pve2", pid = 200L, startTime = 500.0, uptime = 540.0)
        assertTrue(rates.convert(netIn(guest, 1040.0, 12_000.0, newPid)).isEmpty())

        // Node restart (export style: pid is null; uptime dropped from 50000 to 15 even if counter grew): no rate!
        val nodeBefore = CounterLife(node = "pve1", pid = null, startTime = 1000.0 - 50_000.0, uptime = 50_000.0)
        val nodeAfter = CounterLife(node = "pve1", pid = null, startTime = 1050.0 - 15.0, uptime = 15.0)
        assertTrue(rates.convert(netIn(node, 1000.0, 5_000.0, nodeBefore)).isEmpty())
        assertTrue(rates.convert(netIn(node, 1050.0, 8_000.0, nodeAfter)).isEmpty())

        // Very quick restart where uptime dropped from 2 to 1 inside the jitter window: still a new life => no rate!
        val quickBefore = CounterLife(node = "pve1", pid = null, startTime = 2000.0 - 2.0, uptime = 2.0)
        val quickAfter = CounterLife(node = "pve1", pid = null, startTime = 2001.0 - 1.0, uptime = 1.0)
        assertTrue(rates.convert(netOut(otherGuest, 2000.0, 100.0, quickBefore)).isEmpty())
        assertTrue(rates.convert(netOut(otherGuest, 2001.0, 200.0, quickAfter)).isEmpty())
    }

    @Test fun uptimeJitterWithinToleranceStillProducesRate() {
        val rates = MetricRates()
        // Integer-truncated uptime + 2 s receive-time wobble shifts startTime by +2 s then -2 s.
        val l1 = CounterLife("pve1", 42L, startTime = 1000.0 - 100.0, uptime = 100.0)
        val l2 = CounterLife("pve1", 42L, startTime = 1004.0 - 102.0, uptime = 102.0) // startTime shifted +2 s
        val l3 = CounterLife("pve1", 42L, startTime = 1008.0 - 108.0, uptime = 108.0) // startTime shifted -2 s

        assertTrue(rates.convert(MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 1000.0, 1000.0, l1)))).isEmpty())
        val p2 = rates.convert(MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 1004.0, 3000.0, l2))))
        assertEquals(500.0, p2.single().value, 1e-9)
        val p3 = rates.convert(MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 1008.0, 7000.0, l3))))
        assertEquals(1000.0, p3.single().value, 1e-9)
    }

    @Test fun elapsedBoundsDuplicateAndOutOfOrderTimesAndZeroVsMissing() {
        val rates = MetricRates()
        val life = "run-1"

        // Baseline at t=100
        rates.convert(
            MetricBatch(
                gauges = listOf(
                    GaugeReading(MetricKey(node, Metric.Cpu), 100.0, 0.2),
                    GaugeReading(MetricKey(node, Metric.CpuWait), 100.0, Double.NaN),
                ),
                counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 100.0, 500.0, life)),
            ),
        )

        // Duplicate (t=100) and out-of-order (t=90) are ignored for both gauges and counters.
        val dupAndOld = rates.convert(
            MetricBatch(
                gauges = listOf(
                    GaugeReading(MetricKey(node, Metric.Cpu), 100.0, 0.9),
                    GaugeReading(MetricKey(node, Metric.Cpu), 90.0, 0.8),
                ),
                counters = listOf(
                    CounterReading(guest, MetricCounter.NetIn, null, 100.0, 900.0, life),
                    CounterReading(guest, MetricCounter.NetIn, null, 90.0, 400.0, life),
                ),
            ),
        )
        assertTrue(dupAndOld.isEmpty())

        // Live (repeats = false): unchanged counter over 10 s is a true 0.0 rate, while missing NetOut emits nothing.
        val zeroRate = rates.convert(
            MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 110.0, 500.0, life))),
            repeats = false,
        )
        assertEquals(1, zeroRate.size)
        assertEquals(0.0, zeroRate.single().value)
        assertEquals(110.0, zeroRate.single().time)

        // Exactly 60 s elapsed produces a rate.
        val at60 = rates.convert(MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 170.0, 1100.0, life))))
        assertEquals(10.0, at60.single().value, 1e-9)

        // Over 60 s elapsed (61 s) produces no rate and resets baseline.
        assertTrue(rates.convert(MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, 231.0, 5000.0, life)))).isEmpty())
    }

    @Test fun repeatsTrueSkipsUnchangedCountsWithin25sAndAveragesAcrossFullGap() {
        val rates = MetricRates()
        val life = "inv-1"
        fun step(t: Double, count: Double) = rates.convert(
            MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, t, count, life))),
            repeats = true,
        )

        assertTrue(step(100.0, 1000.0).isEmpty())
        // 5 s later, unchanged: skipped, t=100 baseline kept.
        assertTrue(step(105.0, 1000.0).isEmpty())
        // Out-of-order t=103 after seeing t=105 is still ignored.
        assertTrue(step(103.0, 1500.0).isEmpty())
        // 10 s after baseline (t=110), counter jumps by +2000: averages over full 10 s => 200 B/s (not 2000 / 5 = 400).
        val refreshed = step(110.0, 3000.0)
        assertEquals(200.0, refreshed.single().value, 1e-9)

        // Unchanged for 20 s (< 25 s): still skipped.
        assertTrue(step(130.0, 3000.0).isEmpty())
        // Unchanged for 25 s (>= 25 s): now reported as true zero.
        val realZero = step(135.0, 3000.0)
        assertEquals(0.0, realZero.single().value)
    }

    @Test fun loneGuestCpuZeroIsHeldBackAndDroppedOrEmittedCorrectly() {
        val rates = MetricRates()
        val key = MetricKey(guest, Metric.Cpu)
        val nodeKey = MetricKey(node, Metric.Cpu)

        // Sequence 1: 0.25 -> 0.0 (held) -> 0.20 (drops the lone zero).
        assertEquals(listOf(10.0 to 0.25), rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 10.0, 0.25)))).map { it.time to it.value })
        assertTrue(rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 12.0, 0.0)))).isEmpty())
        assertEquals(listOf(14.0 to 0.20), rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 14.0, 0.20)))).map { it.time to it.value })

        // Sequence 2: 0.20 -> 0.0 (held) -> 0.01 (below 0.02 => emits held zero AND 0.01 in order).
        assertTrue(rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 16.0, 0.0)))).isEmpty())
        assertEquals(
            listOf(16.0 to 0.0, 18.0 to 0.01),
            rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 18.0, 0.01)))).map { it.time to it.value },
        )

        // Sequence 3: last was 0.01 (not > 0.02), so an exact 0.0 passes through immediately.
        assertEquals(listOf(20.0 to 0.0), rates.convert(MetricBatch(gauges = listOf(GaugeReading(key, 20.0, 0.0)))).map { it.time to it.value })

        // Node CPU exact 0.0 is never held back.
        assertEquals(listOf(10.0 to 0.30), rates.convert(MetricBatch(gauges = listOf(GaugeReading(nodeKey, 10.0, 0.30)))).map { it.time to it.value })
        assertEquals(listOf(12.0 to 0.0), rates.convert(MetricBatch(gauges = listOf(GaugeReading(nodeKey, 12.0, 0.0)))).map { it.time to it.value })
    }

    @Test fun forgetAndClearResetRememberedState() {
        val rates = MetricRates()
        val life = "run"
        rates.convert(
            MetricBatch(
                counters = listOf(
                    CounterReading(guest, MetricCounter.NetIn, null, 100.0, 1000.0, life),
                    CounterReading(otherGuest, MetricCounter.NetIn, null, 100.0, 1000.0, life),
                ),
            ),
        )
        rates.forget(listOf(guest))

        val points = rates.convert(
            MetricBatch(
                counters = listOf(
                    CounterReading(guest, MetricCounter.NetIn, null, 110.0, 2000.0, life),
                    CounterReading(otherGuest, MetricCounter.NetIn, null, 110.0, 2000.0, life),
                ),
            ),
        )
        assertEquals(listOf(otherGuest), points.map { it.key.target })

        rates.clear()
        val afterClear = rates.convert(
            MetricBatch(counters = listOf(CounterReading(otherGuest, MetricCounter.NetIn, null, 120.0, 3000.0, life))),
        )
        assertTrue(afterClear.isEmpty())
    }

    @Test fun theInventoryMayBeReadEveryFewMinutes() {
        val rates = MetricRates()
        fun step(t: Double, count: Double) = rates.convert(
            MetricBatch(counters = listOf(CounterReading(guest, MetricCounter.NetIn, null, t, count, "run"))), repeats = true,
        )
        step(100.0, 0.0)
        assertEquals(10.0, step(220.0, 1200.0).single().value, 1e-9)
        assertEquals(1.0, step(520.0, 1500.0).single().value, 1e-9)
        assertTrue(step(821.0, 9000.0).isEmpty(), "after five minutes the average says too little")
    }
}
