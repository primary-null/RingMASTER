package local.ringleader.desktop.firewall

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.Instant
import local.ringleader.core.Guest
import local.ringleader.core.firewall.*
import local.ringleader.desktop.*

@Composable
internal fun FirewallText(text: String, identity: Boolean = false, muted: Boolean = false, strong: Boolean = false) {
    val visible = remember(text, identity) {
        if (!identity) text else buildString {
            for (character in text) {
                if (character.isISOControl() || Character.getType(character) == Character.FORMAT.toInt()) {
                    append("\\u").append(character.code.toString(16).padStart(4, '0'))
                } else append(character)
            }
        }
    }
    Text(visible, modifier = if (identity) Modifier.identity() else Modifier, color = if (muted) Tech.Muted else Tech.Ink,
        fontSize = if (strong) 14.sp else 12.sp, lineHeight = if (strong) 20.sp else 18.sp, fontWeight = if (strong) FontWeight.Bold else null)
}

/** Green only when the guest filters and no open rule was found; "partly" and open rules ask for a look. */
@Composable
internal fun FirewallStateTag(state: FirewallState, warned: Boolean) = when {
    warned || state == FirewallState.Partly -> AttentionTag(state.label)
    state == FirewallState.Filtering -> HealthyTag(state.label)
    else -> NeutralTag(state.label)
}

@Composable
internal fun ReadLine(label: String, value: FirewallRead<*>?, now: Instant) =
    FirewallText("$label · ${readNote(value, now)}", muted = true)

private fun readNote(value: FirewallRead<*>?, now: Instant): String {
    val read = value?.at(now)
    val age = read?.readAt?.let { Duration.between(it, now).seconds.coerceAtLeast(0) }
    val ageText = when {
        age == null -> ""
        age < 60 -> "read ${age}s ago"
        else -> "read ${age / 60}m ago"
    }
    val status = read?.problem?.label ?: if (read?.value == null) "Unread" else null
    val old = if (read?.problem != null && read.value != null) " · showing last reading where available" else ""
    return listOf(status.orEmpty(), ageText).filter { it.isNotEmpty() }.joinToString(" · ") + old
}

@Composable
internal fun SwitchLine(label: String, reading: FirewallRead<FirewallOptions>?, now: Instant, identity: Boolean = false) {
    Row(Modifier.padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f, fill = false)) { FirewallText(label, identity) }
        when (reading?.at(now)?.current?.enabled) {
            true -> HealthyTag("On")
            false -> NeutralTag("Off")
            null -> NeutralTag("Unknown")
        }
        Box(Modifier.weight(1f, fill = false)) { FirewallText(readNote(reading, now), muted = true) }
    }
}

internal fun DatacenterFirewall.atTime(now: Instant): DatacenterFirewall = copy(
    options = options.at(now), rules = rules.at(now), macros = macros.at(now), objects = objects.atTime(now),
    groups = groups.at(now).copy(value = groups.value?.map { it.copy(rules = it.rules.at(now)) }),
)

internal fun FirewallObjects.atTime(now: Instant): FirewallObjects = copy(
    aliases = aliases.at(now),
    sets = sets.at(now).copy(value = sets.value?.map { it.copy(members = it.members.at(now)) }),
)

internal fun openInbound(state: FirewallState, reading: GuestFirewall?, dc: DatacenterFirewall?, now: Instant): List<String> =
    openInboundWarnings(state, reading?.options?.at(now)?.current,
        explainFirewallRules(reading?.rules?.at(now)?.current.orEmpty(), dc))

@Composable
internal fun GuestFirewallPanel(
    guest: Guest,
    reading: GuestFirewall?,
    objects: FirewallObjects?,
    dc: DatacenterFirewall?,
    node: NodeFirewall?,
    now: Instant,
) {
    val dcSwitch = dc?.options?.current?.enabled
    val filtering = guestFinding(dcSwitch, reading, now)
    val guestOptions = reading?.options?.at(now)?.current
    val backend = node?.options?.at(now)?.current?.let { it.nftables ?: false }
    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel("Guest firewall")
        val warnings = openInbound(filtering.guest.state, reading, dc, now)
        GuestTitle(guest) { FirewallStateTag(filtering.guest.state, warnings.isNotEmpty()) }
        warnings.forEach { Text(it, color = Tech.Caution, fontSize = 12.sp, lineHeight = 18.sp) }
        FirewallText(filtering.guest.reason, identity = true)
        Spacer(Modifier.height(8.dp))
        SwitchLine("Datacenter firewall", dc?.options, now)
        SwitchLine("Guest firewall", reading?.options, now)
        ReadLine("Network card configuration", reading?.cards, now)
        for (card in reading?.cards?.at(now)?.value.orEmpty()) {
            val finding = filtering.cards[card.name]
            val switch = when (card.enabled) { true -> "On"; false -> "Off"; null -> "Unknown" }
            FirewallText("${card.name} switch · $switch" + if (finding == null) " · last reading" else " · ${finding.state.label}")
            if (finding != null) FirewallText(finding.reason, identity = true)
        }
        FirewallText("Firewall backend: " + when (backend) { true -> "nftables"; false -> "iptables"; null -> "unknown" })
        Spacer(Modifier.height(8.dp))
        SectionLabel("Incoming traffic")
        if (filtering.guest.state == FirewallState.Off) FirewallText("Configured rules and policies are out of force for this guest.")
        if (filtering.guest.state == FirewallState.Partly) FirewallText("These rules apply only to cards with filtering enabled.")
        ReadLine("Guest rules", reading?.rules, now)
        ReadLine("Guest aliases", objects?.aliases, now)
        ReadLine("Guest IP sets", objects?.sets, now)
        if (guestOptions != null) {
            FirewallText("If no incoming rule matches: ${firewallPolicy(guestOptions.inbound, true)}")
            FirewallText("If no outgoing rule matches: ${firewallPolicy(guestOptions.outbound, false)}")
        }
        for (exception in guestFirewallExceptions(guestOptions, backend)) FirewallText(exception)
        if (backend == false && dc?.objects?.sets?.current?.any { it.name == "blacklist" } == true) {
            FirewallText("iptables checks the datacenter blacklist before the guest rules for new traffic.")
        }
        FirewallText("Proxmox host management exceptions apply to host traffic. Guest rules below are checked in order.")
        FirewallText("Other filtering can apply along the traffic path, including bridge and SDN rules.")
        val knownRules = reading?.rules?.at(now)?.current
        if (knownRules?.isEmpty() == true) FirewallText("The guest has no explicit rules.")
        if (knownRules.orEmpty().isNotEmpty() && knownRules.orEmpty().all { it.type == "out" }) {
            FirewallText("The guest has outgoing rules only.")
        }
    }
}

@Composable
internal fun GuestTitle(guest: Guest, tag: @Composable () -> Unit) = Row(
    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Box(Modifier.weight(1f, fill = false)) { FirewallText(guest.name, identity = true, strong = true) }
    tag()
    Box(Modifier.weight(1f, fill = false)) { FirewallText("${guest.id} · ${guest.node}", identity = true, muted = true) }
}

@Composable
internal fun RulePanel(rule: ExplainedRule) {
    var raw by remember(rule) { mutableStateOf(false) }
    TechPanel(Modifier.fillMaxWidth().padding(start = if (rule.group == null) 0.dp else 16.dp),
        rail = if (rule.broadAccept) Tech.Amber else Tech.Edge) {
        val enabled = when {
            rule.disabled -> "Disabled"
            rule.rule.enabled == null -> "Switch unknown"
            else -> "Enabled"
        }
        val position = rule.rule.position?.let { (it.toLong() + 1).toString() } ?: "unknown"
        FirewallText(listOfNotNull(rule.group, "Rule $position", enabled).joinToString(" · "), identity = rule.group != null)
        FirewallText(rule.text, identity = true)
        if (rule.broadAccept) FirewallText("This rule allows any protocol and port from anywhere within its IP version and card scope.")
        if (rule.issues.isNotEmpty()) {
            FirewallText("Rule not fully explained.")
            rule.issues.forEach { FirewallText(it, identity = true) }
        }
        MiniAction(if (raw) "Hide raw fields" else "Show raw fields") { raw = !raw }
        if (raw) SelectionContainer { FirewallText(rule.rule.raw.toString(), identity = true) }
    }
}

@Composable
internal fun HostFirewallPanel(name: String, node: NodeFirewall?, dc: DatacenterFirewall?, now: Instant) {
    val backend = node?.options?.at(now)?.current?.let { it.nftables ?: false }
    val management = "API (8006), console (5900–5999), SPICE proxy (3128) and SSH (22)"
    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel("Host firewall")
        FirewallText(name, identity = true)
        ReadLine("Node rules", node?.rules, now)
        ReadLine("Datacenter rules", dc?.rules, now)
        if (node?.options?.at(now)?.current?.enabled == false || dc?.options?.current?.enabled == false) {
            FirewallText("The host has a firewall switch off. These host rules are out of force.")
        }
        if (backend == true) {
            FirewallText("Before the node and datacenter rules, nftables allows $management from the management IP set.")
            FirewallText("The built-in input chain also allows Corosync UDP 5405–5412.")
        }
        FirewallText("Node rules are evaluated before datacenter rules.")
        if (backend == false) {
            FirewallText("After those rules, iptables allows $management and migration (60000–60050) from the management IP set.")
            FirewallText("Corosync exceptions can also apply between cluster nodes.")
        }
        if (backend == null) FirewallText("The host management exceptions depend on the unread firewall backend.")
        dc?.options?.current?.let { FirewallText("Remaining host traffic: ${firewallPolicy(it.inbound, true)}") }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        explainFirewallRules(node?.rules?.at(now)?.value.orEmpty(), dc, nftables = backend).forEach { RulePanel(it) }
        explainFirewallRules(dc?.rules?.value.orEmpty(), dc, nftables = backend).forEach { RulePanel(it) }
    }
}

@Composable
internal fun ReferencePanel(
    tab: String,
    dc: DatacenterFirewall?,
    guest: Guest?,
    local: FirewallObjects?,
    readings: Map<Guest, GuestFirewall>,
    nodes: Map<String, NodeFirewall>,
    guestObjects: Map<Guest, FirewallObjects>,
    now: Instant,
) {
    val uses = remember(dc, guest, readings, nodes, guestObjects, now) {
        buildMap<FirewallReference, MutableSet<String>> {
            fun record(rules: List<FirewallRule>, label: String, objects: FirewallObjects? = null, localToGuest: Boolean = false) {
                explainFirewallRules(rules, dc, objects, inboundOnly = false, expandGroups = false).forEach { entry ->
                    for (ref in entry.references) {
                        if (ref.guestLocal && !localToGuest) continue
                        getOrPut(ref) { linkedSetOf() }.add("$label, rule ${entry.rule.position?.let { it.toLong() + 1 } ?: "?"}")
                    }
                }
            }
            if (dc != null) {
                record(dc.rules.current.orEmpty(), "Datacenter")
                dc.groups.current.orEmpty().forEach { record(it.rules.current.orEmpty(), "Group ${it.name}") }
            }
            nodes.forEach { (node, reading) -> record(reading.rules.at(now).current.orEmpty(), node) }
            readings.forEach { (target, reading) ->
                val resolved = guestObjects[target]?.atTime(now) ?: FirewallObjects()
                record(reading.rules.at(now).current.orEmpty(), "${target.name} (${target.id})", resolved, target == guest)
            }
            fun setUses(objects: FirewallObjects?, guestLocal: Boolean) {
                objects?.sets?.current.orEmpty().forEach { set ->
                    set.members.current.orEmpty().forEach { member ->
                        val (_, refs) = explainFirewallMember(member, dc?.objects, if (guestLocal) objects else null)
                        refs.forEach { getOrPut(it) { linkedSetOf() }.add("IP set ${set.name}") }
                    }
                }
            }
            setUses(dc?.objects, false)
            setUses(local, true)
        }
    }
    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel(tab)
        FirewallText("Usage comes from the rules and objects read so far. Guest-local names need a guest detail reading.")
        if (tab == "Security groups") {
            ReadLine("Datacenter groups", dc?.groups, now)
            dc?.groups?.value.orEmpty().forEach {
                ReferenceUsage(it.name, uses[FirewallReference(FirewallObjectKind.Group, it.name, false)].orEmpty())
                ReadLine("Group rules", it.rules, now)
                explainFirewallRules(it.rules.value.orEmpty(), dc, inboundOnly = false, expandGroups = false).forEach { rule -> RulePanel(rule) }
            }
        } else {
            SectionLabel("Datacenter")
            ObjectList(tab, dc?.objects, dc?.objects, false, uses, now)
            if (guest != null) {
                FirewallText("Guest ${guest.name} (${guest.id})", identity = true)
                ObjectList(tab, local, dc?.objects, true, uses, now)
            }
        }
    }
}

@Composable
private fun ObjectList(
    tab: String, objects: FirewallObjects?, dc: FirewallObjects?, guest: Boolean,
    uses: Map<FirewallReference, Set<String>>, now: Instant,
) {
    if (tab == "Aliases") {
        ReadLine("Aliases", objects?.aliases, now)
        objects?.aliases?.value.orEmpty().forEach {
            ReferenceUsage("${it.name} · ${it.address}", uses[FirewallReference(FirewallObjectKind.Alias, it.name, guest)].orEmpty())
        }
    } else {
        ReadLine("IP sets", objects?.sets, now)
        objects?.sets?.value.orEmpty().forEach { set ->
            ReferenceUsage(set.name, uses[FirewallReference(FirewallObjectKind.Set, set.name, guest)].orEmpty())
            ReadLine("Set members", set.members, now)
            set.members.value.orEmpty().forEach { member ->
                val (text, _) = explainFirewallMember(member, dc, if (guest) objects else null)
                FirewallText(text, identity = true)
            }
        }
    }
}

@Composable
private fun ReferenceUsage(name: String, uses: Set<String>) {
    Spacer(Modifier.height(6.dp))
    FirewallText(name, identity = true)
    if (uses.isEmpty()) FirewallText("No use found in the available readings.")
    else uses.forEach { FirewallText("Used by $it", identity = true) }
}

