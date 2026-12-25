package local.ringleader.core.metrics

import kotlinx.coroutines.runBlocking
import local.ringleader.core.ANSWER_LIMIT_LARGE
import local.ringleader.core.AuditCerts
import local.ringleader.core.Connection
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.Guest
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.HistoryPoint
import local.ringleader.core.OneShotServer
import local.ringleader.core.PDM_KIND
import local.ringleader.core.ProxmoxTransport
import local.ringleader.core.Redact
import local.ringleader.core.answerLimit
import local.ringleader.core.historyKeys
import local.ringleader.core.nearestHistory
import local.ringleader.core.parseHistory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveMetricGatewayAndCoreUpdatesTest {
    private val store = AuditCerts.generate("metrics-leaf")
    private val pin = AuditCerts.pin(AuditCerts.cert(store))

    private fun server(answer: (String) -> Pair<Int, String>) =
        OneShotServer(AuditCerts.serverContext(store), answer = answer)

    private fun conn(address: String, kind: String = DIRECT_PVE_KIND) =
        Connection(address, "root@pam!metrics", "token-secret", pin, kind)

    @Test fun exportPathFormattingAndValidation() {
        assertEquals(
            "/api2/json/cluster/metrics/export?history=1&start-time=1700000000",
            metricsExportPath(since = 1_700_000_000.9, history = true, node = null),
        )
        assertEquals(
            "/api2/json/cluster/metrics/export?history=0",
            metricsExportPath(since = null, history = false, node = null),
        )
        assertEquals(
            "/api2/json/cluster/metrics/export?history=1&start-time=1700000000&node-list=pve-1",
            metricsExportPath(since = 1_700_000_000.0, history = true, node = "pve-1"),
        )
        assertEquals(
            "/api2/json/cluster/metrics/export?history=0&node-list=pve1",
            metricsExportPath(since = null, history = false, node = "pve1"),
        )
        assertFailsWith<IllegalArgumentException> { metricsExportPath(since = -1.0, history = true) }
        assertFailsWith<IllegalArgumentException> { metricsExportPath(since = Double.NaN, history = true) }
        assertFailsWith<IllegalArgumentException> { metricsExportPath(since = null, history = false, node = "../bad") }
    }

    @Test fun liveGatewayReadsExportGuestAndNodeAndAllowsLargeExport() {
        val pad = "x".repeat(5 * 1024 * 1024)
        val exportJson = """{"data":{"data":[""" +
            """{"id":"qemu/100","metric":"cpu_current","timestamp":1700000100,"type":"gauge","value":0.4},""" +
            """{"id":"qemu/100","metric":"cpu_max","timestamp":1700000100,"type":"gauge","value":2}""" +
            """]},"pad":"$pad"}"""
        val guestJson = """{"data":{"status":"running","pid":123,"uptime":50,"cpu":0.3,"mem":1024,"maxmem":2048,"netin":500,"netout":250}}"""
        val nodeJson = """{"data":{"cpu":0.15,"wait":0.01,"loadavg":["0.2","0.3","0.4"],""" +
            """"memory":{"used":4000,"total":8000,"available":3500},"rootfs":{"used":100,"total":1000}}}"""

        server { head ->
            val line = head.lineSequence().first()
            when {
                line.startsWith("GET /api2/json/cluster/metrics/export") -> 200 to exportJson
                line.startsWith("GET /api2/json/nodes/pve1/qemu/100/status/current") -> 200 to guestJson
                line.startsWith("GET /api2/json/nodes/pve1/status") -> 200 to nodeJson
                else -> 404 to "{}"
            }
        }.use { s ->
            conn(s.address).use { c ->
                val vm = Guest(c.remoteKey, 100, "web", "pve1", "VM", "running")
                val gateway = LiveMetricGateway(ProxmoxTransport(1000, 5000)) { listOf(vm) }

                val exportBatch = runBlocking { gateway.export(c, since = 1_700_000_000.0, history = true, node = "pve1") }
                assertEquals(0.4, exportBatch.gauges.first { it.key.metric == Metric.Cpu }.value)
                assertEquals(0.8, exportBatch.gauges.first { it.key.metric == Metric.CpuCores }.value)

                val guestBatch = runBlocking { gateway.guest(c, vm, 1000.0) }
                assertEquals(0.3, guestBatch.gauges.first { it.key.metric == Metric.Cpu }.value)
                assertEquals(500.0, guestBatch.counters.first { it.counter == MetricCounter.NetIn }.count)

                val nodeBatch = runBlocking { gateway.node(c, "pve1", 1000.0) }
                assertEquals(0.15, nodeBatch.gauges.first { it.key.metric == Metric.Cpu }.value)
                assertEquals(3500.0, nodeBatch.gauges.first { it.key.metric == Metric.MemoryAvailable }.value)

                assertEquals(
                    listOf(
                        "GET /api2/json/cluster/metrics/export?history=1&start-time=1700000000&node-list=pve1",
                        "GET /api2/json/nodes/pve1/qemu/100/status/current",
                        "GET /api2/json/nodes/pve1/status",
                    ),
                    s.requests.toList(),
                )
            }
        }
    }

    @Test fun liveGatewayPropagatesHttpErrorsWithoutSwallowing() {
        var status = 403
        server { status to "{}" }.use { s ->
            conn(s.address).use { c ->
                val gateway = LiveMetricGateway(ProxmoxTransport(1000, 5000)) { emptyList() }
                assertFailsWith<GuestPermissionException> { runBlocking { gateway.export(c, null, false) } }

                status = 404
                val e404 = assertFailsWith<IllegalStateException> { runBlocking { gateway.export(c, null, false) } }
                assertTrue("404" in e404.message.orEmpty(), e404.message)

                status = 501
                val e501 = assertFailsWith<IllegalStateException> { runBlocking { gateway.export(c, null, false) } }
                assertTrue("501" in e501.message.orEmpty(), e501.message)

                status = 400
                val e400 = assertFailsWith<IllegalStateException> { runBlocking { gateway.export(c, null, false) } }
                assertTrue("400" in e400.message.orEmpty(), e400.message)
            }
        }
    }

    @Test fun liveGatewayRefusesPdmAndForeignGuestsBeforeNetwork() {
        val gateway = LiveMetricGateway { emptyList() }
        Connection("https://127.0.0.1:1", "root@pam!t", "secret", pin, PDM_KIND).use { pdm ->
            assertFailsWith<IllegalArgumentException> { runBlocking { gateway.export(pdm, null, false) } }
            assertFailsWith<IllegalArgumentException> { runBlocking { gateway.node(pdm, "pve1", 100.0) } }
        }
        Connection("https://127.0.0.1:1", "root@pam!t", "secret", pin).use { pve ->
            val foreign = Guest("https://other.example.test:8006", 100, "x", "pve1", "VM", "running")
            assertFailsWith<IllegalArgumentException> { runBlocking { gateway.guest(pve, foreign, 100.0) } }
            assertFailsWith<IllegalArgumentException> { runBlocking { gateway.node(pve, "../evil", 100.0) } }
        }
    }

    @Test fun storageWireAndRedactSupportMetricsExportRouteAndQueryParams() {
        assertEquals(ANSWER_LIMIT_LARGE, answerLimit("/api2/json/cluster/metrics/export"))
        assertEquals(ANSWER_LIMIT_LARGE, answerLimit("/api2/json/cluster/metrics/export?history=1&start-time=1700000000"))

        val url = "/api2/json/cluster/metrics/export?history=1&start-time=1700000000&local-only=0&node-list=pve1"
        assertEquals(url, Redact.url(url))
        assertEquals("GET $url", Redact.text("GET $url"))
        val withSecret = "$url&token=synthetic-secret"
        assertFalse("synthetic-secret" in Redact.url(withSecret))
    }

    @Test fun historyKeysExtendedInOrderAndParsed() {
        val expectedNew = listOf(
            "memhost", "arcsize", "memavailable", "pressurecpufull", "rootused", "roottotal", "disk", "maxdisk",
        )
        assertEquals("cpu", historyKeys.first())
        assertEquals(expectedNew, historyKeys.takeLast(expectedNew.size))

        val body = """
            {"data":[{"time":10,"memhost":1,"arcsize":2,"memavailable":3,"pressurecpufull":4,"rootused":5,"roottotal":6,"disk":7,"maxdisk":8}]}
        """.trimIndent()
        val point = parseHistory(body).single()
        assertEquals(1.0, point.values["memhost"])
        assertEquals(2.0, point.values["arcsize"])
        assertEquals(3.0, point.values["memavailable"])
        assertEquals(4.0, point.values["pressurecpufull"])
        assertEquals(5.0, point.values["rootused"])
        assertEquals(6.0, point.values["roottotal"])
        assertEquals(7.0, point.values["disk"])
        assertEquals(8.0, point.values["maxdisk"])
    }

    @Test fun nearestHistoryBinarySearchMatchesLinearScanIncludingTiesAndDuplicates() {
        assertNull(nearestHistory(emptyList(), 5.0))

        val single = listOf(HistoryPoint(10.0, emptyMap()))
        assertEquals(single[0], nearestHistory(single, 0.0))
        assertEquals(single[0], nearestHistory(single, 10.0))
        assertEquals(single[0], nearestHistory(single, 99.0))
        assertEquals(single[0], nearestHistory(single, Double.NaN))

        val points = listOf(
            HistoryPoint(1.0, mapOf("id" to 0.0)),
            HistoryPoint(3.0, mapOf("id" to 1.0)),
            HistoryPoint(3.0, mapOf("id" to 2.0)),
            HistoryPoint(5.0, mapOf("id" to 3.0)),
            HistoryPoint(9.0, mapOf("id" to 4.0)),
            HistoryPoint(9.0, mapOf("id" to 5.0)),
        )
        val queries = listOf(-5.0, 1.0, 2.0, 2.9, 3.0, 3.5, 4.0, 5.0, 7.0, 8.9, 9.0, 100.0, Double.NaN)
        for (q in queries) {
            val expected = points.minByOrNull { abs(it.time - q) }
            assertEquals(expected, nearestHistory(points, q), "query=$q")
        }

        // Exact tie between 1.0 and 3.0 at 2.0 keeps the earlier point (1.0).
        assertEquals(0.0, nearestHistory(points, 2.0)!!.values["id"])
        // Exact tie between 5.0 and 9.0 at 7.0 keeps 5.0.
        assertEquals(3.0, nearestHistory(points, 7.0)!!.values["id"])
        // Duplicate timestamp keeps first occurrence.
        assertEquals(1.0, nearestHistory(points, 3.2)!!.values["id"])
        assertEquals(4.0, nearestHistory(points, 12.0)!!.values["id"])
    }
}
