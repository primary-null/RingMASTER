package local.ringleader.core.sitelinks

import java.time.Instant
import kotlinx.serialization.json.*
import local.ringleader.core.rejectDuplicateKeys
import local.ringleader.core.serverJson

private const val ROUTE_FIELDS = "dst-address,routing-table,gateway,immediate-gw,distance,active,disabled,contribution,unreachable,filtered,blackhole"

internal enum class Table(val title: String, val query: String) {
    V4("IPv4 defaults", "routing/route?dst-address=0.0.0.0%2F0&.proplist=$ROUTE_FIELDS"),
    V6("IPv6 defaults", "routing/route?dst-address=%3A%3A%2F0&.proplist=$ROUTE_FIELDS"),
    Members("WAN list", "interface/list/member?list=WAN&.proplist=list,interface,disabled"),
    Ports("Interfaces", "interface?.proplist=name,running,disabled"),
    Peers("WireGuard", "interface/wireguard/peers?.proplist=name,interface,current-endpoint-address,allowed-address,last-handshake,disabled"),
    Probes("Netwatch", "tool/netwatch?.proplist=host,status,since,disabled,rtt-avg,loss-percent");
}

internal fun routerRows(body: String): List<JsonObject> {
    require(body.length <= 2 * 1024 * 1024)
    rejectDuplicateKeys("""{"rows":$body}""")
    val array = serverJson(body).jsonArray
    require(array.size <= 10_000)
    return array.map { it.jsonObject }
}

private val units = linkedMapOf("w" to 604800000.0, "d" to 86400000.0, "h" to 3600000.0,
    "m" to 60000.0, "s" to 1000.0, "ms" to 1.0, "us" to .001, "ns" to .000001)
private val part = Regex("""([0-9]{1,12}(?:\.[0-9]{1,9})?)(ms|us|ns|w|d|h|m|s)""")

/** RouterOS times can have several units, e.g. 3ms450us. Reject partial parses and ambiguous unitless RTTs. */
internal fun durationMs(value: String): Double? {
    if (value.length !in 2..64) return null
    var offset = 0
    var last = Double.POSITIVE_INFINITY
    var sum = 0.0
    while (offset < value.length) {
        val token = part.matchAt(value, offset) ?: return null
        val factor = units.getValue(token.groupValues[2])
        if (factor >= last) return null
        last = factor
        sum += token.groupValues[1].toDouble() * factor
        offset = token.range.last + 1
    }
    return sum.takeIf { it <= 315576000000.0 }
}

private fun JsonObject.disabledOr(signal: Signal): Signal = when (flag("disabled")) {
    true -> Signal.Disabled
    false -> signal
    null -> if ("disabled" in this) Signal.Missing else signal
}

private fun JsonObject.route(v6: Boolean): Link? {
    val destination = requireNotNull(field("dst-address"))
    if (destination != (if (v6) "::/0" else "0.0.0.0/0")) return null
    val family = if (v6) "IPv6" else "IPv4"
    val table = field("routing-table")
    val gateway = field("gateway")
    val immediate = field("immediate-gw")
    val distance = field("distance")?.toIntOrNull()?.takeIf { it in 0..255 }
    val state = field("contribution")
    val elected = when (state) {
        "active" -> true
        "filtered", "unreachable", "candidate", "best-candidate" -> false
        else -> null
    }
    val activeFlag = flag("active")
    val contradictory = "active" in this && (activeFlag == null || (elected != null && activeFlag != elected))
    val signal = disabledOr(when {
        contradictory -> Signal.Missing
        flag("blackhole") == true -> Signal.Discard
        flag("unreachable") == true || state == "unreachable" -> Signal.Unreachable
        flag("filtered") == true || state == "filtered" -> Signal.Filtered
        (activeFlag ?: elected) == true -> Signal.Selected
        state in listOf("candidate", "best-candidate") -> Signal.Candidate
        else -> Signal.Missing
    })
    val active = when (signal) {
        Signal.Selected -> true
        Signal.Missing -> if (!contradictory && activeFlag == false) false else null
        Signal.Discard -> activeFlag ?: elected
        else -> false
    }
    val path = when (signal) {
        Signal.Selected -> "Active"
        Signal.Candidate -> "Standby candidate"
        Signal.Unreachable -> "Unreachable"
        Signal.Filtered -> "Filtered"
        Signal.Disabled -> "Disabled"
        Signal.Discard -> if (active == true) "Active · discard" else "Discard"
        else -> if (active == false) "Inactive" else "Selection unknown"
    }
    val hop = if (signal == Signal.Discard) "Discard" else immediate ?: gateway
    val group = table?.let { "$family · $it" }
    return Link(hop ?: "Gateway not reported", "$path · ${group ?: "$family · table unknown"} · distance ${distance ?: "unknown"}",
        signal, route = Route(group, hop, active, distance),
        detail = gateway?.takeIf { it != hop }?.let { "Configured gateway $it" })
}

private fun JsonObject.probe(): Link {
    val state = disabledOr(when (field("status")) {
        "up" -> Signal.ProbeUp
        "down" -> Signal.ProbeDown
        else -> Signal.Missing
    })
    val delay = field("rtt-avg")?.let(::durationMs)
    val loss = field("loss-percent")?.removeSuffix("%")?.takeIf { it.matches(Regex("""[0-9]{1,3}(?:\.[0-9]+)?""")) }
        ?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
    val valid = state == Signal.ProbeDown || state == Signal.ProbeUp
    return Link(requireNotNull(field("host")), "Router → Netwatch target", state, delayMs = delay.takeIf { valid },
        lossPercent = loss.takeIf { valid }, detail = field("since")?.let { "Probe state since $it (router clock)" })
}

private fun JsonObject.wireGuard(now: Instant): Link {
    val age = field("last-handshake")?.let { raw ->
        durationMs(raw) ?: raw.toLongOrNull()?.takeIf { it in 0..315576000L }?.times(1000.0)
    }
    val iface = requireNotNull(field("interface"))
    val endpoint = field("current-endpoint-address")
    val name = field("name") ?: endpoint ?: field("allowed-address") ?: field(".id") ?: "Unnamed peer"
    return Link(name, "Router → $iface → ${endpoint ?: "endpoint unknown"}", disabledOr(Signal.Handshake),
        handshake = age?.let { now.minusMillis(it.toLong()) }, detail = field("allowed-address")?.let { "Allowed addresses $it" })
}

internal fun Table.parse(rows: List<JsonObject>, now: Instant, wan: Set<String> = emptySet()): Report {
    val links = rows.mapNotNull { row ->
        when (this) {
            Table.V4, Table.V6 -> row.route(this == Table.V6)
            Table.Members -> if (row.field("list") == "WAN" && row.flag("disabled") == false) {
                Link(requireNotNull(row.field("interface")), "WAN list member", Signal.Configuration, wan = true)
            } else null
            Table.Ports -> {
                val name = requireNotNull(row.field("name"))
                val signal = row.disabledOr(when (row.flag("running")) {
                    true -> Signal.Running
                    false -> Signal.Stopped
                    null -> Signal.Missing
                })
                Link(name, if (name in wan) "Router → WAN interface" else "Router interface", signal, wan = name in wan)
            }
            Table.Peers -> row.wireGuard(now)
            Table.Probes -> row.probe()
        }
    }
    return Report(title, links, at = now)
}
