package local.ringleader.core

/**
 * Authorization value for one connection kind.
 * Direct PVE separates the secret with `=`, PDM with `:`. PDM also percent-decodes the secret (never the ID), see [pdmHeaderSecret].
 */
fun authorizationHeader(kind: String, tokenId: String, secret: String): String {
    require(kind == DIRECT_PVE_KIND || kind == PDM_KIND) { "Choose a direct Proxmox VE or PDM connection." }
    require(tokenId.matches(tokenIdPattern)) { "Use a token ID in user@realm!token form." }
    requireSecret(secret, password = false)
    if (kind == PDM_KIND) require(!tokenId.contains(':')) { "A PDM token ID cannot contain a colon." }
    return when (kind) {
        DIRECT_PVE_KIND -> "PVEAPIToken=$tokenId=$secret"
        else -> "PDMAPIToken=$tokenId:${pdmHeaderSecret(secret)}"
    }
}

/**
 * PDM splits the header at the first `:` and percent-decodes what follows (proxmox-auth-api, src/api/mod.rs:180-199). A `%` and
 * anything that is not a visible ASCII character are therefore encoded; `=` and `:` stay as they are.
 * Nothing is dropped: a space that came with the copy is sent, and the form warns about it ([secretPasteWarning]).
 */
private fun pdmHeaderSecret(secret: String): String = buildString {
    for (byte in secret.toByteArray(Charsets.UTF_8)) {
        val code = byte.toInt() and 0xff
        if (code in 0x21..0x7e && code != '%'.code) append(code.toChar()) else append("%%%02X".format(code))
    }
}
