package local.ringleader.core.firewall

import kotlinx.serialization.json.JsonPrimitive

enum class FirewallObjectKind { Group, Alias, Set }
data class FirewallReference(val kind: FirewallObjectKind, val name: String, val guestLocal: Boolean)
data class ExplainedRule(
    val text: String,
    val rule: FirewallRule,
    val group: String? = null,
    val disabled: Boolean = false,
    val issues: List<String> = emptyList(),
    val references: Set<FirewallReference> = emptySet(),
    val broadAccept: Boolean = false,
)

private val ruleFields = setOf(
    "pos", "type", "action", "enable", "digest", "comment", "log", "iface", "source", "dest",
    "proto", "sport", "dport", "icmp-type", "ipversion", "macro", "errors",
)
private val matchFields = setOf("source", "dest", "proto", "sport", "dport", "icmp-type", "ipversion", "macro", "iface")
private val actions = mapOf("ACCEPT" to "Allow", "DROP" to "Drop", "REJECT" to "Reject")

/**
 * Preserve first-match order and keep group jumps at their call site. A group that has no match returns to the next rule.
 * Group members use datacenter objects. See ruleset_generate_vm_rules, generate_group_rules, ipt_gen_src_or_dst_match
 * and resolve_ipset_entry in https://github.com/proxmox/pve-firewall/blob/master/src/PVE/Firewall.pm.
 */
fun explainFirewallRules(
    rules: List<FirewallRule>,
    datacenter: DatacenterFirewall?,
    local: FirewallObjects? = null,
    inboundOnly: Boolean = true,
    expandGroups: Boolean = true,
    ipfilter: Boolean? = null,
    nftables: Boolean? = null,
): List<ExplainedRule> {
    val knownPositions = rules.all { it.position != null } && rules.distinctBy { it.position }.size == rules.size
    val ordered = if (knownPositions) rules.sortedBy { it.position } else rules
    val resolver = FirewallResolver(datacenter?.objects, local, ipfilter, nftables)
    return ordered.flatMap { rule ->
        if (inboundOnly && rule.type == "out") return@flatMap emptyList()
        val issues = if (knownPositions) emptyList() else listOf("Rule positions are incomplete. Showing server order.")
        if (rule.type != "group") {
            listOf(explainRule(rule, resolver, datacenter?.macros?.current, orderIssues = issues))
        } else {
            val group = datacenter?.groups?.current?.find { it.name == rule.action }
            val groupName = rule.action ?: "Unknown"
            val jumpIssues = issues + ruleIssues(rule) + buildList {
                if (rule.raw.keys.any { it in matchFields && it != "iface" }) add("Unrecognized group rule conditions.")
                if (datacenter?.groups?.current != null && group == null) add("Missing security group $groupName.")
                if (group?.rules?.current == null && (group != null || datacenter?.groups?.current == null)) {
                    add("Security group rules could not be read.")
                }
            }
            val iface = rule.raw.text("iface")
            val jump = ExplainedRule(
                "Use security group $groupName" + if (iface != null) " on $iface" else "",
                rule, disabled = rule.enabled == false, issues = jumpIssues,
                references = setOf(FirewallReference(FirewallObjectKind.Group, groupName, false)),
            )
            val children = if (expandGroups) group?.rules?.current.orEmpty() else emptyList()
            val childOrderKnown = children.all { it.position != null } && children.distinctBy { it.position }.size == children.size
            val orderedChildren = if (childOrderKnown) children.sortedBy { it.position } else children
            listOf(jump) + orderedChildren.filter { !inboundOnly || it.type != "out" }.map { child ->
                explainRule(
                    child, FirewallResolver(datacenter?.objects, null, nftables = nftables), datacenter?.macros?.current, groupName,
                    rule.enabled == false,
                    issues + if (childOrderKnown) emptyList() else listOf("Group positions are incomplete. Showing server order."),
                    parentKnown = rule.enabled != null && jumpIssues.isEmpty(), parentInterface = iface,
                )
            }
        }
    }
}

private fun explainRule(
    rule: FirewallRule,
    resolver: FirewallResolver,
    macros: Map<String, String>?,
    group: String? = null,
    parentDisabled: Boolean = false,
    orderIssues: List<String> = emptyList(),
    parentKnown: Boolean = true,
    parentInterface: String? = null,
): ExplainedRule {
    val source = resolver.address(rule.raw.text("source"))
    val destination = resolver.address(rule.raw.text("dest"))
    val macro = rule.raw.text("macro")
    val sourceIsWide = rule.raw.text("source") in setOf(null, "0.0.0.0/0", "::/0")
    val destinationIsWide = rule.raw.text("dest") in setOf(null, "0.0.0.0/0", "::/0")
    val issues = orderIssues + ruleIssues(rule) + source.issues + destination.issues + buildList {
        if (rule.type !in setOf("in", "out") || rule.action !in actions) add("Rule type or action is not explained here.")
        if (macro != null) add("Macro packet matches are shown by name.")
        if (!parentKnown) add("The group jump is not fully explained.")
        if (group != null && rule.raw.text("iface") != null) add("Interface matching inside this group depends on the backend.")
    }
    val direction = when (rule.type) {
        "in" -> "incoming"
        "out" -> "outgoing"
        "forward" -> "forwarded"
        else -> "direction unknown"
    }
    val parts = buildList {
        add("${actions[rule.action] ?: rule.action ?: "Unknown action"} $direction traffic")
        rule.raw["ipversion"]?.let { add("IPv$it") }
        rule.raw.text("proto")?.let { add("protocol $it") }
        if (macro != null) add("macro $macro" + macros?.get(macro)?.takeIf { it.isNotBlank() && it != macro }?.let { " ($it)" }.orEmpty())
        add("from ${source.text}")
        rule.raw.text("sport")?.let { add("source ports $it") }
        add("to ${destination.text}")
        rule.raw.text("dport")?.let { add("destination ports $it") }
        rule.raw.text("icmp-type")?.let { add("ICMP type $it") }
        rule.raw.text("iface")?.let { add("on $it") }
        if (parentInterface != null) add("group limited to $parentInterface")
    }
    val disabled = parentDisabled || rule.enabled == false
    val broad = rule.enabled == true && !disabled && rule.type == "in" && rule.action == "ACCEPT" && issues.isEmpty() &&
        sourceIsWide && destinationIsWide && rule.raw.keys.none { it in matchFields && it !in setOf("source", "dest", "ipversion", "iface") }
    return ExplainedRule(parts.joinToString(" · "), rule, group, disabled, issues, source.references + destination.references, broad)
}

private fun ruleIssues(rule: FirewallRule): List<String> = buildList {
    if (rule.enabled == null) add("Rule switch is unread.")
    if ("errors" in rule.raw) add("Proxmox reported rule errors. The iptables compiler skips rules with errors.")
    val unknown = rule.raw.keys - ruleFields
    if (unknown.isNotEmpty()) add("Unrecognized rule fields: ${unknown.joinToString()}.")
    val textFields = matchFields - "ipversion"
    if (textFields.any { it in rule.raw && rule.raw.text(it) == null }) add("Unrecognized rule conditions.")
    val ipVersion = (rule.raw["ipversion"] as? JsonPrimitive)?.content
    if ("ipversion" in rule.raw && ipVersion !in setOf("4", "6")) add("Unrecognized IP version.")
}

/**
 * Guest defaults follow the configured rules. See generate_tap_rules_direction in
 * https://github.com/proxmox/pve-firewall/blob/master/src/PVE/Firewall.pm and GUEST_POLICY_*_DEFAULT in
 * https://github.com/proxmox/proxmox-ve-rs/blob/master/proxmox-ve-config/src/firewall/guest.rs.
 */
fun firewallPolicy(configured: String?, inbound: Boolean): String {
    val default = if (inbound) "DROP" else "ACCEPT"
    val policy = configured ?: default
    val explanation = when (policy) {
        "DROP" -> "drop remaining traffic silently"
        "REJECT" -> "reject remaining traffic with a reply when possible"
        "ACCEPT" -> "allow remaining traffic"
        else -> "policy is not fully explained ($policy)"
    }
    return explanation.replaceFirstChar(Char::uppercase) + if (configured == null) " (Proxmox default)." else "."
}

/**
 * See ruleset_create_vm_chain and compile_iptables_filter in pve-firewall, GUEST_ALLOW_*_DEFAULT in proxmox-ve-rs,
 * and the pre-vm-in, allow-dhcp-in and allow-ndp-in chains in
 * https://github.com/proxmox/proxmox-firewall/blob/master/proxmox-firewall/resources/proxmox-firewall.nft.
 */
fun guestFirewallExceptions(options: FirewallOptions?, nftables: Boolean?): List<String> {
    if (options == null || nftables == null) return listOf("Built-in exceptions could not be fully explained.")
    return buildList {
        add("Proxmox normally allows packets from established and related connections before guest rules.")
        if (nftables) add("nftables also allows ARP and certain ICMP error messages before guest rules.")
        if (!nftables && (options.inbound ?: "DROP") in setOf("DROP", "REJECT")) {
            add("The iptables fallback policy still allows selected ICMP errors, including IPv6 Packet Too Big.")
        }
        val dhcp = options.dhcp ?: true
        if (dhcp) add("DHCP replies are allowed before guest rules (IPv4 UDP 67 → 68 and IPv6 UDP 547 → 546).")
        if (!dhcp && nftables) add("DHCP replies are dropped before guest rules.")
        val ndp = options.ndp ?: true
        if (ndp) add("IPv6 neighbor and router discovery messages are allowed before guest rules." +
            if (nftables) " nftables includes redirects." else "")
        if (!ndp && nftables) add("IPv6 neighbor and router discovery messages are dropped before guest rules.")
        if (options.ips == true) add("The legacy intrusion prevention option can inspect accepted packets. Its effect is not explained here.")
    }
}

