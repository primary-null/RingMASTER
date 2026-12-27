package local.ringleader.core.firewall

import java.time.Instant
import kotlinx.serialization.json.JsonObject

/** A failed or old read cannot supply a current switch value. */
data class FirewallRead<out T>(
    val value: T? = null,
    val readAt: Instant? = null,
    val problem: FirewallProblem? = null,
) {
    val current: T? get() = if (problem == null) value else null
}

enum class FirewallProblem(val label: String) {
    Missing("No data returned"),
    Refused("Permission refused"),
    Unsupported("Endpoint unavailable on this server"),
    Malformed("Unrecognized server reply"),
    Failed("Read failed"),
    Stale("Reading is stale"),
}

enum class FirewallState(val label: String) { Filtering("Filtering"), Off("Off"), Partly("Partly"), Unknown("Unknown") }

data class FirewallFinding(val state: FirewallState, val reason: String)
data class FirewallCard(val name: String, val enabled: Boolean?)
data class FirewallAssessment(val guest: FirewallFinding, val cards: Map<String, FirewallFinding>)
data class FirewallOptions(
    val enabled: Boolean,
    val inbound: String? = null,
    val outbound: String? = null,
    val nftables: Boolean? = null,
    val dhcp: Boolean? = null,
    val ndp: Boolean? = null,
    val ips: Boolean? = null,
    val ipfilter: Boolean? = null,
)

data class FirewallRule(
    val position: Int?,
    val type: String?,
    val action: String?,
    val enabled: Boolean?,
    val raw: JsonObject,
)
data class FirewallAlias(val name: String, val address: String)
data class FirewallMember(val address: String, val excluded: Boolean?)
data class FirewallSet(val name: String, val members: FirewallRead<List<FirewallMember>>)
data class FirewallGroup(val name: String, val rules: FirewallRead<List<FirewallRule>>)
data class FirewallObjects(
    val aliases: FirewallRead<List<FirewallAlias>> = FirewallRead(),
    val sets: FirewallRead<List<FirewallSet>> = FirewallRead(),
)
data class DatacenterFirewall(
    val options: FirewallRead<FirewallOptions>,
    val rules: FirewallRead<List<FirewallRule>>,
    val groups: FirewallRead<List<FirewallGroup>>,
    val objects: FirewallObjects,
    val macros: FirewallRead<Map<String, String>>,
)
data class NodeFirewall(val options: FirewallRead<FirewallOptions>, val rules: FirewallRead<List<FirewallRule>>)
data class GuestFirewall(
    val options: FirewallRead<FirewallOptions>,
    val cards: FirewallRead<List<FirewallCard>>,
    val rules: FirewallRead<List<FirewallRule>>,
)

