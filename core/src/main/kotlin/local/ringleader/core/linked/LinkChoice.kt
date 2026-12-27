package local.ringleader.core.linked

import local.ringleader.core.FleetRemote

/** How a Datacenter Manager connection is used together with direct server connections. */
enum class LinkMode(val label: String, val help: String) {
    Separate("Separate", "Two unrelated connections."),
    Linked("Linked", "One fleet. Full use where you're signed in, view-only elsewhere."),
    Overview("Overview only", "Everything is view-only, even where you have a server sign-in."),
}

/** An open direct connection. [pin] is the certificate it is tied to, or null for normal TLS. */
data class DirectServer(val session: Long, val origin: String, val pin: String?)

enum class LinkProof(val label: String) {
    Certificate("certificate match"),
    Both("address and certificate match"),
    /** Not enough to link by itself: the person confirms it once. */
    Address("same address, certificate not compared"),
}

data class ServerMatch(val scope: String, val server: DirectServer, val proof: LinkProof)

/**
 * Which open connection is which server of Datacenter Manager. A certificate decides; an address alone is only a
 * question. Two different certificates at one address never match. Guest numbers play no part.
 */
fun matchServers(remotes: List<FleetRemote>, servers: List<DirectServer>): List<ServerMatch> = servers.mapNotNull { server ->
    val found = remotes.filter { it.product == "pve" }.mapNotNull { remote ->
        val proofs = remote.endpoints.mapNotNull { proof(it, server) }
        proofs.minByOrNull { proofOrder.indexOf(it) }?.let { ServerMatch(remote.scope, server, it) }
    }
    // One certificate on several servers says little: only a matching address can then tell them apart.
    found.singleOrNull() ?: found.singleOrNull { it.proof == LinkProof.Both }
}

private val proofOrder = listOf(LinkProof.Both, LinkProof.Certificate, LinkProof.Address)

private fun proof(endpoint: RemoteEndpoint, server: DirectServer): LinkProof? {
    val address = sameServerAddress(endpoint.origin, server.origin)
    return when {
        endpoint.pin != null && server.pin != null -> if (endpoint.pin != server.pin) null else if (address) LinkProof.Both else LinkProof.Certificate
        address -> LinkProof.Address
        else -> null
    }
}

/**
 * What was chosen for one Datacenter Manager. [mode] is null until the question is answered. [separate] are servers
 * kept out of the linked fleet, [asked] the ones the question has named, and [confirmed] the addresses accepted for a
 * server whose certificate could not be compared.
 */
data class LinkChoice(
    val mode: LinkMode? = null, val separate: Set<String> = emptySet(),
    val asked: Set<String> = emptySet(), val confirmed: Map<String, Set<String>> = emptyMap(),
) {
    fun accepts(match: ServerMatch) = match.scope !in separate &&
        (match.proof != LinkProof.Address || match.server.origin in confirmed[match.scope].orEmpty())

    /** The matches the person has not been asked about yet; empty when there is nothing to ask. */
    fun question(matches: List<ServerMatch>): List<ServerMatch> = when (mode) {
        null -> matches
        LinkMode.Separate -> matches.filter { it.scope !in asked }
        LinkMode.Linked -> matches.filter { it.scope !in separate && !accepts(it) }
        LinkMode.Overview -> emptyList()
    }

    fun link(matches: List<ServerMatch>) = copy(mode = LinkMode.Linked, separate = separate - scopes(matches), asked = asked + scopes(matches),
        confirmed = matches.fold(confirmed) { all, match -> all + (match.scope to (all[match.scope].orEmpty() + match.server.origin)) })

    /** In a linked fleet only the servers asked about stay out; otherwise the whole connection stays separate. */
    fun keepSeparate(matches: List<ServerMatch>) =
        if (mode == LinkMode.Linked) copy(separate = separate + scopes(matches), asked = asked + scopes(matches))
        else copy(mode = LinkMode.Separate, asked = asked + scopes(matches))

    private fun scopes(matches: List<ServerMatch>) = matches.map { it.scope }.toSet()
}
