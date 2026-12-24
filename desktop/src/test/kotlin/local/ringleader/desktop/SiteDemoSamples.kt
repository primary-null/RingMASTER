package local.ringleader.desktop

import androidx.compose.runtime.MutableState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import local.ringleader.core.*

/* Invented results for the demo's pages that would otherwise ask this computer or its network: a scan, a ping, a request log. */

@Suppress("UNCHECKED_CAST")
private fun <T> hiddenState(owner: Any, name: String) =
    owner.javaClass.getDeclaredField("$name\$delegate").apply { isAccessible = true }.get(owner) as MutableState<T>

/** A finished scan of an invented network. */
internal fun siteDemoScan(scope: CoroutineScope): ScanSession {
    val servers = listOf(Triple("pve-east", ScanKind.PVE, 21), Triple("pve-west", ScanKind.PVE, 22), Triple("pve-lab", ScanKind.PVE, 23),
        Triple("pdm", ScanKind.PDM, 40), Triple("backup", ScanKind.PBS, 90)).mapIndexed { n, (host, kind, octet) ->
        val port = when (kind) { ScanKind.PDM -> 8443; ScanKind.PBS -> 8007; else -> 8006 }
        ScanHit("192.0.2.$octet", port, true, kind, "Proxmox 9.2", ("3$n:7F:0C:91:" + "5E:C1:".repeat(14)).take(95),
            "CN=$host.example.test,O=Proxmox Virtual Environment,OU=PVE Cluster Node", n == 0)
    }
    val others = listOf(Triple("Router", ScanKind.WEB, 1), Triple("Pi-hole", ScanKind.PIHOLE, 53), Triple("Home Assistant", ScanKind.HOME_ASSISTANT, 123),
        Triple("AdGuard Home", ScanKind.ADGUARD, 153), Triple("Printer", ScanKind.WEB, 201)).mapIndexed { n, (title, kind, octet) ->
        ScanHit("192.0.2.$octet", if (n % 2 == 0) 80 else 443, n % 2 == 1, kind, title)
    }
    val plan = NetworkPlan(listOf(ScanNetwork(ScanInterface("Ethernet", "192.0.2.2", 24), "192.0.2.0/24", null, (1..254).map { "192.0.2.$it" })))
    val session = quietSession(scope)
    hiddenState<NetworkProgress?>(session, "progress").value = NetworkProgress(plan, 254, hits = servers + others, finished = true)
    hiddenState<Long>(session, "durationSeconds").value = 6
    return session
}

/** The Tools page after a ping of an invented host. */
internal fun siteDemoPing(scope: CoroutineScope) = ToolsSession(scope).also { tools ->
    val ping = tools.plugins.first { it.id == "ping" }
    val host = "192.0.2.21"
    val replies = listOf(3, 2, 2, 4, 3, 2, 7, 3, 2, 3, 5, 2, 9, 4, 3)
    tools.draft(ping).apply { put("host", host); put("count", "${replies.size}") }
    tools.lines += "Pinging $host with 32 bytes of data:"
    replies.forEachIndexed { n, ms ->
        tools.lines += "Reply from $host: bytes=32 time=${ms}ms TTL=64"
        tools.samples += ToolChartSample("latency", n + 1.0, ms.toDouble(), "ms")
    }
    val average = "%.1f".format(java.util.Locale.ROOT, replies.average())
    val summary = "${replies.size} sent, ${replies.size} received, 0% loss, min ${replies.min()} ms, avg $average ms, max ${replies.max()} ms"
    tools.lines += listOf("", "Ping statistics for $host:", "    Packets: Sent = ${replies.size}, Received = ${replies.size}, Lost = 0 (0% loss),", summary)
    tools.status = summary
}

/** Fails when a screen asked a server for something: every call in the log must be one [siteDemoTrace] made up. */
internal fun checkNothingAsked() {
    val asked = Trace.snapshot().filter { it.source in setOf(TraceSource.PveApi, TraceSource.PdmApi) && it.detail["demo"] != "true" }
    check(asked.isEmpty()) { "The demo asked a server: ${asked.take(3).map { it.summary }}" }
}

/** A minute of invented requests, so Under the Hood has something to show. */
internal suspend fun siteDemoTrace() {
    checkNothingAsked()
    Trace.clear()
    val paths = listOf("cluster/resources", "cluster/tasks", "nodes/demo-node-a/status", "nodes/demo-node-b/qemu/125/status/current",
        "nodes/demo-node-a/qemu/120/rrddata", "nodes/demo-node-c/storage")
    repeat(36) { i ->
        val path = paths[i % paths.size]
        val span = Trace.begin(TraceSource.PveApi, "GET /$path", mapOf("demo" to "true", "url" to "$SAMPLE_ADDRESS/api2/json/$path"))
        delay(listOf(6L, 14L, 9L, 31L, 22L, 18L)[i % 6])
        span.end(status = 200, bytesIn = listOf(18_432L, 2_210L, 1_604L, 905L, 7_340L, 3_118L)[i % 6])
        if (i % 4 == 0) Trace.emit(TraceSource.Task, "poll", "Task polling · running", mapOf("demo" to "true"))
    }
}
