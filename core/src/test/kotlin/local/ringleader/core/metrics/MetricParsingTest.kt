package local.ringleader.core.metrics

import local.ringleader.core.AnswerRefusedException
import local.ringleader.core.Guest
import local.ringleader.core.GuestListMetrics
import local.ringleader.core.Overview
import local.ringleader.core.RecordedMember
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricParsingTest {
    private val remote = "https://pve.example.test:8006"
    private val vm = Guest(remote, 100, "web", "pve1", "VM", "running")
    private val ct = Guest(remote, 101, "db", "pve1", "Container", "running")

    @Test fun pve9VmStatusParsesGaugesPressureBlockstatAndNics() {
        val body = """
            {
              "data": {
                "status": "running",
                "pid": 4321,
                "uptime": 1200,
                "cpus": 4,
                "cpu": 0.35,
                "mem": 2147483648,
                "maxmem": 4294967296,
                "memhost": 2684354560,
                "disk": 0,
                "maxdisk": 34359738368,
                "netin": 9000,
                "netout": 4500,
                "diskread": 120000,
                "diskwrite": 60000,
                "pressurecpusome": "1.25",
                "pressurecpufull": 0.5,
                "pressureiosome": "2.75",
                "pressureiofull": "0.10",
                "pressurememorysome": 3.0,
                "pressurememoryfull": "0.00",
                "blockstat": {
                  "scsi0": {
                    "rd_bytes": 100000,
                    "wr_bytes": 50000,
                    "rd_operations": 400,
                    "wr_operations": 200,
                    "rd_total_time_ns": 80000000,
                    "wr_total_time_ns": 40000000
                  },
                  "ide2": {
                    "rd_bytes": 20000,
                    "wr_bytes": 10000,
                    "rd_operations": 50,
                    "wr_operations": 0,
                    "rd_total_time_ns": 5000000,
                    "wr_total_time_ns": 0
                  }
                },
                "nics": {
                  "tap100i0": { "netin": 7000, "netout": 3000 },
                  "tap100i1": { "netin": 2000, "netout": 1500 }
                }
              }
            }
        """.trimIndent()
        val at = 1_700_000_000.0
        val batch = parseGuestMetrics(vm, body, at)
        val target = MetricTarget.Guest(vm.resource)
        val gauges = batch.gauges.associate { it.key to it.value }

        assertEquals(0.35, gauges[MetricKey(target, Metric.Cpu)])
        assertEquals(2147483648.0, gauges[MetricKey(target, Metric.MemoryUsed)])
        assertEquals(4294967296.0, gauges[MetricKey(target, Metric.MemoryTotal)])
        assertEquals(2684354560.0, gauges[MetricKey(target, Metric.MemoryHost)])
        assertNull(gauges[MetricKey(target, Metric.DiskUsed)], "VM disk=0 means unknown and must be omitted")
        assertEquals(34359738368.0, gauges[MetricKey(target, Metric.DiskTotal)])
        assertEquals(1.25, gauges[MetricKey(target, Metric.PressureCpuSome)])
        assertEquals(0.5, gauges[MetricKey(target, Metric.PressureCpuFull)])
        assertEquals(2.75, gauges[MetricKey(target, Metric.PressureIoSome)])
        assertEquals(0.10, gauges[MetricKey(target, Metric.PressureIoFull)])
        assertEquals(3.0, gauges[MetricKey(target, Metric.PressureMemorySome)])
        assertEquals(0.0, gauges[MetricKey(target, Metric.PressureMemoryFull)])
        assertTrue(batch.gauges.all { it.time == at })

        val counters = batch.counters.associateBy { Triple(it.counter, it.instance, it.target) }
        assertEquals(9000.0, counters[Triple(MetricCounter.NetIn, null, target)]?.count)
        assertEquals(4500.0, counters[Triple(MetricCounter.NetOut, null, target)]?.count)
        assertEquals(120000.0, counters[Triple(MetricCounter.DiskRead, null, target)]?.count)
        assertEquals(60000.0, counters[Triple(MetricCounter.DiskWrite, null, target)]?.count)

        assertEquals(100000.0, counters[Triple(MetricCounter.DiskRead, "scsi0", target)]?.count)
        assertEquals(50000.0, counters[Triple(MetricCounter.DiskWrite, "scsi0", target)]?.count)
        assertEquals(400.0, counters[Triple(MetricCounter.DiskReadOps, "scsi0", target)]?.count)
        assertEquals(200.0, counters[Triple(MetricCounter.DiskWriteOps, "scsi0", target)]?.count)
        assertEquals(80000000.0, counters[Triple(MetricCounter.DiskReadNanos, "scsi0", target)]?.count)
        assertEquals(40000000.0, counters[Triple(MetricCounter.DiskWriteNanos, "scsi0", target)]?.count)
        assertEquals(50.0, counters[Triple(MetricCounter.DiskReadOps, "ide2", target)]?.count)

        // Direction check: per-NIC netin/netout are guest-view and agree with totals (7000+2000=9000 in, 3000+1500=4500 out).
        assertEquals(7000.0, counters[Triple(MetricCounter.NetIn, "net0", target)]?.count)
        assertEquals(3000.0, counters[Triple(MetricCounter.NetOut, "net0", target)]?.count)
        assertEquals(2000.0, counters[Triple(MetricCounter.NetIn, "net1", target)]?.count)
        assertEquals(1500.0, counters[Triple(MetricCounter.NetOut, "net1", target)]?.count)

        val life = counters[Triple(MetricCounter.NetIn, null, target)]?.life as CounterLife
        assertEquals("pve1", life.node)
        assertEquals(4321L, life.pid)
        assertEquals(1200.0, life.uptime)
        assertEquals(at - 1200.0, life.startTime)
    }

    @Test fun pve8VmAndContainerRepliesHandleMissingFieldsAndZeroDisk() {
        // PVE 8 VM omits memhost and all pressure fields.
        val pve8Vm = """
            {"data":{"status":"running","pid":99,"uptime":60,"cpu":0.1,"mem":512,"maxmem":1024,"disk":0,"maxdisk":2048,"netin":10,"netout":20}}
        """.trimIndent()
        val vmBatch = parseGuestMetrics(vm, pve8Vm, 1000.0)
        val vmMetrics = vmBatch.gauges.map { it.key.metric }.toSet()
        assertFalse(Metric.MemoryHost in vmMetrics)
        assertFalse(Metric.PressureCpuSome in vmMetrics)
        assertFalse(Metric.DiskUsed in vmMetrics)
        assertTrue(Metric.DiskTotal in vmMetrics)

        // Container keeps swap/maxswap and disk=0 (valid used bytes, unlike VM unknown 0) and maps veth101i0 -> net0.
        val ctBody = """
            {
              "data": {
                "status": "running",
                "pid": "512",
                "uptime": "300",
                "cpu": "0.05",
                "mem": "1048576",
                "maxmem": "2097152",
                "swap": 0,
                "maxswap": 524288,
                "disk": 0,
                "maxdisk": 8589934592,
                "netin": "100",
                "netout": "200",
                "diskread": 0,
                "diskwrite": 0,
                "nics": { "veth101i0": { "netin": "100", "netout": "200" } }
              }
            }
        """.trimIndent()
        val ctBatch = parseGuestMetrics(ct, ctBody, 2000.0)
        val ctTarget = MetricTarget.Guest(ct.resource)
        val ctGauges = ctBatch.gauges.associate { it.key.metric to it.value }
        assertEquals(0.05, ctGauges[Metric.Cpu])
        assertEquals(0.0, ctGauges[Metric.SwapUsed])
        assertEquals(524288.0, ctGauges[Metric.SwapTotal])
        assertEquals(0.0, ctGauges[Metric.DiskUsed])
        assertEquals(8589934592.0, ctGauges[Metric.DiskTotal])
        assertNotNull(ctBatch.counters.find { it.counter == MetricCounter.NetIn && it.instance == "net0" && it.target == ctTarget })
    }

    @Test fun stoppedGuestYieldsNoCpuRateOrPressureReadings() {
        val stoppedBody = """
            {
              "data": {
                "status": "stopped",
                "cpu": 0.0,
                "mem": 0,
                "maxmem": 4294967296,
                "disk": 0,
                "maxdisk": 34359738368,
                "netin": 500,
                "netout": 600,
                "diskread": 700,
                "diskwrite": 800,
                "pressurecpusome": 1.0,
                "pressureiosome": 2.0,
                "pressurememoryfull": 3.0,
                "blockstat": { "scsi0": { "rd_bytes": 100, "wr_bytes": 200 } },
                "nics": { "tap100i0": { "netin": 500, "netout": 600 } }
              }
            }
        """.trimIndent()
        val batch = parseGuestMetrics(vm, stoppedBody, 5000.0)
        assertTrue(batch.counters.isEmpty(), "Stopped guest must emit no counter readings")
        val metrics = batch.gauges.map { it.key.metric }.toSet()
        assertFalse(Metric.Cpu in metrics)
        assertFalse(Metric.PressureCpuSome in metrics)
        assertFalse(Metric.PressureIoSome in metrics)
        assertFalse(Metric.PressureMemoryFull in metrics)
        assertEquals(4294967296.0, batch.gauges.first { it.key.metric == Metric.MemoryTotal }.value)
    }

    @Test fun nodeStatusHandlesPve8AndPve9ShapesAndStringLoadavg() {
        val pve9 = """
            {
              "data": {
                "cpu": 0.125,
                "wait": 0.02,
                "loadavg": ["0.42", "0.38", "0.31"],
                "memory": { "used": 8000, "total": 16000, "available": 7500, "free": 5000 },
                "swap": { "used": 100, "total": 4000, "free": 3900 },
                "ksm": { "shared": 512 },
                "rootfs": { "used": 20000, "total": 100000, "avail": 80000 }
              }
            }
        """.trimIndent()
        val batch9 = parseNodeMetrics("pve1", pve9, 1000.0)
        val g9 = batch9.gauges.associate { it.key.metric to it.value }
        assertTrue(batch9.counters.isEmpty())
        assertEquals(0.125, g9[Metric.Cpu])
        assertEquals(0.02, g9[Metric.CpuWait])
        assertEquals(0.42, g9[Metric.Load1])
        assertEquals(0.38, g9[Metric.Load5])
        assertEquals(0.31, g9[Metric.Load15])
        assertEquals(8000.0, g9[Metric.MemoryUsed])
        assertEquals(16000.0, g9[Metric.MemoryTotal])
        assertEquals(7500.0, g9[Metric.MemoryAvailable])
        assertEquals(100.0, g9[Metric.SwapUsed])
        assertEquals(4000.0, g9[Metric.SwapTotal])
        assertEquals(512.0, g9[Metric.KsmShared])
        assertEquals(20000.0, g9[Metric.DiskUsed])
        assertEquals(100000.0, g9[Metric.DiskTotal])

        // PVE 8 omits memory.available, and partial replies may omit optional blocks like ksm/swap.
        val pve8Minimal = """
            {
              "data": {
                "cpu": "0.25",
                "loadavg": ["1.0", null],
                "memory": { "used": 4000, "total": 8000 },
                "rootfs": { "used": 0, "total": 50000 }
              }
            }
        """.trimIndent()
        val g8 = parseNodeMetrics("pve1", pve8Minimal, 1000.0).gauges.associate { it.key.metric to it.value }
        assertEquals(0.25, g8[Metric.Cpu])
        assertEquals(1.0, g8[Metric.Load1])
        assertNull(g8[Metric.Load5])
        assertNull(g8[Metric.Load15])
        assertNull(g8[Metric.CpuWait])
        assertNull(g8[Metric.MemoryAvailable])
        assertNull(g8[Metric.SwapUsed])
        assertNull(g8[Metric.KsmShared])
        assertEquals(0.0, g8[Metric.DiskUsed])
    }

    @Test fun inventoryMetricsEmitsRunningGuestsAndNodesAndSkipsStoppedAndTemplates() {
        val runningVm = vm.copy(
            metrics = GuestListMetrics(
                cpuFraction = 0.25,
                maxCpu = 4.0,
                memoryBytes = 2048L,
                memoryLimitBytes = 4096L,
                uptimeSeconds = 600L,
                netIn = 10_000L,
                netOut = 5_000L,
            ),
        )
        val stoppedVm = Guest(
            remote, 102, "off", "pve1", "VM", "stopped",
            metrics = GuestListMetrics(cpuFraction = 0.0, maxCpu = 2.0, memoryBytes = 0L, memoryLimitBytes = 1024L, netIn = 0L),
        )
        val templateVm = Guest(
            remote, 900, "tmpl", "pve1", "VM", "running", template = true,
            metrics = GuestListMetrics(cpuFraction = 0.5, maxCpu = 2.0, memoryBytes = 512L, memoryLimitBytes = 1024L, netIn = 10L),
        )
        val member = RecordedMember(remote, "pve1", "online", null, 0.4, 16.0, 8192L, 32768L, 1000L, 5000L, 9000L)
        val overview = Overview(1, listOf(runningVm, stoppedVm, templateVm), members = listOf(member))

        val batch = parseInventoryMetrics(overview, 2000.0)
        val vmTarget = MetricTarget.Guest(runningVm.resource)
        val nodeTarget = MetricTarget.Node("pve1")
        val gauges = batch.gauges.associate { it.key to it.value }

        assertEquals(0.25, gauges[MetricKey(vmTarget, Metric.Cpu)])
        assertEquals(1.0, gauges[MetricKey(vmTarget, Metric.CpuCores)])
        assertEquals(2048.0, gauges[MetricKey(vmTarget, Metric.MemoryUsed)])
        assertEquals(4096.0, gauges[MetricKey(vmTarget, Metric.MemoryTotal)])
        assertEquals(0.4, gauges[MetricKey(nodeTarget, Metric.Cpu)])
        assertEquals(8192.0, gauges[MetricKey(nodeTarget, Metric.MemoryUsed)])
        assertEquals(32768.0, gauges[MetricKey(nodeTarget, Metric.MemoryTotal)])

        assertFalse(batch.gauges.any { it.key.target == MetricTarget.Guest(stoppedVm.resource) })
        assertFalse(batch.gauges.any { it.key.target == MetricTarget.Guest(templateVm.resource) })
        assertEquals(2, batch.counters.size)
        assertTrue(batch.counters.all { it.counter == MetricCounter.NetIn || it.counter == MetricCounter.NetOut })
    }

    @Test fun hostileNestingIsRefused() {
        val deep = "{\"data\":" + "[".repeat(100) + "]".repeat(100) + "}"
        assertFailsWith<AnswerRefusedException> { parseGuestMetrics(vm, deep, 1000.0) }
        assertFailsWith<AnswerRefusedException> { parseNodeMetrics("pve1", deep, 1000.0) }
    }

    @Test fun endlessNamesFromTheServerAreLeftOut() {
        val fits = "d".repeat(128)
        val long = "d".repeat(129)
        val digits = "1".repeat(200)
        val body = """{"data":{"status":"running","uptime":5,
            "blockstat":{"$fits":{"rd_bytes":1},"$long":{"rd_bytes":1}},
            "nics":{"tap100i0":{"netin":1},"tap100i$digits":{"netin":1},"net$digits":{"netin":1}}}}"""
        val names = parseGuestMetrics(vm, body, 100.0).counters.map { it.instance }
        assertEquals(setOf<String?>(fits, "net0"), names.toSet())

        fun row(storage: String) = """{"id":"storage/pve1/$storage","metric":"disk_used","timestamp":100,"type":"gauge","value":5}"""
        val export = parseMetricsExport("""{"data":[${row(fits)},${row(long)}]}""", remote, emptyList())
        assertEquals(listOf<MetricTarget>(MetricTarget.Storage("pve1", fits)), export.gauges.map { it.key.target })
    }
}
