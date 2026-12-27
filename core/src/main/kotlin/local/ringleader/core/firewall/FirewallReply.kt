package local.ringleader.core.firewall

import kotlinx.serialization.json.*
import local.ringleader.core.serverJson

private val objectNamePattern = Regex("[A-Za-z][A-Za-z0-9_-]{1,63}")
private val cardPattern = Regex("net[0-9]{1,3}")
internal fun validFirewallName(name: String) = objectNamePattern.matches(name)

internal class FirewallReplyProblem(val problem: FirewallProblem) : IllegalStateException(problem.label)

internal fun malformed(): Nothing = throw FirewallReplyProblem(FirewallProblem.Malformed)

internal fun firewallData(body: String): JsonElement {
    val root = serverJson(body) as? JsonObject ?: malformed()
    val data = root["data"]
    if (data == null || data == JsonNull) throw FirewallReplyProblem(FirewallProblem.Missing)
    return data
}

internal fun JsonElement.objectRow(): JsonObject = this as? JsonObject ?: malformed()

internal fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

internal fun JsonObject.flag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.contentOrNull?.let(::flagValue)

private fun flagValue(value: String): Boolean? = when (value) {
    "1", "true", "on", "yes" -> true
    "0", "false", "off", "no" -> false
    else -> null
}

private fun JsonObject.optionFlag(key: String, default: Boolean? = null): Boolean? =
    if (key in this) flag(key) ?: malformed() else default

internal fun decodeOptions(data: JsonElement, defaultEnabled: Boolean): FirewallOptions {
    val row = data.objectRow()
    fun policy(key: String): String? = if (key in row) row.text(key) ?: "Unrecognized value" else null
    return FirewallOptions(
        row.optionFlag("enable", defaultEnabled)!!, policy("policy_in"), policy("policy_out"),
        row.optionFlag("nftables"), row.optionFlag("dhcp"), row.optionFlag("ndp"), row.optionFlag("ips"), row.optionFlag("ipfilter"),
    )
}

internal fun decodeCards(data: JsonElement): List<FirewallCard> = data.objectRow()
    .filterKeys { cardPattern.matches(it) }
    .map { (name, raw) ->
        val config = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
        val parts = config?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }?.split(',')?.map(String::trim)
            ?.takeIf { fields -> fields.all { it.isNotEmpty() } && fields.any { it.substringBefore('=') in networkDeviceKeys } }
        val flags = parts?.map(String::trim)?.filter { it.substringBefore('=').trim() == "firewall" }
        val enabled = when {
            flags == null -> null
            flags.isEmpty() -> false
            flags.size == 1 && '=' in flags[0] -> flagValue(flags[0].substringAfter('=').trim())
            else -> null
        }
        FirewallCard(name, enabled)
    }.sortedBy { it.name.removePrefix("net").toInt() }

private val networkDeviceKeys = setOf("name", "model", "e1000", "e1000e", "i82551", "i82557b", "i82559er", "ne2k_pci",
    "ne2k_isa", "pcnet", "rtl8139", "virtio", "vmxnet3", "igb")

internal fun <T> rows(data: JsonElement, decode: (JsonObject) -> T): List<T> =
    (data as? JsonArray ?: malformed()).map { decode(it.objectRow()) }

internal fun decodeRules(data: JsonElement): List<FirewallRule> = rows(data) { row ->
    FirewallRule(
        (row["pos"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 },
        row.text("type"), row.text("action"), row.flag("enable"), row,
    )
}.let { rules ->
    // Older replies can be displayed in returned order when positions are unavailable.
    if (rules.all { it.position != null } && rules.distinctBy { it.position }.size == rules.size) rules.sortedBy { it.position } else rules
}

internal fun decodeAliases(data: JsonElement): List<FirewallAlias> = rows(data) { row ->
    FirewallAlias(row.requiredName("name"), row.text("cidr") ?: malformed())
}.uniqueBy { it.name.lowercase() }

internal fun decodeMembers(data: JsonElement): List<FirewallMember> = rows(data) { row ->
    FirewallMember(row.text("cidr") ?: malformed(), if ("nomatch" in row) row.flag("nomatch") else false)
}

internal fun decodeNames(data: JsonElement, key: String): List<String> = rows(data) { row ->
    row.requiredName(key).also { if (key == "group" && it.length > 18) malformed() }
}.uniqueBy { it }

internal fun decodeMacros(data: JsonElement): Map<String, String> =
    rows(data) { row -> (row.text("macro") ?: malformed()) to (row.text("descr") ?: "") }.uniqueBy { it.first }.toMap()

private fun JsonObject.requiredName(key: String): String = text(key)?.takeIf(::validFirewallName) ?: malformed()

private fun <T, K> List<T>.uniqueBy(key: (T) -> K): List<T> =
    if (distinctBy(key).size == size) this else malformed()

