package local.ringleader.core

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The colours one tag was given in Proxmox, as 0xRRGGBB. [text] is null when only the background was set. */
data class TagColor(val fill: Int, val text: Int? = null)

/**
 * How the datacenter shows its tags (`tag-style` in `GET /cluster/options`): the colours set by hand, whether upper and lower case
 * are different tags, and whether tags keep the order of the guest's configuration instead of the alphabet.
 */
data class TagStyle(
    val colors: Map<String, TagColor> = emptyMap(),
    val caseSensitive: Boolean = false,
    val keepOrder: Boolean = false,
) {
    fun colorOf(tag: String): TagColor? = colors[key(tag)]
    fun sorted(tags: List<String>): List<String> = if (keepOrder) tags else tags.sortedWith(String.CASE_INSENSITIVE_ORDER)
    internal fun key(tag: String) = if (caseSensitive) tag else tag.lowercase()

    companion object { val Default = TagStyle() }
}

/**
 * A colour for a tag that has none in Proxmox: always the same one for the same name, so tags can be told apart at a glance.
 * The hue comes from the name; the strength is fixed, so no tag shouts louder than another.
 */
fun automaticTagColor(tag: String): TagColor {
    // FNV-1a, then a last mix: names that differ in one letter still land far apart.
    var hash = tag.lowercase().fold(0x811C9DC5.toInt()) { sum, char -> (sum xor char.code) * 0x01000193 }
    hash = (hash xor (hash ushr 15)) * 0x2C1B3C6D
    val hue = Math.floorMod(hash xor (hash ushr 13), 360) / 360f
    return TagColor(java.awt.Color.HSBtoRGB(hue, .58f, .62f) and 0xFFFFFF)
}

private val hexColor = Regex("[0-9a-fA-F]{6}")

/** Reads `tag-style` as an object or as Proxmox's `key=value,…` text. Entries that are not a tag with a six-digit colour are left out. */
fun parseTagStyle(body: String): TagStyle {
    val data = (serverJson(body) as? JsonObject)?.get("data") as? JsonObject ?: return TagStyle.Default
    val raw = data["tag-style"]
    val fields: Map<String, String> = when (raw) {
        is JsonObject -> raw.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
        is JsonPrimitive -> raw.contentOrNull.orEmpty().split(',').associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
        else -> emptyMap()
    }
    val style = TagStyle(caseSensitive = fields["case-sensitive"] in listOf("1", "true"), keepOrder = fields["ordering"] == "config")
    val colors = fields["color-map"].orEmpty().split(';').mapNotNull { entry ->
        val parts = entry.trim().split(':')
        val fill = parts.getOrNull(1)?.takeIf(hexColor::matches) ?: return@mapNotNull null
        if (parts[0].isEmpty()) null
        else style.key(parts[0]) to TagColor(fill.toInt(16), parts.getOrNull(2)?.takeIf(hexColor::matches)?.toInt(16))
    }
    return style.copy(colors = colors.toMap())
}

/** The fleet with its tags in the order and colours of the datacenter. */
internal fun Overview.withTagStyle(style: TagStyle): Overview =
    copy(guests = guests.map { if (it.tags.size < 2) it else it.copy(tags = style.sorted(it.tags)) }, tagStyle = style)

/**
 * One connection's tag style. Colours change rarely, so they are read again only every few minutes, and a server that does not
 * give them (no permission, too slow) keeps the last ones: the fleet itself never fails over a colour.
 */
internal class TagStyleCache(private val nanos: () -> Long = System::nanoTime) {
    private var held = TagStyle.Default
    private var readAt: Long? = null

    @Synchronized fun get(read: () -> TagStyle): TagStyle {
        val now = nanos()
        if (readAt?.let { now - it < KEEP_NANOS } == true) return held
        try { held = read() }
        catch (e: IOException) { if (e is InterruptedIOException && e !is SocketTimeoutException) throw e }
        catch (e: IllegalStateException) { Trace.begin(TraceSource.PveApi, "Tag colours", emptyMap()).end(error = e) }
        catch (e: IllegalArgumentException) { Trace.begin(TraceSource.PveApi, "Tag colours", emptyMap()).end(error = e) }
        readAt = now
        return held
    }

    private companion object { const val KEEP_NANOS = 5L * 60 * 1_000_000_000 }
}

/** Short limits: this read runs with the first look at a server, and that must not wait for colours. */
private val tagStyleTransport = ProxmoxTransport(4_000, 4_000)

internal fun Overview.withServerTagStyle(connection: Connection): Overview =
    if (guests.none { it.tags.isNotEmpty() }) this
    else withTagStyle(connection.tagStyles.get { parseTagStyle(tagStyleTransport.direct(connection, CLUSTER_OPTIONS_PATH)) })
