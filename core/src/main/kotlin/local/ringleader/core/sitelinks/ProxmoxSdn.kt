package local.ringleader.core.sitelinks

import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.ringleader.core.*

private const val SDN = "/api2/json/cluster/sdn"
private const val MISSING = "SDN endpoint missing"
private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}")

/** Only a direct session and its inventory supply node names. Never request the live node list or a PDM proxy. */
class ProxmoxSdn internal constructor(
    private val nodes: List<String>,
    private val get: (String) -> String,
) : SiteAdapter {
    constructor(connection: Connection, nodes: List<String>, current: () -> Boolean) : this(nodes, { path ->
        check(current() && connection.kind == DIRECT_PVE_KIND)
        ProxmoxTransport(5000, 8000).direct(connection, path, missing = MISSING)
    }) {
        require(connection.kind == DIRECT_PVE_KIND)
    }

    override suspend fun read(): List<Report> = runInterruptible { sample() }

    private fun sample(): List<Report> {
        val reports = mutableListOf<Report>()
        var stop: Problem? = null

        fun request(topic: String, path: String, parse: (String) -> List<Link>): List<Link> {
            if (Thread.interrupted()) throw CancellationException("Stopped")
            var failure = stop
            val body = if (failure != null) null else try { get(path) }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                failure = when {
                    error is GuestPermissionException -> Problem.Refused
                    error is SessionExpiredException -> Problem.Login
                    error.message == MISSING -> Problem.Missing
                    networkFailure(error)?.certificate == true -> Problem.Certificate
                    else -> Problem.Unavailable
                }
                if (failure == Problem.Certificate || failure == Problem.Login) stop = failure
                null
            }
            val links = if (body == null) emptyList() else try {
                rejectDuplicateKeys(body)
                parse(body)
            } catch (error: Exception) {
                failure = Problem.Invalid
                emptyList()
            }
            reports.add(Report(topic, links, failure))
            return links
        }

        var version: Pair<Int, Int>? = null
        request("Version", PVE_VERSION_PATH) { body ->
            val release = requireNotNull(parsePveRelease(body))
            version = release.substringBefore('.').toInt() to release.substringAfter('.').toInt()
            emptyList()
        }
        if (version != null) reports.clear()
        fun list(topic: String, path: String, row: (JsonObject) -> Link) = request(topic, path) { body ->
            val items = serverJson(body).jsonObject.getValue("data").jsonArray
            require(items.size <= 10000)
            items.map { row(it.jsonObject) }
        }
        list("Zones", "$SDN/zones?running=1") {
            Link(requireNotNull(it.field("zone")), "Zone · ${it.field("type") ?: "type unknown"}", Signal.Configuration)
        }
        list("VNets", "$SDN/vnets?running=1") {
            Link(requireNotNull(it.field("vnet")), "VNet · ${it.field("zone") ?: "zone unknown"}", Signal.Configuration)
        }
        val major = version?.first
        val legacy = major != null && major < 9
        val fabrics = if (legacy) {
            reports.add(Report("Fabrics", problem = Problem.Unsupported))
            emptyList()
        } else list("Fabrics", "$SDN/fabrics/fabric?running=1") {
            val id = requireNotNull(it.field("id")).also { name -> require(segment.matches(name)) }
            val protocol = requireNotNull(it.field("protocol"))
            Link(id, "Fabric · $protocol", Signal.Configuration, detail = protocol)
        }
        val wireGuard = fabrics.filter { it.detail == "wireguard" }
        if (legacy || (major == 9 && requireNotNull(version).second < 3)) {
            reports.add(Report("WireGuard status", problem = Problem.Unsupported))
        } else if (wireGuard.isNotEmpty()) {
            val visible = nodes.distinct().filter(segment::matches)
            if (visible.isEmpty()) reports.add(Report("WireGuard status", problem = Problem.NoNodes))
            var remaining = 64
            for (fabric in wireGuard) for (node in visible) {
                if (--remaining < 0) return reports + Report("More than 64 node and fabric pairs", problem = Problem.Missing)
                val path = "/api2/json/nodes/$node/sdn/fabrics/${fabric.name}"
                val via = "$node → ${fabric.name}"
                list("$via · interfaces", "$path/interfaces") { row ->
                    val state = row.field("state")
                    val signal = when (state) {
                        "up" -> Signal.Running
                        "down" -> Signal.Stopped
                        else -> Signal.Missing
                    }
                    Link(requireNotNull(row.field("name")), "$via · ${state ?: "state unknown"}", signal)
                }
                list("$via · peers", "$path/neighbors") { row ->
                    val signal = when (row.field("status")) {
                        "active" -> Signal.SessionActive
                        "idle" -> Signal.Idle
                        "down" -> Signal.SessionDown
                        else -> Signal.Missing
                    }
                    val handshake = row.field("latest-handshake")?.toLongOrNull()
                        ?.takeIf { it in 1..Instant.now().epochSecond }?.let(Instant::ofEpochSecond)
                    val name = row.field("name") ?: row.field("neighbor") ?: "Unnamed peer"
                    Link(name, "$via → ${row.field("interface") ?: "interface unknown"}", signal, handshake, detail = row.field("neighbor"))
                }
            }
        }
        return reports
    }
}
