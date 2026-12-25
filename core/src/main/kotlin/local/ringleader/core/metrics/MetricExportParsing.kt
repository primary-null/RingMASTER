package local.ringleader.core.metrics

import local.ringleader.core.Guest
import local.ringleader.core.pveNodeNameOrNull
import local.ringleader.core.requireJsonDepth

/**
 * Parses `GET /api2/json/cluster/metrics/export` into typed gauges and counters stamped with the server's timestamps.
 *
 * Format verified from Proxmox `pve-manager` (`git.proxmox.com`):
 * - `PVE/API2/Cluster/MetricServer.pm` (`export`): returns `{ data => [ { id, metric, timestamp, type, value }, ... ] }`,
 *   which the API envelope wraps as `{"data":{"data":[...]}}`; a single-wrapped `{"data":[...]}` is also accepted.
 * - `PVE/PullMetric.pm` (`get_node_metrics`, `get_qemu_metrics`, `get_lxc_metrics`, `get_storage_metrics`) and
 *   `PVE/Service/pvestatd.pm`: ids are `node/<name>`, `qemu/<vmid>`, `lxc/<vmid>`, `storage/<node>/<sid>`; `type` is
 *   `gauge`, `counter`, or `derive`; counters (`net_in`, `net_out`, `disk_read`, `disk_write`) appear before `uptime`
 *   and `cpu_max` in each generation.
 *
 * Uses a single-pass streaming JSON scanner over [body] plus O(1) lookup tables so a 15 MB reply (~160,000 rows) parses
 * in linear time without building a JSON DOM tree.
 */
fun parseMetricsExport(body: String, remoteKey: String, guests: List<Guest>): MetricBatch {
    requireJsonDepth(body)
    val guestIndex = HashMap<Pair<String, Int>, Guest>(guests.size * 2 + 1)
    for (guest in guests) {
        if (guest.remote == remoteKey && guest.scope.isEmpty()) {
            guestIndex[guest.kind to guest.id] = guest
        }
    }

    val targetCache = HashMap<String, ResolvedTarget?>()
    val gauges = ArrayList<GaugeReading>()
    val pendingCounters = ArrayList<PendingExportCounter>()
    val pendingGuestCpu = ArrayList<PendingGuestCpu>()
    val uptimes = HashMap<TargetTime, Double>()
    val guestCpuMax = HashMap<TargetTime, Double>()

    fun resolveTarget(id: String): ResolvedTarget? {
        if (targetCache.containsKey(id)) return targetCache[id]
        val resolved = parseExportTarget(id, guestIndex)
        targetCache[id] = resolved
        return resolved
    }

    val scanner = ExportJsonScanner(body)
    scanner.forEachRow { id, metric, timestamp, type, value ->
        if (id == null || metric == null || timestamp == null || type == null || value == null) return@forEachRow
        if (!timestamp.isFinite() || timestamp < 0.0 || !value.isFinite() || value < 0.0) return@forEachRow
        val resolved = resolveTarget(id) ?: return@forEachRow
        val target = resolved.target
        when (type) {
            "gauge" -> when (metric) {
                "uptime" -> uptimes[TargetTime(target, timestamp)] = value
                "cpu_max" -> if (resolved.guest != null && value > 0.0) {
                    guestCpuMax[TargetTime(target, timestamp)] = value
                }
                else -> {
                    val mapped = mapExportGauge(resolved, metric, value)
                    if (mapped != null) {
                        gauges += GaugeReading(MetricKey(target, mapped), timestamp, value)
                        if (mapped == Metric.Cpu && resolved.guest != null) {
                            pendingGuestCpu += PendingGuestCpu(target, resolved.guest, timestamp, value)
                        }
                    }
                }
            }
            "counter", "derive" -> {
                val counter = mapExportCounter(resolved, metric)
                if (counter != null) {
                    pendingCounters += PendingExportCounter(target, resolved.node, counter, timestamp, value)
                }
            }
        }
    }

    for (item in pendingGuestCpu) {
        val cores = guestCpuMax[TargetTime(item.target, item.time)]
            ?: item.guest.metrics?.maxCpu?.takeIf { it.isFinite() && it > 0.0 }
        if (cores != null && cores > 0.0) {
            gauges += GaugeReading(MetricKey(item.target, Metric.CpuCores), item.time, item.cpu * cores)
        }
    }

    val counters = ArrayList<CounterReading>(pendingCounters.size)
    for (item in pendingCounters) {
        val uptime = uptimes[TargetTime(item.target, item.time)]
        val life = CounterLife(
            node = item.node,
            pid = null,
            startTime = uptime?.let { item.time - it },
            uptime = uptime,
        )
        counters += CounterReading(item.target, item.counter, null, item.time, item.value, life)
    }

    return MetricBatch(gauges, counters)
}

private data class ResolvedTarget(
    val target: MetricTarget,
    val node: String?,
    val guest: Guest?,
)

private data class TargetTime(val target: MetricTarget, val time: Double)

private data class PendingExportCounter(
    val target: MetricTarget,
    val node: String?,
    val counter: MetricCounter,
    val time: Double,
    val value: Double,
)

private data class PendingGuestCpu(
    val target: MetricTarget,
    val guest: Guest,
    val time: Double,
    val cpu: Double,
)

private fun parseExportTarget(id: String, guests: Map<Pair<String, Int>, Guest>): ResolvedTarget? {
    val slash = id.indexOf('/')
    if (slash <= 0 || slash == id.lastIndex) return null
    val rest = id.substring(slash + 1)
    return when (id.substring(0, slash)) {
        "node" -> {
            val name = pveNodeNameOrNull(rest) ?: return null
            ResolvedTarget(MetricTarget.Node(name), node = name, guest = null)
        }
        "qemu" -> {
            val vmid = rest.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val guest = guests["VM" to vmid] ?: return null
            ResolvedTarget(MetricTarget.Guest(guest.resource), node = guest.node, guest = guest)
        }
        "lxc" -> {
            val vmid = rest.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val guest = guests["Container" to vmid] ?: return null
            ResolvedTarget(MetricTarget.Guest(guest.resource), node = guest.node, guest = guest)
        }
        "storage" -> {
            val second = rest.indexOf('/')
            if (second <= 0 || second == rest.lastIndex) return null
            val node = pveNodeNameOrNull(rest.substring(0, second)) ?: return null
            val storage = rest.substring(second + 1)
            if (instanceName(storage) == null || '/' in storage) return null
            ResolvedTarget(MetricTarget.Storage(node, storage), node = node, guest = null)
        }
        else -> null
    }
}

private fun mapExportGauge(resolved: ResolvedTarget, metric: String, value: Double): Metric? = when (resolved.target) {
    is MetricTarget.Node -> when (metric) {
        "cpu_current" -> Metric.Cpu
        "cpu_iowait" -> Metric.CpuWait
        "cpu_avg1" -> Metric.Load1
        "cpu_avg5" -> Metric.Load5
        "cpu_avg15" -> Metric.Load15
        "mem_used" -> Metric.MemoryUsed
        "mem_total" -> if (value > 0.0) Metric.MemoryTotal else null
        "mem_available" -> Metric.MemoryAvailable
        "arc_size", "arcsize" -> Metric.ZfsCache
        "swap_used" -> Metric.SwapUsed
        "swap_total" -> Metric.SwapTotal
        "disk_used" -> Metric.DiskUsed
        "disk_total" -> if (value > 0.0) Metric.DiskTotal else null
        else -> null
    }
    is MetricTarget.Guest -> when (metric) {
        "cpu_current" -> Metric.Cpu
        "mem_used" -> Metric.MemoryUsed
        "mem_total" -> if (value > 0.0) Metric.MemoryTotal else null
        "mem_host" -> Metric.MemoryHost
        "disk_used" -> if (resolved.guest?.kind == "VM" && value == 0.0) null else Metric.DiskUsed
        "disk_total" -> if (value > 0.0) Metric.DiskTotal else null
        else -> null
    }
    is MetricTarget.Storage -> when (metric) {
        "disk_used" -> Metric.DiskUsed
        "disk_total" -> if (value > 0.0) Metric.DiskTotal else null
        else -> null
    }
    else -> null
}

private fun mapExportCounter(resolved: ResolvedTarget, metric: String): MetricCounter? = when (resolved.target) {
    is MetricTarget.Node -> when (metric) {
        "net_in" -> MetricCounter.NetIn
        "net_out" -> MetricCounter.NetOut
        else -> null
    }
    is MetricTarget.Guest -> when (metric) {
        "net_in" -> MetricCounter.NetIn
        "net_out" -> MetricCounter.NetOut
        "disk_read" -> MetricCounter.DiskRead
        "disk_write" -> MetricCounter.DiskWrite
        else -> null
    }
    else -> null
}

/** Lightweight streaming scanner for the export envelope, avoiding DOM allocation on large replies. */
private class ExportJsonScanner(private val src: String) {
    private val len = src.length
    private var pos = 0

    fun forEachRow(emit: (id: String?, metric: String?, timestamp: Double?, type: String?, value: Double?) -> Unit) {
        skipWs()
        expect('{')
        var foundData = false
        skipWs()
        if (peek() != '}') {
            while (true) {
                val key = readString()
                skipWs(); expect(':'); skipWs()
                if (key == "data") {
                    foundData = readDataField(emit)
                } else {
                    skipValue()
                }
                skipWs()
                when (peek()) {
                    ',' -> { pos++; skipWs() }
                    '}' -> break
                    else -> fail("Malformed metrics export.")
                }
            }
        }
        expect('}')
        if (!foundData) fail("The server returned no metrics export.")
    }

    private fun readDataField(
        emit: (id: String?, metric: String?, timestamp: Double?, type: String?, value: Double?) -> Unit,
    ): Boolean = when (peek()) {
        '[' -> { readRowArray(emit); true }
        '{' -> {
            pos++; skipWs()
            var foundInner = false
            if (peek() != '}') {
                while (true) {
                    val key = readString()
                    skipWs(); expect(':'); skipWs()
                    if (key == "data" && peek() == '[') {
                        readRowArray(emit)
                        foundInner = true
                    } else {
                        skipValue()
                    }
                    skipWs()
                    when (peek()) {
                        ',' -> { pos++; skipWs() }
                        '}' -> break
                        else -> fail("Malformed metrics export.")
                    }
                }
            }
            expect('}')
            foundInner
        }
        else -> { skipValue(); false }
    }

    private fun readRowArray(
        emit: (id: String?, metric: String?, timestamp: Double?, type: String?, value: Double?) -> Unit,
    ) {
        expect('[')
        skipWs()
        if (peek() == ']') { pos++; return }
        while (true) {
            if (peek() == '{') readRow(emit) else skipValue()
            skipWs()
            when (peek()) {
                ',' -> { pos++; skipWs() }
                ']' -> { pos++; return }
                else -> fail("Malformed metrics export.")
            }
        }
    }

    private fun readRow(
        emit: (id: String?, metric: String?, timestamp: Double?, type: String?, value: Double?) -> Unit,
    ) {
        expect('{')
        skipWs()
        var id: String? = null
        var metric: String? = null
        var timestamp: Double? = null
        var type: String? = null
        var value: Double? = null
        if (peek() != '}') {
            while (true) {
                val key = readString()
                skipWs(); expect(':'); skipWs()
                when (key) {
                    "id" -> id = readOptionalString()
                    "metric" -> metric = readOptionalString()
                    "timestamp" -> timestamp = readOptionalNumber()
                    "type" -> type = readOptionalString()
                    "value" -> value = readOptionalNumber()
                    else -> skipValue()
                }
                skipWs()
                when (peek()) {
                    ',' -> { pos++; skipWs() }
                    '}' -> break
                    else -> fail("Malformed metrics export.")
                }
            }
        }
        expect('}')
        emit(id, metric, timestamp, type, value)
    }

    private fun readOptionalString(): String? = when (peek()) {
        '"' -> readString()
        else -> { skipValue(); null }
    }

    private fun readOptionalNumber(): Double? = when (val c = peek()) {
        '"' -> readString().trim().toDoubleOrNull()
        '-', in '0'..'9' -> readNumber()
        else -> { skipValue(); null }
    }

    private fun readNumber(): Double? {
        val start = pos
        if (pos < len && src[pos] == '-') pos++
        val digitsStart = pos
        while (pos < len && src[pos] in '0'..'9') pos++
        if (pos == digitsStart) fail("Invalid number in metrics export.")
        if (pos < len && src[pos] == '.') {
            pos++
            val fracStart = pos
            while (pos < len && src[pos] in '0'..'9') pos++
            if (pos == fracStart) fail("Invalid number in metrics export.")
        }
        if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
            pos++
            if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
            val expStart = pos
            while (pos < len && src[pos] in '0'..'9') pos++
            if (pos == expStart) fail("Invalid number in metrics export.")
        }
        return src.substring(start, pos).toDoubleOrNull()
    }

    private fun readString(): String {
        expect('"')
        val start = pos
        while (pos < len) {
            val c = src[pos]
            if (c == '"') {
                val text = src.substring(start, pos)
                pos++
                return text
            }
            if (c == '\\') return readEscapedString(start)
            pos++
        }
        fail("Unterminated string in metrics export.")
    }

    private fun readEscapedString(start: Int): String {
        val out = StringBuilder(pos - start + 16)
        out.append(src, start, pos)
        while (pos < len) {
            val c = src[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= len) fail("Unterminated escape in metrics export.")
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > len) fail("Truncated unicode escape in metrics export.")
                            val code = src.substring(pos, pos + 4).toIntOrNull(16)
                                ?: fail("Invalid unicode escape in metrics export.")
                            out.append(code.toChar())
                            pos += 4
                        }
                        else -> fail("Invalid escape in metrics export.")
                    }
                }
                else -> out.append(c)
            }
        }
        fail("Unterminated string in metrics export.")
    }

    private fun skipValue() {
        skipWs()
        when (peek()) {
            '"' -> skipString()
            '{' -> {
                pos++; skipWs()
                if (peek() != '}') {
                    while (true) {
                        skipString(); skipWs(); expect(':'); skipWs(); skipValue(); skipWs()
                        when (peek()) {
                            ',' -> { pos++; skipWs() }
                            '}' -> break
                            else -> fail("Malformed object in metrics export.")
                        }
                    }
                }
                expect('}')
            }
            '[' -> {
                pos++; skipWs()
                if (peek() != ']') {
                    while (true) {
                        skipValue(); skipWs()
                        when (peek()) {
                            ',' -> { pos++; skipWs() }
                            ']' -> break
                            else -> fail("Malformed array in metrics export.")
                        }
                    }
                }
                expect(']')
            }
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            '-', in '0'..'9' -> readNumber()
            else -> fail("Unexpected token in metrics export.")
        }
    }

    private fun skipString() {
        expect('"')
        while (pos < len) {
            when (src[pos++]) {
                '"' -> return
                '\\' -> if (pos < len) pos++ else fail("Unterminated escape in metrics export.")
            }
        }
        fail("Unterminated string in metrics export.")
    }

    private fun expectLiteral(literal: String) {
        if (!src.regionMatches(pos, literal, 0, literal.length)) fail("Unexpected token in metrics export.")
        pos += literal.length
    }

    private fun skipWs() {
        while (pos < len) {
            when (src[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    private fun peek(): Char = if (pos < len) src[pos] else '\u0000'

    private fun expect(ch: Char) {
        if (pos >= len || src[pos] != ch) fail("Malformed metrics export.")
        pos++
    }

    private fun fail(message: String): Nothing = throw IllegalStateException(message)
}
