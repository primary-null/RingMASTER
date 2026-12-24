package local.ringleader.core

/**
 * Strict read-only API token check for MCP sharing.
 *
 * Unlike [parsePermissions], which skips unknown names for UI display, this parser refuses anything it cannot prove
 * is a read-only audit privilege: any unknown name, wrong JSON shape, duplicate key, unexpected flag type, oversized
 * body, or empty permission map is a refusal.
 */

/** Privileges allowed on a shared direct Proxmox VE API token. */
val PVE_READ_ONLY_PRIVILEGES: Set<String> = setOf(
    "VM.Audit",
    "Sys.Audit",
    "Datastore.Audit",
    "SDN.Audit",
    "Pool.Audit",
    "Mapping.Audit",
    "VM.GuestAgent.Audit",
)

/** Privileges allowed on a shared Proxmox Datacenter Manager API token. */
val PDM_READ_ONLY_PRIVILEGES: Set<String> = setOf(
    "System.Audit",
    "Resource.Audit",
    "Access.Audit",
)

const val READ_ONLY_PERMISSIONS_MAX_BYTES: Int = ANSWER_LIMIT_LARGE
const val READ_ONLY_MAX_PATHS: Int = 50_000
const val READ_ONLY_MAX_PRIVILEGES_PER_PATH: Int = 256
const val READ_ONLY_MAX_OFFENDING_NAMES: Int = 5
const val READ_ONLY_MAX_PRIVILEGE_LENGTH: Int = 64

private const val MAX_PATH_LENGTH = 512
private const val MAX_KEY_LENGTH = 1024
private const val MAX_TRACKED_OFFENDING = 1024

const val TOKEN_CHECK_READ_ONLY = "This API token has only read-only audit permissions."
const val TOKEN_CHECK_NO_PERMISSIONS = "This API token has no permissions on the server."
const val TOKEN_CHECK_INVALID_ANSWER = "The server's permission list could not be understood."
const val TOKEN_CHECK_PASSWORD_NOT_ALLOWED = "Only API tokens can be shared, not password sign-ins."
const val TOKEN_CHECK_SIGN_IN_REFUSED = "The server refused this API token."
const val TOKEN_CHECK_PERMISSION_DENIED = "The server refused to report this API token's permissions."
const val TOKEN_CHECK_NOT_SUPPORTED = "The server does not support checking API token permissions."
const val TOKEN_CHECK_REDIRECTED = "The server redirected the permission check instead of answering directly."
const val TOKEN_CHECK_HTTP_ERROR = "The server returned an error while checking API token permissions."
const val TOKEN_CHECK_UNREACHABLE = "The server could not be reached to check this API token's permissions."
const val TOKEN_CHECK_CLOSED = "This connection is closed, so the API token could not be checked."
const val TOKEN_CHECK_INVALID_SETTINGS = "The connection settings could not be used to check this API token."

/** Why the server's permissions could not be checked over the network. */
enum class ReadOnlyCheckFailure {
    Certificate,
    Network,
    SignIn,
    PermissionDenied,
    NotSupported,
    HttpError,
    Closed,
}

/**
 * Outcome of proving that a connection's API token is strictly read-only.
 * Only [ReadOnlyPermissionsVerdict.ReadOnly] qualifies; every other outcome is a refusal.
 */
sealed interface ReadOnlyTokenCheck {
    val allowed: Boolean get() = this is ReadOnlyPermissionsVerdict.ReadOnly
    val summary: String

    /** Refused before any request because password sign-ins cannot be shared. */
    data object PasswordLoginNotAllowed : ReadOnlyTokenCheck {
        override val summary: String = TOKEN_CHECK_PASSWORD_NOT_ALLOWED
    }

    /** Network, certificate, sign-in, 404, or other HTTP failure. Never counts as read-only. */
    data class CouldNotCheck(
        val reason: ReadOnlyCheckFailure,
        override val summary: String,
    ) : ReadOnlyTokenCheck
}

/** Pure verdict from evaluating a `GET /api2/json/access/permissions` body. */
sealed interface ReadOnlyPermissionsVerdict : ReadOnlyTokenCheck {
    data object ReadOnly : ReadOnlyPermissionsVerdict {
        override val summary: String = TOKEN_CHECK_READ_ONLY
    }

    data object NoPermissions : ReadOnlyPermissionsVerdict {
        override val summary: String = TOKEN_CHECK_NO_PERMISSIONS
    }

    /**
     * At least one privilege on at least one path is outside the read-only allow-list.
     * [privileges] carries up to [READ_ONLY_MAX_OFFENDING_NAMES] bounded names for the setup screen;
     * [omitted] is how many additional distinct offending names were left out.
     */
    data class ExcessPrivileges(
        val privileges: List<String>,
        val omitted: Int = 0,
    ) : ReadOnlyPermissionsVerdict {
        init {
            require(privileges.isNotEmpty() && privileges.size <= READ_ONLY_MAX_OFFENDING_NAMES) {
                "Offending privilege list must contain 1 to $READ_ONLY_MAX_OFFENDING_NAMES entries."
            }
            require(privileges.all { it.isNotEmpty() && it.length <= READ_ONLY_MAX_PRIVILEGE_LENGTH && it.all { c -> c in '!'..'~' } }) {
                "Offending privilege names must be bounded printable ASCII."
            }
            require(omitted >= 0) { "Omitted privilege count cannot be negative." }
        }

        override val summary: String
            get() = if (omitted > 0) {
                "This API token can do more than read (${privileges.joinToString(", ")}, and $omitted more)."
            } else {
                "This API token can do more than read (${privileges.joinToString(", ")})."
            }
    }

    data object InvalidAnswer : ReadOnlyPermissionsVerdict {
        override val summary: String = TOKEN_CHECK_INVALID_ANSWER
    }
}

/** Plain one-sentence text for any check outcome, with no secret, token ID, or URL. */
fun readOnlyTokenMessage(result: ReadOnlyTokenCheck): String = result.summary

/**
 * Evaluates a raw `GET /api2/json/access/permissions` body for [kind] ([DIRECT_PVE_KIND] or [PDM_KIND]).
 * Every privilege on every path must be in that kind's read-only set, regardless of its propagate flag.
 */
fun checkReadOnlyPermissions(body: String, kind: String): ReadOnlyPermissionsVerdict {
    val allowed = when (kind) {
        DIRECT_PVE_KIND -> PVE_READ_ONLY_PRIVILEGES
        PDM_KIND -> PDM_READ_ONLY_PRIVILEGES
        else -> return ReadOnlyPermissionsVerdict.InvalidAnswer
    }
    if (body.isEmpty() || utf8LengthExceeds(body, READ_ONLY_PERMISSIONS_MAX_BYTES)) {
        return ReadOnlyPermissionsVerdict.InvalidAnswer
    }
    return StrictPermissionsReader(body, allowed).evaluate()
}

private fun utf8LengthExceeds(text: String, maxBytes: Int): Boolean {
    if (text.length > maxBytes) return true
    if (text.length.toLong() * 3L <= maxBytes.toLong()) return false
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        val code = ch.code
        bytes += when {
            code <= 0x7F -> 1
            code <= 0x7FF -> 2
            ch.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                i++
                4
            }
            else -> 3
        }
        if (bytes > maxBytes) return true
        i++
    }
    return false
}

private fun isValidAclPath(path: String): Boolean {
    if (path.isEmpty() || !path.startsWith('/')) return false
    return path.none { it.isISOControl() || it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }
}

private fun isValidPrivilegeKey(name: String): Boolean =
    name.isNotEmpty() && name.all { it in '!'..'~' }

private fun boundPrivilegeName(name: String): String =
    if (name.length <= READ_ONLY_MAX_PRIVILEGE_LENGTH) name
    else name.take(READ_ONLY_MAX_PRIVILEGE_LENGTH - 3) + "..."

/**
 * Single-pass RFC 8259 parser for `{"data": { "<path>": { "<privilege>": 0|1|true|false } }}`, where 0 and 1 may be quoted.
 * Rejects duplicate keys at every object level (after string unescaping), extra top-level keys,
 * unexpected flag types, trailing tokens, non-JSON whitespace, and path/privilege count overflows.
 */
private class StrictPermissionsReader(
    private val text: String,
    private val allowed: Set<String>,
) {
    private var pos = 0
    private var totalPrivileges = 0
    private val offending = LinkedHashSet<String>()
    private var overflowOffending = 0

    fun evaluate(): ReadOnlyPermissionsVerdict {
        skipWs()
        if (!consume('{')) return ReadOnlyPermissionsVerdict.InvalidAnswer
        skipWs()
        if (peek() == '}') return ReadOnlyPermissionsVerdict.InvalidAnswer

        var sawData = false
        val rootKeys = HashSet<String>()
        while (true) {
            skipWs()
            val key = readString(MAX_KEY_LENGTH) ?: return ReadOnlyPermissionsVerdict.InvalidAnswer
            if (!rootKeys.add(key) || key != "data") return ReadOnlyPermissionsVerdict.InvalidAnswer
            skipWs()
            if (!consume(':')) return ReadOnlyPermissionsVerdict.InvalidAnswer
            skipWs()
            if (!readDataObject()) return ReadOnlyPermissionsVerdict.InvalidAnswer
            sawData = true
            skipWs()
            when {
                consume('}') -> break
                consume(',') -> continue
                else -> return ReadOnlyPermissionsVerdict.InvalidAnswer
            }
        }
        skipWs()
        if (pos != text.length || !sawData) return ReadOnlyPermissionsVerdict.InvalidAnswer
        if (totalPrivileges == 0) return ReadOnlyPermissionsVerdict.NoPermissions
        if (offending.isNotEmpty()) {
            val sorted = offending.sorted()
            val shown = sorted.take(READ_ONLY_MAX_OFFENDING_NAMES).map(::boundPrivilegeName)
            val omitted = (sorted.size - shown.size) + overflowOffending
            return ReadOnlyPermissionsVerdict.ExcessPrivileges(shown, omitted)
        }
        return ReadOnlyPermissionsVerdict.ReadOnly
    }

    private fun readDataObject(): Boolean {
        if (!consume('{')) return false
        skipWs()
        if (consume('}')) return true
        val paths = HashSet<String>()
        while (true) {
            skipWs()
            val path = readString(MAX_PATH_LENGTH) ?: return false
            if (!isValidAclPath(path) || !paths.add(path)) return false
            if (paths.size > READ_ONLY_MAX_PATHS) return false
            skipWs()
            if (!consume(':')) return false
            skipWs()
            if (!readPrivilegeObject()) return false
            skipWs()
            when {
                consume('}') -> return true
                consume(',') -> continue
                else -> return false
            }
        }
    }

    private fun readPrivilegeObject(): Boolean {
        if (!consume('{')) return false
        skipWs()
        if (consume('}')) return true
        val seen = HashSet<String>()
        while (true) {
            skipWs()
            val privilege = readString(MAX_KEY_LENGTH) ?: return false
            if (!isValidPrivilegeKey(privilege) || !seen.add(privilege)) return false
            if (seen.size > READ_ONLY_MAX_PRIVILEGES_PER_PATH) return false
            skipWs()
            if (!consume(':')) return false
            skipWs()
            if (!readPropagateFlag()) return false
            totalPrivileges++
            if (privilege !in allowed) recordOffending(privilege)
            skipWs()
            when {
                consume('}') -> return true
                consume(',') -> continue
                else -> return false
            }
        }
    }

    private fun recordOffending(privilege: String) {
        if (privilege in offending) return
        if (offending.size < MAX_TRACKED_OFFENDING) {
            offending.add(privilege)
        } else {
            overflowOffending++
        }
    }

    /** The flag never decides the verdict. Proxmox VE is Perl, so 0 and 1 can also arrive as text, and false as "". */
    private fun readPropagateFlag(): Boolean {
        if (pos >= text.length) return false
        return when (text[pos]) {
            't' -> consumeLiteral("true")
            'f' -> consumeLiteral("false")
            '"' -> readString(1) in setOf("", "0", "1")
            '0', '1' -> {
                pos++
                pos >= text.length || isValueDelimiter(text[pos])
            }
            else -> false
        }
    }

    private fun isValueDelimiter(c: Char): Boolean =
        c == ',' || c == '}' || c == ' ' || c == '\t' || c == '\n' || c == '\r'

    private fun readString(maxLength: Int): String? {
        if (!consume('"')) return null
        val out = StringBuilder()
        while (pos < text.length) {
            val ch = text[pos++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> {
                    if (pos >= text.length) return null
                    val decoded = when (val esc = text[pos++]) {
                        '"', '\\', '/' -> esc
                        'b' -> '\b'
                        'f' -> '\u000C'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> readHexChar() ?: return null
                        else -> return null
                    }
                    if (decoded.isHighSurrogate()) {
                        if (pos + 2 > text.length || text[pos] != '\\' || text[pos + 1] != 'u') return null
                        pos += 2
                        val low = readHexChar() ?: return null
                        if (!low.isLowSurrogate() || out.length + 2 > maxLength) return null
                        out.append(decoded).append(low)
                    } else if (decoded.isLowSurrogate() || out.length >= maxLength) {
                        return null
                    } else {
                        out.append(decoded)
                    }
                }
                ch.code < 0x20 -> return null
                ch.isHighSurrogate() -> {
                    if (pos >= text.length || !text[pos].isLowSurrogate() || out.length + 2 > maxLength) return null
                    out.append(ch).append(text[pos++])
                }
                ch.isLowSurrogate() || out.length >= maxLength -> return null
                else -> out.append(ch)
            }
        }
        return null
    }

    private fun readHexChar(): Char? {
        if (pos + 4 > text.length) return null
        var value = 0
        repeat(4) {
            val digit = hexDigit(text[pos++])
            if (digit < 0) return null
            value = (value shl 4) or digit
        }
        return value.toChar()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun skipWs() {
        while (pos < text.length) {
            when (text[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    private fun peek(): Char? = if (pos < text.length) text[pos] else null

    private fun consume(expected: Char): Boolean {
        if (pos >= text.length || text[pos] != expected) return false
        pos++
        return true
    }

    private fun consumeLiteral(word: String): Boolean {
        if (!text.startsWith(word, pos)) return false
        pos += word.length
        return true
    }
}
