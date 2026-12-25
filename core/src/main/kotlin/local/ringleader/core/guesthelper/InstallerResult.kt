package local.ringleader.core.guesthelper

import java.net.Inet6Address
import java.net.InetAddress
import java.nio.CharBuffer

/*
 * The installer's result as a terminal shows it: in the node's or guest's own console, or copied out of an SSH window. A
 * terminal breaks the long line wherever its edge is and adds codes for colours, so the line is put together again first.
 * What is read here is only a claim: pairing goes on only when the certificate on the network has this very fingerprint.
 */

/** The end of a console's text that is looked at; the installer's last lines are far shorter. */
private const val CONSOLE_TAIL = 64 * 1024
private const val PASTED_AT_MOST = 4096
private const val MARKER = "RINGMASTER-ENGINE-"

/** The line without its spaces. The token's letters are those the Engine makes tokens of: no I, L, O or U. */
private val RESULT = Regex(
    "RINGMASTER-ENGINE-(?:PAIRING|READY)version=([0-9]{1,4}(?:\\.[0-9]{1,4}){0,3})port=([0-9]{1,5})sha256=([0-9a-f]{64})" +
        "(?:token=([0-9A-HJKMNP-TV-Z]{5}(?:-[0-9A-HJKMNP-TV-Z]{5}){4}))?",
).toPattern()

/** Text with its escape codes taken out, in an array that can be wiped. */
private class Plain(val chars: CharArray, val length: Int)

/**
 * The result the installer printed last in [text], or null when there is none or its line is not complete yet: a line that is
 * still being written, or was cut, is never taken for a whole one. Look only at text that came after the install command.
 *
 * The token comes back only as [GuestHelperInstalled.token], which the caller wipes; every copy made here is wiped. The
 * caller also owns [text], so the token should not stay in a text that is saved or shown elsewhere.
 */
fun findInstallerResult(text: CharSequence): GuestHelperInstalled? = findInstallerResults(text).last

/** [count] is how many whole results stand in a text, [last] the newest one, or null while that is not complete. */
class InstallerResults(val count: Int, val last: GuestHelperInstalled?) {
    /** For a caller that does not use [last]. */
    fun wipe() { last?.token?.fill(Char(0)) }
}

/** As [findInstallerResult], with the number of results: a console may still show those of an earlier run. */
fun findInstallerResults(text: CharSequence): InstallerResults {
    val plain = withoutCodes(text, maxOf(0, text.length - CONSOLE_TAIL))
    // The text without spaces and breaks, and where each of its characters stands in the text.
    val dense = CharArray(plain.length)
    val at = IntArray(plain.length)
    var count = 0
    for (i in 0 until plain.length) if (!plain.chars[i].isWhitespace()) { dense[count] = plain.chars[i]; at[count++] = i }
    try {
        val shown = CharBuffer.wrap(dense, 0, count)
        val match = RESULT.matcher(shown)
        fun whole(start: Int): Boolean {
            if (!match.region(start, count).lookingAt()) return false
            val end = match.end()
            // Something glued to the end is not the end: the last piece was cut and other text follows it.
            if (end < count && at[end] == at[end - 1] + 1) return false
            return shown.startsWithAt(start, MARKER + "PAIRING") == (match.start(4) >= 0) && match.group(2).toInt() in 1..65535
        }
        val starts = resultStarts(shown, at, plain)
        val found = starts.count(::whole)
        val start = starts.lastOrNull()?.takeIf(::whole) ?: return InstallerResults(found, null)
        val token = if (match.start(4) >= 0) dense.copyOfRange(match.start(4), match.end(4)) else null
        val addresses = addressesAfter(plain, at[match.end() - 1] + 1, rowLength(plain, at[start]))
        return InstallerResults(found, GuestHelperInstalled(match.group(1), match.group(2).toInt(), match.group(3), token, addresses))
    } finally {
        dense.fill(Char(0))
        plain.chars.fill(Char(0))
    }
}

/** The one line a person copied out of an SSH window, broken or not, with or without what stood around it. */
fun parsePairingLine(pasted: CharSequence): GuestHelperInstalled? = if (pasted.length > PASTED_AT_MOST) null else findInstallerResult(pasted)

/** Where results start. Nothing stands before one in its row, so the same words inside other text do not count. */
private fun resultStarts(shown: CharSequence, at: IntArray, plain: Plain): List<Int> = (0..shown.length - MARKER.length).filter { i ->
    (shown.startsWithAt(i, MARKER + "PAIRING") || shown.startsWithAt(i, MARKER + "READY")) &&
        (i == 0 || (at[i - 1]..at[i]).any { plain.chars[it] == '\n' })
}

private fun CharSequence.startsWithAt(index: Int, word: String): Boolean =
    index + word.length <= length && word.indices.all { this[index + it] == word[it] }

/** The length of the row [from] stands in, from there on and without the spaces that fill it up. */
private fun rowLength(plain: Plain, from: Int): Int {
    var end = from
    var last = from
    while (end < plain.length && plain.chars[end] != '\n') { if (!plain.chars[end].isWhitespace()) last = end + 1; end++ }
    return last - from
}

/**
 * The addresses in the row after the result. A row as long as the terminal is wide ([width], by the row before) may have been
 * cut in the middle of its last address, and half an address can look like another one: that one is left out.
 */
private fun addressesAfter(plain: Plain, from: Int, width: Int): List<String> {
    val text = CharBuffer.wrap(plain.chars, 0, plain.length)
    val start = (from until plain.length).firstOrNull { i ->
        text.startsWithAt(i, GUEST_HELPER_ADDRESSES) && (i == 0 || plain.chars[i - 1].isWhitespace())
    } ?: return emptyList()
    val length = rowLength(plain, start)
    val row = String(plain.chars, start, length).removePrefix(GUEST_HELPER_ADDRESSES).split(' ').filter { it.isNotEmpty() }
    return preferredAddresses(if (length >= width) row.dropLast(1) else row)
}

/** [text] from [from] on without terminal codes: colours, cursor moves, window titles. A carriage return counts as a space. */
private fun withoutCodes(text: CharSequence, from: Int): Plain {
    val out = CharArray(text.length - from)
    var n = 0
    var i = from
    while (i < text.length) {
        val c = text[i++]
        when {
            c == '\u001b' && i < text.length -> i = afterCode(text, i)
            c == '\u009b' -> i = afterControl(text, i)
            c == '\n' || c == '\t' || c == '\r' -> out[n++] = if (c == '\n') '\n' else ' '
            !c.isISOControl() -> out[n++] = c
        }
    }
    return Plain(out, n)
}

/** Past the code whose first character after ESC is at [start]. */
private fun afterCode(text: CharSequence, start: Int): Int = when (text[start]) {
    '[' -> afterControl(text, start + 1)
    ']', 'P', '_', '^', 'X' -> {
        // A title or other text for the terminal: it ends with BEL or ESC \. One without an end hides nothing but its own line.
        var i = start + 1
        while (i < text.length && text[i] != '\u0007' && text[i] != '\u001b' && text[i] != '\n') i++
        if (i < text.length && text[i] == '\u0007') i + 1
        else if (i + 1 < text.length && text[i] == '\u001b' && text[i + 1] == '\\') i + 2 else i
    }
    in ' '..'/' -> minOf(start + 2, text.length)
    else -> start + 1
}

/** Past a control sequence: its numbers, then one character that names it. */
private fun afterControl(text: CharSequence, start: Int): Int {
    var i = start
    while (i < text.length && text[i] in ' '..'?') i++
    return if (i < text.length && text[i] in '@'..'~') i + 1 else i
}

private val IPV4 = Regex("(?:(?:25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])(?:\\.(?!$)|$)){4}")
private val IPV6 = Regex("[0-9a-fA-F:]{2,39}(?:(?<=:)[0-9.]{7,15})?")

/** An address in digits, never a name: a name would be looked up, and the installer only ever prints addresses. */
internal fun isAddress(text: String): Boolean = when {
    ':' !in text -> IPV4.matches(text)
    !IPV6.matches(text) -> false
    // With a colon in it this only reads the digits.
    else -> try { InetAddress.getByName(text); true } catch (_: java.net.UnknownHostException) { false }
}

/**
 * An address in digits that can be another system's: not this computer itself, not one that only counts on one cable, and not a
 * group. The address is read before it is judged, since `::ffff:127.0.0.1` and `0:0:0:0:0:0:0:1` mean this computer too.
 */
fun isReachableAddress(text: String): Boolean {
    if (!isAddress(text)) return false
    val address = InetAddress.getByName(text)
    if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address
    // `::a.b.c.d` is an old way to write an IPv4 address; 0.x.x.x and 255.255.255.255 are no system's own.
    if (address is Inet6Address) return !address.isIPv4CompatibleAddress
    return bytes[0] != 0.toByte() && bytes.any { it != 0xff.toByte() }
}
