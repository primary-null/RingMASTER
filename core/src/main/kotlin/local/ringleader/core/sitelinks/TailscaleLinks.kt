package local.ringleader.core.sitelinks

import java.time.Instant
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import local.ringleader.core.*

internal fun JsonObject.field(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf {
    it.isNotBlank() && it.length <= 256 && it.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT }
}

internal fun JsonObject.flag(name: String): Boolean? = field(name)?.toBooleanStrictOrNull()

/** Keep the CLI search, timeout, output cap and parser. Also check raw booleans because the older VPN model defaults missing Online to false. */
class TailscaleLinks : SiteAdapter {
    override suspend fun read(): List<Report> = runInterruptible {
        var raw: JsonObject? = null
        val backend = LocalVpnBackend(run = { command, seconds ->
            runVpnCommand(command, seconds).also { raw = tailnetDocument(it) }
        })
        val status = backend.tailscaleStatus()
        listOf(if (status == null) Report("Peers", problem = Problem.NotInstalled) else tailnetReport(status, checkNotNull(raw)))
    }
}

internal fun tailnetDocument(json: String): JsonObject {
    rejectDuplicateKeys(json)
    return serverJson(json).jsonObject
}

internal fun tailnetReport(status: TailscaleStatus, root: JsonObject, now: Instant = Instant.now()): Report {
    if (!status.running) return Report("Peers", problem = if (status.backendState.isBlank()) Problem.Invalid else Problem.Stopped)
    val peers = root["Peer"] as? JsonObject ?: return Report("Peers", problem = Problem.Missing)
    val documents = peers.values.mapNotNull { it as? JsonObject }.associateBy { it.field("ID") }
    val routes = tailnetSubnetRoutes(status).filterNot { it.own }.groupBy { it.routerId }
    val links = status.peers.mapNotNull { p ->
        val doc = documents[p.id] ?: return@mapNotNull null
        val name = doc.field("HostName") ?: doc.field("DNSName") ?: doc.field("ID") ?: return@mapNotNull null
        val online = doc.flag("Online")
        val path = peerPath(p)
        val active = p.active == true && online == true
        val signal = when {
            p.expired -> Signal.KeyExpired
            online == null -> Signal.Missing
            !online -> Signal.PeerOffline
            p.active == false -> Signal.PeerOnlineIdle
            active && path != PeerPath.NotReported -> Signal.PeerActive
            else -> Signal.Missing
        }
        val via = when {
            online == null -> "State not reported"
            !online -> "Offline at control server"
            p.active == null -> "Activity not reported"
            path is PeerPath.Relayed && doc.field("Relay") == null -> "Relay region unknown"
            else -> peerPathLabel(path)
        }
        val networks = (subnetRoutes(p) + routes[p.id].orEmpty().map { it.cidr }).distinct().filter {
            it.length <= 50 && it.matches(Regex("[a-fA-F0-9.:]+/[0-9]{1,3}"))
        }
        val details = listOfNotNull(
            if (networks.isNotEmpty()) "Subnet router offers ${networks.joinToString()}. Local use is unconfirmed." else null,
            if (ownedBySomeoneElse(p, status.self)) "Shared peer" else null,
            if (p.exitNode) "Selected exit node" else null,
            if (status.userspace) TAILSCALE_USERSPACE_NOTE else null,
        )
        val role = if (networks.isNotEmpty()) " · subnet router" else if (p.exitNode) " · exit node" else ""
        Link(name, "This computer → $via$role", signal, p.lastHandshake?.takeIf { it <= now },
            detail = details.joinToString(" · ").ifEmpty { null })
    }
    if (links.size != peers.size || documents.size != peers.size) return Report("Peers", problem = Problem.Invalid)
    return Report("Peers", links, at = now)
}
