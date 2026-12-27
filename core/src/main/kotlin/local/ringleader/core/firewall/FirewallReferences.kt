package local.ringleader.core.firewall

import local.ringleader.core.tools.isIpv4
import local.ringleader.core.tools.isIpv6

internal data class ResolvedFirewallAddress(
    val text: String,
    val issues: List<String> = emptyList(),
    val references: Set<FirewallReference> = emptySet(),
)

/** Unqualified names prefer the guest scope. An unread scope can hide an overriding object. */
internal class FirewallResolver(
    private val dc: FirewallObjects?,
    private val local: FirewallObjects?,
    private val ipfilter: Boolean? = null,
    private val nftables: Boolean? = null,
) {
    fun address(value: String?): ResolvedFirewallAddress {
        if (value == null) return ResolvedFirewallAddress("any address")
        val set = value.startsWith('+')
        val bare = value.removePrefix("+")
        val scope = bare.substringBefore('/', "")
        val name = bare.substringAfter('/')
        if (set && scope == "sdn") return unresolved(value, "SDN IP set membership is not explained here.")
        if (!validFirewallName(name) || scope !in setOf("", "guest", "dc")) {
            return if (!set && validLiteralList(bare)) ResolvedFirewallAddress(value)
            else unresolved(value, "Address syntax is not fully explained.")
        }
        return if (set) resolveSet(value, scope, name) else resolveAlias(value, scope, name)
    }

    private fun resolveAlias(value: String, scope: String, name: String): ResolvedFirewallAddress {
        val scopes = scopes(scope)
        for ((isLocal, objects) in scopes) {
            val aliases = objects?.aliases?.current ?: return unresolved(value, "Alias $value could not be checked.")
            val alias = aliases.find { it.name.equals(name, ignoreCase = true) } ?: continue
            return ResolvedFirewallAddress(
                "$value (${alias.address})",
                references = setOf(FirewallReference(FirewallObjectKind.Alias, alias.name, isLocal)),
            )
        }
        return unresolved(value, "Missing alias $value.")
    }

    private fun resolveSet(value: String, scope: String, name: String): ResolvedFirewallAddress {
        var sdnFallback = false
        for ((isLocal, objects) in scopes(scope)) {
            val sets = objects?.sets?.current ?: return unresolved(value, "IP set $value could not be checked.")
            val set = sets.find { it.name == name }
            if (!isLocal && name == "management") {
                return describeSet(value, name, false, set, "Proxmox can add cluster network addresses to this set.")
            }
            if (isLocal && name.matches(ipFilterName) && (set != null || ipfilter == true)) {
                return describeSet(value, name, true, set, "Proxmox can add addresses from the card configuration to this set.")
            }
            if (isLocal && name.matches(ipFilterName) && ipfilter == null) {
                return unresolved(value, "The guest can generate this IP set. Its IP filter setting is unread.")
            }
            if (set != null) return describeSet(value, name, isLocal, set)
            sdnFallback = sdnFallback || scope.isEmpty() && !isLocal && nftables != true
        }
        val missing = if (sdnFallback) "Missing IP set $value in the firewall lists. An SDN fallback could not be checked." else "Missing IP set $value."
        return unresolved(value, missing)
    }

    private fun describeSet(value: String, name: String, isLocal: Boolean, set: FirewallSet?, note: String? = null): ResolvedFirewallAddress {
        val ref = FirewallReference(FirewallObjectKind.Set, name, isLocal)
        val members = set?.members?.current
        if (members == null) {
            val issue = if (set == null) note ?: "Missing IP set $value." else "Members of IP set $value could not be read."
            return ResolvedFirewallAddress(value, listOf(issue), setOf(ref))
        }
        val resolver = if (isLocal) this else FirewallResolver(dc, null)
        val addresses = members.map { resolver.resolveMember(it) }
        val detail = addresses.take(6).joinToString { it.text }.let { entries ->
            when {
                addresses.isEmpty() -> "empty"
                addresses.size > 6 -> "$entries, and ${addresses.size - 6} more"
                else -> entries
            }
        }
        return ResolvedFirewallAddress(
            "$value ($detail)",
            addresses.flatMap { it.issues }.distinct() + listOfNotNull(note),
            addresses.flatMap { it.references }.toSet() + ref,
        )
    }

    fun resolveMember(member: FirewallMember): ResolvedFirewallAddress {
        val address = if (member.address.startsWith('+')) unresolved(member.address, "Nested IP sets are not explained here.")
        else address(member.address)
        return when (member.excluded) {
            true -> address.copy(text = "exclude ${address.text}")
            false -> address
            null -> address.copy(issues = address.issues + "IP set exclusion flag is unread.")
        }
    }

    private fun scopes(scope: String): List<Pair<Boolean, FirewallObjects?>> = buildList {
        if (scope == "guest" || scope.isEmpty() && local != null) add(true to local)
        if (scope != "guest") add(false to dc)
    }

    private fun unresolved(value: String, issue: String) = ResolvedFirewallAddress(value, listOf(issue))
}

private val ipFilterName = Regex("ipfilter-net[0-9]+")

private fun validLiteralList(value: String): Boolean {
    fun family(address: String): Int? = when {
        isIpv4(address) -> 4
        isIpv6(address) -> 6
        else -> null
    }
    if ('-' in value) {
        val endpoints = value.split('-').map(::family)
        return endpoints.size == 2 && endpoints[0] != null && endpoints[0] == endpoints[1]
    }
    val families = value.split(',').map { entry ->
        val address = family(entry.substringBefore('/')) ?: return false
        if ('/' in entry) {
            val max = if (address == 4) 32 else 128
            val prefix = entry.substringAfter('/').toIntOrNull() ?: return false
            if (prefix !in 0..max) return false
        }
        address
    }
    return families.distinct().size == 1
}


/** Reveal aliases used inside a set, including excluded members. */
fun explainFirewallMember(
    member: FirewallMember,
    dc: FirewallObjects?,
    local: FirewallObjects?,
): Pair<String, Set<FirewallReference>> {
    val explained = FirewallResolver(dc, local).resolveMember(member)
    return (listOf(explained.text) + explained.issues).joinToString(" · ") to explained.references
}
