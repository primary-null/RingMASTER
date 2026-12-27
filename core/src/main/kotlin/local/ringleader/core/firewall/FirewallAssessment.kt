package local.ringleader.core.firewall

/**
 * What makes a filtered guest open anyway: its default lets unmatched traffic in, or a rule accepts everything. Switches
 * that are on are not protection by themselves, so a guest with a warning is never shown as healthy.
 */
fun openInboundWarnings(state: FirewallState, options: FirewallOptions?, rules: List<ExplainedRule>): List<String> {
    if (state == FirewallState.Off) return emptyList()
    return buildList {
        if (options?.inbound == "ACCEPT") add("Incoming traffic is allowed unless a rule blocks it.")
        if (rules.any { it.broadAccept }) add("A rule allows any incoming traffic.")
    }
}

/** The host switch governs host chains. Guest chains use datacenter, guest and NIC flags.
 * See compile_iptables and compile_iptables_filter in https://github.com/proxmox/pve-firewall/blob/master/src/PVE/Firewall.pm
 * and enabled_guests / has_firewall in https://github.com/proxmox/proxmox-firewall/blob/master/proxmox-firewall/src/firewall.rs.
 */
fun assessFirewall(datacenter: Boolean?, guest: Boolean?, cards: List<FirewallCard>?): FirewallAssessment {
    val offSwitches = buildList {
        if (datacenter == false) add("datacenter firewall")
        if (guest == false) add("guest firewall")
    }
    val unreadSwitches = buildList {
        if (datacenter == null) add("datacenter firewall")
        if (guest == null) add("guest firewall")
    }
    fun finding(off: List<String>, unread: List<String>): FirewallFinding = when {
        off.isNotEmpty() -> FirewallFinding(FirewallState.Off, "Off switches: ${off.joinToString()}.")
        unread.isNotEmpty() -> FirewallFinding(FirewallState.Unknown, "Unread switches: ${unread.joinToString()}.")
        else -> FirewallFinding(FirewallState.Filtering, "Datacenter, guest and card switches are on.")
    }
    val cardFindings = cards.orEmpty().associate { card ->
        card.name to finding(
            offSwitches + if (card.enabled == false) listOf(card.name) else emptyList(),
            unreadSwitches + if (card.enabled == null) listOf(card.name) else emptyList(),
        )
    }
    val states = cardFindings.values.map { it.state }.toSet()
    val overall = when {
        offSwitches.isNotEmpty() -> finding(offSwitches, unreadSwitches)
        cards == null -> FirewallFinding(FirewallState.Unknown, "The network card configuration is unread.")
        cards.isEmpty() -> FirewallFinding(FirewallState.Off, "The guest has no configured network cards.")
        states == setOf(FirewallState.Off) -> FirewallFinding(FirewallState.Off, "Every network card’s firewall switch is off.")
        FirewallState.Filtering in states && FirewallState.Off in states ->
            FirewallFinding(FirewallState.Partly, "Some network cards have filtering and others are off.")
        FirewallState.Unknown in states -> FirewallFinding(FirewallState.Unknown, "At least one required switch is unread.")
        else -> finding(emptyList(), emptyList())
    }
    return FirewallAssessment(overall, cardFindings)
}

