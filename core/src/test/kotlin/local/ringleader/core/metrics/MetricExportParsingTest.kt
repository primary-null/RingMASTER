package local.ringleader.core.metrics

import local.ringleader.core.AnswerRefusedException
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricExportParsingTest {
    private val remote = "https://pve.example.test:8006"
    private val otherRemote = "https://other.example.test:8006"
    private val vm100 = Guest(remote, 100, "web", "pve1", "VM", "running")
    private val ct101 = Guest(
        remote, 101, "db", "pve2", "Container", "running",
        metrics = GuestListMetrics(maxCpu = 2.0),
    )
    private val foreignVm = Guest(otherRemote, 100, "foreign", "pve9", "VM", "running")

    @Test fun parsesRealPveWireEnvelopeAllTargetTypesCpuCoresAndLife() {
        // Real Proxmox GET /api2/json/cluster/metrics/export wraps { data: [...] } inside {"data": ...}.
        // Counters and cpu_current intentionally appear BEFORE uptime and cpu_max, matching PullMetric.pm.
        val body = """
            {
              "data": {
                "data": [
                  {"id":"node/pve1","metric":"uptime","timestamp":1700000100,"type":"gauge","value":86400},
                  {"id":"node/pve1","metric":"net_in","timestamp":1700000100,"type":"derive","value":120000},
                  {"id":"node/pve1","metric":"net_out","timestamp":1700000100,"type":"derive","value":80000},
                  {"id":"node/pve1","metric":"cpu_avg1","timestamp":1700000100,"type":"gauge","value":"0.55"},
                  {"id":"node/pve1","metric":"cpu_avg5","timestamp":1700000100,"type":"gauge","value":0.45},
                  {"id":"node/pve1","metric":"cpu_avg15","timestamp":1700000100,"type":"gauge","value":0.35},
                  {"id":"node/pve1","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.22},
                  {"id":"node/pve1","metric":"cpu_iowait","timestamp":1700000100,"type":"gauge","value":0.03},
                  {"id":"node/pve1","metric":"mem_total","timestamp":1700000100,"type":"gauge","value":16000},
                  {"id":"node/pve1","metric":"mem_used","timestamp":1700000100,"type":"gauge","value":6000},
                  {"id":"node/pve1","metric":"swap_total","timestamp":1700000100,"type":"gauge","value":4000},
                  {"id":"node/pve1","metric":"swap_used","timestamp":1700000100,"type":"gauge","value":0},
                  {"id":"node/pve1","metric":"disk_total","timestamp":1700000100,"type":"gauge","value":100000},
                  {"id":"node/pve1","metric":"disk_used","timestamp":1700000100,"type":"gauge","value":25000},

                  {"id":"qemu/100","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.5},
                  {"id":"qemu/100","metric":"mem_used","timestamp":1700000100,"type":"gauge","value":2048},
                  {"id":"qemu/100","metric":"disk_read","timestamp":1700000100,"type":"derive","value":50000},
                  {"id":"qemu/100","metric":"disk_write","timestamp":1700000100,"type":"counter","value":25000},
                  {"id":"qemu/100","metric":"net_in","timestamp":1700000100,"type":"derive","value":9000},
                  {"id":"qemu/100","metric":"net_out","timestamp":1700000100,"type":"derive","value":4000},
                  {"id":"qemu/100","metric":"uptime","timestamp":1700000100,"type":"gauge","value":600},
                  {"id":"qemu/100","metric":"cpu_max","timestamp":1700000100,"type":"gauge","value":4},
                  {"id":"qemu/100","metric":"mem_total","timestamp":1700000100,"type":"gauge","value":4096},
                  {"id":"qemu/100","metric":"disk_total","timestamp":1700000100,"type":"gauge","value":32768},
                  {"id":"qemu/100","metric":"disk_used","timestamp":1700000100,"type":"gauge","value":0},

                  {"id":"lxc/101","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.25},
                  {"id":"lxc/101","metric":"disk_used","timestamp":1700000100,"type":"gauge","value":1024},
                  {"id":"lxc/101","metric":"net_in","timestamp":1700000100,"type":"derive","value":300},

                  {"id":"storage/pve1/local","metric":"disk_used","timestamp":1700000100,"type":"gauge","value":12000},
                  {"id":"storage/pve1/local","metric":"disk_total","timestamp":1700000100,"type":"gauge","value":50000},

                  {"id":"qemu/999","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.9},
                  {"id":"unknown/1","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.5},
                  {"id":"node/pve1","metric":"cpu_current","timestamp":1700000100,"type":"derive","value":0.99},
                  {"id":"node/pve1","metric":"mem_used","timestamp":1700000100,"type":"gauge","value":null}
                ]
              }
            }
        """.trimIndent()

        val batch = parseMetricsExport(body, remote, listOf(vm100, ct101, foreignVm))
        val node = MetricTarget.Node("pve1")
        val vmTarget = MetricTarget.Guest(vm100.resource)
        val ctTarget = MetricTarget.Guest(ct101.resource)
        val storage = MetricTarget.Storage("pve1", "local")

        val gauges = batch.gauges.associate { it.key to it.value }
        assertTrue(batch.gauges.all { it.time == 1700000100.0 })
        assertTrue(batch.counters.all { it.time == 1700000100.0 })

        // Node gauges
        assertEquals(0.22, gauges[MetricKey(node, Metric.Cpu)])
        assertEquals(0.03, gauges[MetricKey(node, Metric.CpuWait)])
        assertEquals(0.55, gauges[MetricKey(node, Metric.Load1)])
        assertEquals(0.45, gauges[MetricKey(node, Metric.Load5)])
        assertEquals(0.35, gauges[MetricKey(node, Metric.Load15)])
        assertEquals(6000.0, gauges[MetricKey(node, Metric.MemoryUsed)])
        assertEquals(16000.0, gauges[MetricKey(node, Metric.MemoryTotal)])
        assertEquals(0.0, gauges[MetricKey(node, Metric.SwapUsed)])
        assertEquals(4000.0, gauges[MetricKey(node, Metric.SwapTotal)])
        assertEquals(25000.0, gauges[MetricKey(node, Metric.DiskUsed)])
        assertEquals(100000.0, gauges[MetricKey(node, Metric.DiskTotal)])

        // VM gauges + CpuCores from cpu_max (0.5 * 4 = 2.0); VM disk_used=0 omitted.
        assertEquals(0.5, gauges[MetricKey(vmTarget, Metric.Cpu)])
        assertEquals(2.0, gauges[MetricKey(vmTarget, Metric.CpuCores)])
        assertEquals(2048.0, gauges[MetricKey(vmTarget, Metric.MemoryUsed)])
        assertEquals(4096.0, gauges[MetricKey(vmTarget, Metric.MemoryTotal)])
        assertEquals(32768.0, gauges[MetricKey(vmTarget, Metric.DiskTotal)])
        assertNull(gauges[MetricKey(vmTarget, Metric.DiskUsed)])

        // Container falls back to guest.metrics.maxCpu (0.25 * 2 = 0.5) when cpu_max was omitted.
        assertEquals(0.25, gauges[MetricKey(ctTarget, Metric.Cpu)])
        assertEquals(0.5, gauges[MetricKey(ctTarget, Metric.CpuCores)])
        assertEquals(1024.0, gauges[MetricKey(ctTarget, Metric.DiskUsed)])

        // Storage gauges
        assertEquals(12000.0, gauges[MetricKey(storage, Metric.DiskUsed)])
        assertEquals(50000.0, gauges[MetricKey(storage, Metric.DiskTotal)])

        // Unknown guest 999 and foreign guest were skipped.
        assertFalse(batch.gauges.any { (it.key.target as? MetricTarget.Guest)?.resource?.vmid == 999 })
        assertFalse(batch.gauges.any { (it.key.target as? MetricTarget.Guest)?.resource?.remote == otherRemote })

        // Counters carry CounterLife with node + uptime start time from the same timestamp.
        val vmNetIn = batch.counters.single { it.target == vmTarget && it.counter == MetricCounter.NetIn }
        val vmLife = vmNetIn.life as CounterLife
        assertEquals("pve1", vmLife.node)
        assertNull(vmLife.pid)
        assertEquals(600.0, vmLife.uptime)
        assertEquals(1700000100.0 - 600.0, vmLife.startTime)

        val nodeNetOut = batch.counters.single { it.target == node && it.counter == MetricCounter.NetOut }
        val nodeLife = nodeNetOut.life as CounterLife
        assertEquals("pve1", nodeLife.node)
        assertEquals(86400.0, nodeLife.uptime)
        assertEquals(1700000100.0 - 86400.0, nodeLife.startTime)

        // Container without uptime row still carries its node in CounterLife.
        val ctNetIn = batch.counters.single { it.target == ctTarget && it.counter == MetricCounter.NetIn }
        val ctLife = ctNetIn.life as CounterLife
        assertEquals("pve2", ctLife.node)
        assertNull(ctLife.uptime)
        assertNull(ctLife.startTime)
    }

    @Test fun acceptsFlatDataArrayAndHandlesEscapedStrings() {
        val body = """{"data":[{"id":"node\/pve1","metric":"cpu_current","timestamp":"1700000200","type":"gauge","value":"0.15","extra":{"nested":[1,2,3]}}]}"""
        val batch = parseMetricsExport(body, remote, emptyList())
        assertEquals(1, batch.gauges.size)
        assertEquals(MetricTarget.Node("pve1"), batch.gauges[0].key.target)
        assertEquals(1700000200.0, batch.gauges[0].time)
        assertEquals(0.15, batch.gauges[0].value)
    }

    @Test fun refusesHostileNesting() {
        val deep = "{\"data\":" + "[".repeat(100) + "]".repeat(100) + "}"
        assertFailsWith<AnswerRefusedException> { parseMetricsExport(deep, remote, emptyList()) }
    }

    @Test fun large15MbExportParsesQuicklyInLinearTime() {
        val guests = (100 until 150).map { id ->
            Guest(remote, id, "vm-$id", "pve1", "VM", "running")
        }
        val sb = StringBuilder(15_800_000)
        sb.append("""{"data":{"data":[""")
        var first = true
        // 50 guests x 360 timestamps x 9 metrics = 162,000 rows (~15 MB JSON).
        val generations = 360
        for (tick in 0 until generations) {
            val ts = 1_700_000_000L + tick * 10L
            for (id in 100 until 150) {
                fun row(metric: String, type: String, value: String) {
                    if (!first) sb.append(',') else first = false
                    sb.append("""{"id":"qemu/""").append(id)
                        .append("""","metric":"""").append(metric)
                        .append("""","timestamp":""").append(ts)
                        .append(""","type":"""").append(type)
                        .append("""","value":""").append(value).append('}')
                }
                row("cpu_current", "gauge", "0.25")
                row("mem_used", "gauge", "2147483648")
                row("disk_read", "derive", (tick * 1024L).toString())
                row("disk_write", "derive", (tick * 512L).toString())
                row("net_in", "derive", (tick * 2048L).toString())
                row("net_out", "derive", (tick * 1024L).toString())
                row("uptime", "gauge", (1000L + tick * 10L).toString())
                row("cpu_max", "gauge", "4")
                row("mem_total", "gauge", "4294967296")
            }
        }
        sb.append("]}}")
        val body = sb.toString()
        assertTrue(body.length >= 14_000_000, "Expected ~15 MB fixture, got ${body.length} bytes")

        val startNanos = System.nanoTime()
        val batch = parseMetricsExport(body, remote, guests)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        val samples = 50 * generations
        // Per guest per tick: cpu_current + CpuCores + mem_used + mem_total = 4 gauges; 4 counters.
        assertEquals(samples * 4, batch.gauges.size)
        assertEquals(samples * 4, batch.counters.size)
        assertNotNull(batch.counters.last().life)
        assertTrue(elapsedMs < 5_000L, "15 MB export took ${elapsedMs} ms (expected linear-time parse < 5000 ms)")
    }
}
