package local.ringleader.core

/**
 * What looks accidental in a typed or pasted secret, in one sentence, or null. It only describes: the value is never changed, because
 * a space can be a real part of a password. The text names the kind of character and never repeats any of the secret.
 */
fun secretPasteWarning(value: String, password: Boolean = true): String? {
    if (value.isEmpty()) return null
    val found = mutableListOf<String>()
    val starts = value.first() == ' '
    val ends = value.last() == ' '
    if (starts && ends) found += "starts and ends with a space"
    else if (starts) found += "starts with a space"
    else if (ends) found += "ends with a space"
    val lineBreak = value.any(::isLineBreak)
    val inside = value.codePoints().toArray().toList().mapNotNull(::hiddenKind).distinct()
    if (inside.isNotEmpty()) found += "contains " + inside.joinToString(" and ")
    if (found.isEmpty()) return null
    val name = if (password) "The password" else "The token secret"
    val advice = if (lineBreak) "A line break cannot be sent. Remove it, or copy the text again without it." else "Remove it if you didn't mean it."
    return "$name ${found.joinToString(" and ")}. $advice"
}

/** The rule every sign-in shares: something was entered, and it fits on one line. */
internal fun requireSecret(secret: String, password: Boolean) {
    require(secret.isNotBlank()) { if (password) "Enter the password." else "Enter the API token secret." }
    require(secret.none(::isLineBreak)) { secretPasteWarning(secret, password).orEmpty() }
}

private fun isLineBreak(char: Char) = char == '\r' || char == '\n'

private fun hiddenKind(code: Int): String? = when {
    code == '\r'.code || code == '\n'.code -> "a line break"
    code == '\t'.code -> "a tab"
    code == 0x00A0 || code == 0x202F || code == 0x2007 -> "a non-breaking space"
    // Zero-width space and joiners, byte order mark, direction marks, soft hyphen.
    Character.getType(code) == Character.FORMAT.toInt() -> "an invisible character"
    Character.isISOControl(code) || code == 0x2028 || code == 0x2029 -> "a control character"
    code != ' '.code && Character.isSpaceChar(code) -> "an unusual space"
    else -> null
}
