package local.ringleader.core

import java.net.URLDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/*
 * Signing in to Proxmox Datacenter Manager with a user name and a password.
 *
 * PDM shares the path and the form of the Proxmox VE login but answers differently (proxmox-auth-api, src/api/access.rs, wired in
 * proxmox-datacenter-manager, server/src/api/access/mod.rs:41-46): the ticket arrives only in an HttpOnly cookie, and an account with a
 * second factor gets a challenge ticket in the JSON, without NeedTFA and without a cookie. Its form has no `new-format`, and
 * PDM refuses a field it does not know.
 */

internal const val PVE_TICKET_COOKIE = "PVEAuthCookie"
/** The name PDM sets and reads first (server/src/auth/mod.rs, `__Host-` prefix). */
internal const val PDM_TICKET_COOKIE = "__Host-PDMAuthCookie"

internal fun ticketCookieName(kind: String) = if (kind == PDM_KIND) PDM_TICKET_COOKIE else PVE_TICKET_COOKIE

const val PDM_LOGIN_REFUSED = "PDM refused this user name or password. PDM has its own accounts: root@pam uses the PDM server's own " +
    "root password, and a user made in PDM is name@pdm. A disabled user gets the same answer. An OpenID user needs an API token."
const val PDM_CODE_REFUSED = "PDM refused the two-factor code. Enter the current code from your authenticator app, or a recovery key that was not used before."
const val PDM_CODE_UNSUPPORTED = "This PDM account can only be confirmed with a security key, which RingMASTER cannot use. " +
    "Add an authenticator app to the account in PDM, or connect with an API token."

private const val CHALLENGE = "PDM:!tfa!"
private const val TICKET_LIMIT = 8 * 1024

/** What a login answer with status 200 means: a [ticket] to use, or a [challenge] that needs the second factor. */
internal class PdmLogin(val ticket: String?, val challenge: String?) {
    override fun toString() = "PdmLogin(redacted)"
}

/** The Set-Cookie lines of an answer. PDM sends header names in lower case. Only for reading: nothing stores them. */
internal fun setCookieLines(headers: Map<String?, List<String>>): List<String> =
    headers.filterKeys { it.equals("set-cookie", ignoreCase = true) }.values.flatten()

/** Null when the answer holds neither a ticket nor a challenge. A ticket in the JSON is what PDM sent before the cookie. */
internal fun readPdmLogin(data: JsonObject, setCookies: List<String>): PdmLogin? {
    val cookie = setCookies.firstNotNullOfOrNull { line ->
        val pair = line.substringBefore(';')
        pair.substringAfter('=', "").trim().takeIf { pair.substringBefore('=').trim() == PDM_TICKET_COOKIE && isPdmTicket(it) }
    }
    if (cookie != null) return PdmLogin(cookie, null)
    val inBody = (data["ticket"] as? JsonPrimitive)?.contentOrNull ?: return null
    return when {
        isPdmTicket(inBody) -> PdmLogin(inBody, null)
        inBody.startsWith(CHALLENGE) && isPlain(inBody) -> PdmLogin(null, inBody)
        else -> null
    }
}

private fun isPlain(value: String) = value.length <= TICKET_LIMIT && value.all { it.code in 0x20..0x7e }
private fun isPdmTicket(value: String) = value.startsWith("PDM:") && !value.startsWith(CHALLENGE) && isPlain(value) && ' ' !in value

/**
 * False only when the challenge lists its second factors and none of them is a code a person can type. The list is JSON inside the
 * ticket with its colons percent-encoded (proxmox-tfa, src/api/mod.rs, TfaChallenge: `totp`, `recovery`, `webauthn`, `yubico`).
 */
internal fun acceptsTypedCode(challenge: String): Boolean {
    val text = challenge.removePrefix(CHALLENGE).substringBefore(':').replace("+", "%2B")
    val offered = runCatching { serverJson(URLDecoder.decode(text, Charsets.UTF_8)) as JsonObject }.getOrNull() ?: return true
    if (listOf("totp", "recovery", "webauthn", "u2f", "yubico").none { it in offered }) return true
    return (offered["totp"] as? JsonPrimitive)?.booleanOrNull == true || "recovery" in offered
}
