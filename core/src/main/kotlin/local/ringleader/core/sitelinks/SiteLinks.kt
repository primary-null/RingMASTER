package local.ringleader.core.sitelinks

import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import local.ringleader.core.integrations.PollRules

enum class Source(val title: String) { Tailnet("Tailscale"), Router("MikroTik"), Sdn("Proxmox VE") }
enum class Health { Good, Poor, Down, Unknown, Stale, OnlineIdle }
enum class Signal {
    PeerActive, PeerOffline, PeerOnlineIdle, KeyExpired, Idle, Running, Stopped, Disabled, ProbeUp, ProbeDown,
    SessionActive, SessionDown, Handshake, Configuration, Selected, Candidate, Unreachable, Filtered, Discard, Missing
}
enum class Problem(val message: String) {
    Missing("No reading available"), Refused("Permission refused"), Login("Sign-in refused. Check the account before reconnecting."),
    Unsupported("Not supported by this version"), Certificate("Certificate refused. Verify it before reconnecting."),
    Invalid("Could not read the reply"), Unavailable("No response"), Stopped("Tailscale is not running"),
    NotInstalled("Tailscale was not found"), NoNodes("No nodes visible for this fabric"),
    Vault("Password safe unavailable. Password kept in memory only.")
}

data class Route(val group: String?, val nextHop: String?, val active: Boolean?, val distance: Int?)
data class Link(
    val name: String,
    val path: String,
    val signal: Signal,
    val handshake: Instant? = null,
    val delayMs: Double? = null,
    val lossPercent: Double? = null,
    val route: Route? = null,
    val detail: String? = null,
    val wan: Boolean = false,
)
data class Assessment(val state: Health, val reason: String)

/** Assess only the reported scope. Election, configuration, an idle tunnel and an old handshake do not establish reachability. */
fun health(link: Link, sampled: Instant, now: Instant, failed: Boolean = false): Assessment {
    fun unknown(why: String) = Assessment(Health.Unknown, why)
    fun good(why: String) = Assessment(Health.Good, why)
    fun down(why: String) = Assessment(Health.Down, why)
    if (failed || Duration.between(sampled, now).seconds >= 60) return Assessment(Health.Stale, "No fresh reading. Showing the last report.")
    if (sampled > now) return unknown("The computer clock changed.")
    return when (link.signal) {
        Signal.ProbeDown -> down("The router’s probe failed for this target.")
        Signal.ProbeUp -> when {
            (link.lossPercent ?: -1.0) >= 5 -> Assessment(Health.Poor, "The router reports at least 5% packet loss.")
            (link.delayMs ?: -1.0) >= 200 -> Assessment(Health.Poor, "The router reports a round trip of at least 200 ms.")
            else -> good("The router’s probe passed for this target.")
        }
        Signal.Running -> good("The interface is running. Internet access is untested.")
        Signal.Stopped -> down("The interface is down.")
        Signal.Disabled -> unknown("Disabled on the router.")
        Signal.PeerActive -> good("Recent traffic with this computer.")
        Signal.PeerOffline -> unknown("Offline at Tailscale’s control server. The data path is unconfirmed.")
        Signal.PeerOnlineIdle -> Assessment(Health.OnlineIdle, "Online at Tailscale’s control server. No active path to this computer is confirmed.")
        Signal.KeyExpired -> down("The Tailscale key expired.")
        Signal.Idle -> unknown("Idle. No current path confirmed.")
        Signal.SessionActive -> good("Proxmox reports an active WireGuard session.")
        Signal.SessionDown -> down("Proxmox reports the WireGuard peer down.")
        Signal.Handshake -> {
            val age = link.handshake?.let { Duration.between(it, now).seconds }
            if (age != null && age in 0..180) good("A WireGuard handshake succeeded within three minutes.")
            else unknown("No recent handshake. An idle peer may still be reachable.")
        }
        Signal.Selected -> unknown("The router selected this route. Internet access is untested.")
        Signal.Candidate -> unknown("Standby candidate. Reachability is untested.")
        Signal.Filtered -> unknown("Excluded by routing policy.")
        Signal.Discard -> unknown("This route discards packets.")
        Signal.Unreachable -> down("The router reports the next hop unreachable.")
        Signal.Configuration -> unknown("Configuration only. No live state reported.")
        Signal.Missing -> unknown("State not reported.")
    }
}

data class Report(
    val topic: String,
    val links: List<Link> = emptyList(),
    val problem: Problem? = null,
    val at: Instant = Instant.now(),
) {
    override fun toString() = "Report($topic, ${links.size}, $problem)"
}

/** One source can return a mix of successful and refused tables. */
fun interface SiteAdapter {
    suspend fun read(): List<Report>
}

data class Election(val group: String, val paths: Set<String>, val observed: Instant, val previous: Set<String>? = null)
data class Snapshot(val reports: List<Report> = emptyList(), val elections: Map<String, Election> = emptyMap())

/** Compare complete active sets per address family and table. A reordered ECMP reply is not a switch. */
internal fun Snapshot.accept(batch: List<Report>): Snapshot {
    val last = reports.associateBy { it.topic }
    val changes = elections.toMutableMap()
    val next = batch.map { report ->
        val prior = last[report.topic]
        if (report.problem != null && prior != null && prior.links.isNotEmpty()) return@map prior.copy(problem = report.problem)
        val routes = report.links.mapNotNull { it.route }
        if (report.problem == null && routes.all { it.group != null }) {
            val prefix = when (report.topic) {
                Table.V4.title -> "IPv4 · "
                Table.V6.title -> "IPv6 · "
                else -> null
            }
            if (prefix != null) {
                for ((group, before) in elections) {
                    if (group.startsWith(prefix) && before.paths.isNotEmpty() && routes.none { it.group == group }) {
                        changes[group] = Election(group, emptySet(), report.at, before.paths)
                    }
                }
            }
            for ((group, entries) in routes.groupBy { it.group!! }) {
                if (entries.any { it.active == null || (it.active == true && it.nextHop == null) }) continue
                val paths = entries.filter { it.active == true }.mapNotNull { it.nextHop }.toSet()
                val before = changes[group]
                if (before?.paths != paths) changes[group] = Election(group, paths, report.at, before?.paths)
            }
        }
        report
    }
    return Snapshot(next, changes)
}

/** The visible page owns this coroutine. Keep history while hidden, but never keep a background polling job. */
class LinkMonitor(private val adapter: SiteAdapter) {
    private val readings = MutableStateFlow(Snapshot())
    val state = readings.asStateFlow()

    suspend fun watch() {
        var interval = 15L
        while (currentCoroutineContext().isActive) {
            val old = readings.value
            val batch = try {
                withContext(Dispatchers.IO) { adapter.read() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                old.reports.map { Report(it.topic, problem = Problem.Unavailable) }
                    .ifEmpty { listOf(Report("Status", problem = Problem.Unavailable)) }
            }
            currentCoroutineContext().ensureActive()
            readings.value = old.accept(batch)
            if (batch.any { it.problem == Problem.Login || it.problem == Problem.Certificate }) return
            val failed = batch.any { it.problem in setOf(Problem.Invalid, Problem.Unavailable, Problem.NotInstalled, Problem.Stopped) } ||
                batch.all { it.problem != null }
            interval = if (failed) minOf(interval * 2, PollRules.MAX_BACKOFF.seconds) else 15
            delay(interval * 1000)
        }
    }
}
