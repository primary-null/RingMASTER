package local.ringleader.core.linked

import java.time.Duration
import java.time.Instant
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.FleetHistory
import local.ringleader.core.FleetRemote
import local.ringleader.core.Guest
import local.ringleader.core.OpenSession
import local.ringleader.core.Overview
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PdmResources
import local.ringleader.core.RecordedMember
import local.ringleader.core.ResourceId
import local.ringleader.core.Sample
import local.ringleader.core.Series
import local.ringleader.core.WorkspaceState
import local.ringleader.core.appendCapped
import local.ringleader.core.clusterSample
import local.ringleader.core.pveNodeNameOrNull
import local.ringleader.core.sessionOpen

enum class LinkHealth { SignedIn, Lost, ViewOnly }

/** One open connection and what it shows now. */
data class SessionView(val id: Long, val state: WorkspaceState)

/**
 * One server of the linked fleet. [owner] is the connection whose readings are shown and whose guests are selected:
 * the direct one while it answers, Datacenter Manager's otherwise.
 */
data class LinkedServer(
    val remote: FleetRemote, val health: LinkHealth, val owner: SessionView, val guests: List<Guest>, val members: List<RecordedMember>,
    /** Every direct connection linked to this server. */
    val direct: List<Long> = emptyList(),
) {
    val scope: String get() = remote.scope
    /** The reading shown is not current. */
    val old: Boolean get() = owner.state.stale || health != LinkHealth.SignedIn && remote.stale
}

data class LinkedFleet(val pdm: SessionView, val servers: List<LinkedServer>, val overview: Overview, val history: FleetHistory) {
    /** Every connection that is part of this fleet. */
    val sessions: Set<Long> = servers.flatMap { it.direct }.toSet() + pdm.id
    private val byGuest: Map<ResourceId, LinkedServer> = servers.flatMap { s -> s.guests.map { it.resource to s } }.toMap()
    fun serverOf(resource: ResourceId): LinkedServer? = byGuest[resource]

    /** The row that now stands for a guest whose own row went away because its server was lost or came back. */
    fun successor(session: Long, guest: Guest): Guest? {
        if (guest.resource in byGuest) return null
        val server = servers.firstOrNull { if (session == pdm.id) it.scope == guest.scope else session in it.direct } ?: return null
        return server.guests.singleOrNull { it.kind == guest.kind && it.id == guest.id }
    }
}

/** What the open connections and the saved choice amount to for one Datacenter Manager. */
data class LinkSituation(
    val pdm: SessionView, val matches: List<ServerMatch>, val question: List<ServerMatch>,
    /** Only in Linked mode with at least one server signed in to. */
    val fleet: LinkedFleet? = null,
    /** Direct connections the rail leaves out: they are part of the linked fleet, or only the overview is wanted. */
    val covered: Set<Long> = emptySet(),
)

/** A connection counts as a server's own only while it is a direct one that has loaded. */
private fun directServer(view: SessionView): DirectServer? =
    view.takeIf { it.state.kind == DIRECT_PVE_KIND && sessionOpen(it.state) && it.state.overview != null }
        ?.let { DirectServer(it.id, it.state.address, it.state.watchIdentity?.pin) }

/** One missed reading is not a lost server: its last one is kept this long before Datacenter Manager's takes over. */
private val lostAfter = Duration.ofSeconds(12)

private fun answers(state: WorkspaceState, now: Instant): Boolean {
    if (!state.connected || state.overview == null || state.certificateHold) return false
    val read = state.updatedAt
    return !state.stale || read != null && Duration.between(read, now) < lostAfter
}

fun sessionViews(open: List<OpenSession>): List<SessionView> = open.map { SessionView(it.id, it.workspace.state.value) }

/** One entry per open Datacenter Manager. A server connection belongs to the first one that lists it. */
fun linkSituations(views: List<SessionView>, now: Instant = Instant.now(), choiceOf: (String) -> LinkChoice): List<LinkSituation> {
    val taken = mutableSetOf<Long>()
    val servers = views.mapNotNull(::directServer)
    return views.filter { it.state.kind == PDM_KIND && sessionOpen(it.state) && it.state.overview != null }.map { pdm ->
        val choice = choiceOf(pdm.state.address)
        val remotes = pdm.state.overview?.remotes.orEmpty()
        val matches = matchServers(remotes, servers.filter { it.session !in taken })
        val accepted = matches.filter(choice::accepts)
        val fleet = if (choice.mode == LinkMode.Linked && accepted.isNotEmpty()) linkedFleet(pdm, views, choice, accepted, now) else null
        val covered = when {
            fleet != null -> fleet.sessions - pdm.id
            choice.mode == LinkMode.Overview -> matches.map { it.server.session }.toSet()
            else -> emptySet()
        }
        taken += covered
        LinkSituation(pdm, matches, choice.question(matches), fleet, covered)
    }
}

private fun linkedFleet(
    pdm: SessionView, views: List<SessionView>, choice: LinkChoice, accepted: List<ServerMatch>, now: Instant,
): LinkedFleet {
    val base = checkNotNull(pdm.state.overview)
    val servers = base.remotes.filter { it.scope !in choice.separate }.map { remote ->
        val mine = accepted.filter { it.scope == remote.scope }.mapNotNull { match -> views.firstOrNull { it.id == match.server.session } }
        val working = mine.firstOrNull { answers(it.state, now) }
        if (working != null) {
            val own = checkNotNull(working.state.overview)
            LinkedServer(remote.copy(stale = false, error = null), LinkHealth.SignedIn, working, own.guests, own.members, mine.map { it.id })
        } else LinkedServer(remote, if (mine.isEmpty()) LinkHealth.ViewOnly else LinkHealth.Lost, pdm,
            base.guests.filter { it.scope == remote.scope }, remoteMembers(pdm.state.address, remote.resources), mine.map { it.id })
    }
    val guests = servers.flatMap { it.guests }
    val members = servers.flatMap { it.members }
    val series = servers.flatMap { s -> s.guests.mapNotNull { g -> s.owner.state.history.guests[g.resource]?.let { g.resource to it } } }.toMap()
    val overview = base.copy(nodes = members.size, guests = guests, remotes = servers.map { it.remote }, members = members, storage = emptyList())
    return LinkedFleet(pdm, servers, overview, FleetHistory(guests = series))
}

private fun remoteMembers(origin: String, resources: PdmResources): List<RecordedMember> = resources.nodes.mapNotNull { node ->
    val name = pveNodeNameOrNull(node.name) ?: return@mapNotNull null
    RecordedMember(origin, name, node.status, null, node.cpu, node.cores, node.memory?.toLong(), node.memoryTotal?.toLong(), null, null, node.uptime?.toLong())
}

/** The whole fleet's trend while the app runs. Each server is read on its own clock, so one sample is taken per [spacing]. */
class LinkedTrend(private val spacing: Duration = Duration.ofSeconds(5)) {
    var series = Series()
        private set

    fun record(fleet: LinkedFleet, at: Instant): Series {
        val last = series.samples.lastOrNull()
        if (last != null && Duration.between(last.at, at) < spacing) return series
        fun total(rate: (Sample) -> Double?) =
            fleet.history.guests.values.mapNotNull { it.samples.lastOrNull()?.let(rate) }.takeIf { it.isNotEmpty() }?.sum()
        series = series.appendCapped(clusterSample(fleet.overview.members, at).copy(netInRate = total { it.netInRate }, netOutRate = total { it.netOutRate }))
        return series
    }
}
