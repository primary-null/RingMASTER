package local.ringleader.core

private val tokenAccount = Regex("""(?<![\p{L}\p{N}_.+@-])([\p{L}\p{N}_.+@-]+@[\p{L}\p{N}_.-]+)![\p{L}\p{N}_.-]+""")
private const val SCAN_LENGTH = 1_024
private const val QUOTE_LINE_LIMIT = 20

/** Keeps a harmless phrase such as "ticket: expired" away from the broader diagnostics rules. Removed again afterwards. */
private const val KEEP = '\uE000'

/** A tail is cleaned together with this many lines before it, because a secret or its label can start earlier. */
internal const val AI_TASK_LOG_CONTEXT = 100

/** Values that are secret or private whatever label they carry. */
private val valueMasks = listOf(
    Regex("(?i)\\bUPID:[^\\s\"']+") to Redact.MASK,
    Regex("(?i)\\bPBS:[^\\s:@/]{1,64}@[^\\s\"']+") to Redact.MASK,
    Regex("(?i)\\b([a-z][a-z0-9+.-]{1,15}://)[^\\s\"'<>]+") to "$1${Redact.MASK}",
    Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}") to "$1 ${Redact.MASK}",
)
private val word = Regex("[\\w-]+")
private val signs = listOf("=>", ":=", "->", "=", ":", ">")
private val strongName = Regex(
    "(?i)passw(?:or)?d|passphrase|passcode|pwd|credential|(?:api|access|private|secret|encryption)[_-]?key|" +
        "(?<!\\p{L})pass(?!\\p{L})|(?-i:\\p{Ll}Pass(?!\\p{Ll}))",
)
private val weakName = Regex("(?i)secret|token|ticket")

/** Only these plain words, followed by a colon, also introduce messages. "client_secret:" or "api_token:" is always a label. */
private val bareName = Regex("(?i)(?:secret|token|ticket)s?")

/** Words that follow "ticket:" in a message. Anything else there is treated as the secret itself. */
private val messageWords = setOf(
    "expired", "invalid", "missing", "denied", "required", "ok", "none", "not", "no", "is", "was", "has", "unknown", "rejected", "refused",
    "revoked", "valid", "verified", "failed", "disabled", "enabled", "authentication", "permission", "cannot", "can't", "could", "unable",
    "info", "error", "warn", "warning", "task",
)
private val anySpace = Regex("[\\s\\u0085\\p{Z}]")
private val keyBlockStart = Regex("-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----")
private val keyBlockEnd = Regex("-----END [A-Z ]{0,40}PRIVATE KEY-----")

/** What a line leaves open for the next one: a quoted secret, or a label whose value has not come yet. */
private data class OpenSecret(val quote: Quote? = null, val label: Boolean = false, val firm: Boolean = true)

/** An opening quote and how many backslashes stood before it. */
private data class Quote(val mark: Char, val depth: Int)

private data class MaskedLine(val text: String, val open: OpenSecret?)

/**
 * Hide the value after each secret label: `name=value`, `"name": "value"`, `--name value`, quoted or not.
 * Every word is looked at once, so a long hostile line cannot slow this down.
 */
private fun maskLabelled(line: String, before: OpenSecret?): MaskedLine {
    var at = 0
    val out = StringBuilder(line.length)
    if (before?.quote != null) {
        val close = quoteEnd(line, 0, before.quote)
        out.append(Redact.MASK)
        if (close < 0) return MaskedLine(out.toString(), before)
        at = close + 1
    } else if (before?.label == true) {
        if (line.isBlank()) return MaskedLine(line, before)
        if (before.firm || !isMessageWord(line.substringBefore(' '))) return MaskedLine(Redact.MASK, openQuote(line))
    }
    while (true) {
        val name = word.find(line, at) ?: break
        val end = name.range.last + 1
        val weak = weakName.containsMatchIn(name.value)
        val strong = strongName.containsMatchIn(name.value) || weak && !bareName.matches(name.value.trim('-', '_'))
        if (!strong && !weak) {
            out.append(line, at, end)
            at = end
            continue
        }
        var next = end
        while (next < line.length && (line[next] == '\\' || line[next] == '"' || line[next] == '\'')) next++
        val quotedName = next > end
        while (next < line.length && line[next] == ' ') next++
        val sign = signs.firstOrNull { line.startsWith(it, next) }
        val flag = name.value.startsWith("-") && sign == null && !quotedName && (next > end || next == line.length)
        if (sign == null && !flag) {
            out.append(line, at, end)
            at = end
            continue
        }
        if (sign != null) next += sign.length
        while (next < line.length && line[next] == ' ') next++
        val firm = strong || quotedName || flag || sign != null && sign != ":"
        if (next == line.length) {
            out.append(line, at, next)
            return MaskedLine(out.toString(), OpenSecret(label = true, firm = firm))
        }
        val valueStart = next
        while (next < line.length && line[next] == '\\') next++
        val quote = line.getOrNull(next)?.takeIf { it == '"' || it == '\'' }?.let { Quote(it, next - valueStart) }
        if (quote != null) {
            out.append(line, at, valueStart).append(Redact.MASK)
            val close = quoteEnd(line, next + 1, quote)
            if (close < 0) return MaskedLine(out.toString(), OpenSecret(quote))
            at = close + 1
            continue
        }
        while (next < line.length && line[next] != ' ') next++
        val value = line.substring(valueStart, next)
        when {
            flag && value.startsWith("-") -> {
                out.append(line, at, valueStart)
                at = valueStart
            }
            value.startsWith(Redact.MASK) || firm || !isMessageWord(value) -> {
                out.append(line, at, valueStart).append(Redact.MASK)
                at = next
            }
            else -> {
                out.append(line, at, end).append(KEEP).append(line, end, valueStart)
                at = valueStart
            }
        }
    }
    out.append(line, at, line.length)
    return MaskedLine(out.toString(), null)
}

/** The index of the closing quote, or -1. A quote with more backslashes than the opening one is part of the value. */
private fun quoteEnd(line: String, from: Int, quote: Quote): Int {
    var slashes = 0
    for (index in from until line.length) {
        if (line[index] == quote.mark && slashes <= quote.depth) return index
        slashes = if (line[index] == '\\') slashes + 1 else 0
    }
    return -1
}

private fun openQuote(line: String): OpenSecret? {
    val depth = line.indexOfFirst { it != '\\' }
    val quote = line.getOrNull(depth)?.takeIf { it == '"' || it == '\'' }?.let { Quote(it, depth) } ?: return null
    return if (quoteEnd(line, depth + 1, quote) < 0) OpenSecret(quote) else null
}

private fun isMessageWord(value: String): Boolean = value.trimEnd('.', ',', ';', ':', '!', ')').lowercase() in messageWords

/** Tabs and line breaks separate words. Other control characters are removed, so they must not join two words here. */
internal fun aiPlainSpaces(raw: String): String = anySpace.replace(raw, " ")

private fun withoutControl(raw: String?): String =
    sanitizeAiServerText(raw?.let(::aiPlainSpaces), Int.MAX_VALUE).orEmpty().replace(KEEP.toString(), "")

/** The secret itself, also when spaces or line breaks were put inside it. */
private fun holdsSplitSecret(text: String, secret: String): Boolean = secret.isNotEmpty() && secret in text.replace(" ", "")

private fun finish(masked: String, length: Int): String? {
    // Give redaction more context than the reply. Close any quote cut by the scan bound so quoted secrets still match.
    val scan = if (masked.length <= SCAN_LENGTH) masked else masked.take(SCAN_LENGTH) + "\"'"
    val named = valueMasks.fold(scan) { value, (pattern, mask) -> pattern.replace(value, mask) }
    val scrubbed = Redact.text(tokenAccount.replace(named, "$1")).replace(KEEP.toString(), "")
    return sanitizeAiServerText(scrubbed, length)
}

/** Clean before redaction to catch labels or secrets split by control characters, and cap only afterwards. */
internal fun aiTaskText(raw: String?, length: Int, secret: String): String? {
    val text = withoutControl(raw?.replace(secret, Redact.MASK)).replace(secret, Redact.MASK)
    if (holdsSplitSecret(text, secret)) return Redact.MASK
    return finish(maskLabelled(text, null).text, length)
}

/** Clean log lines together, because a secret can continue on the next line. */
internal fun aiTaskLogText(raw: List<String>, length: Int, secret: String): List<String> {
    val lines = raw.map { withoutControl(it).replace(secret, Redact.MASK) }
    val hidden = BooleanArray(lines.size) { holdsSplitSecret(lines[it], secret) }
    maskSplitSecret(lines, secret, hidden)
    maskKeyBlocks(lines, hidden)
    var open: OpenSecret? = null
    var openLines = 0
    return lines.mapIndexed { index, line ->
        val result = maskLabelled(line, open)
        openLines = if (open?.quote != null && result.open == open) openLines + 1 else 0
        // One stray quote must not hide the rest of a long log.
        open = result.open.takeIf { openLines < QUOTE_LINE_LIMIT }
        if (hidden[index]) Redact.MASK else finish(result.text, length).orEmpty()
    }
}

private fun maskSplitSecret(lines: List<String>, secret: String, hidden: BooleanArray) {
    if (secret.isEmpty()) return
    val joined = lines.joinToString("")
    val starts = lines.runningFold(0) { at, line -> at + line.length }
    var found = joined.indexOf(secret)
    while (found >= 0) {
        for (index in lines.indices) if (starts[index] < found + secret.length && starts[index + 1] > found) hidden[index] = true
        found = joined.indexOf(secret, found + 1)
    }
}

private fun maskKeyBlocks(lines: List<String>, hidden: BooleanArray) {
    var inKey = false
    for ((index, line) in lines.withIndex()) {
        if (keyBlockStart.containsMatchIn(line)) inKey = true
        if (inKey) hidden[index] = true
        if (keyBlockEnd.containsMatchIn(line)) inKey = false
    }
    // The first line read can already be inside a key block.
    val firstEnd = lines.indexOfFirst(keyBlockEnd::containsMatchIn)
    val firstStart = lines.indexOfFirst(keyBlockStart::containsMatchIn)
    if (firstEnd >= 0 && (firstStart < 0 || firstStart > firstEnd)) for (index in 0..firstEnd) hidden[index] = true
}
