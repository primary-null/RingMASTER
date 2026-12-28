package local.ringleader.core

/** PDM answers 401 "authentication failed" for every one of these causes, so the text names them all. */
const val PDM_TOKEN_REFUSED = "PDM did not accept this API token. Check the token ID and secret, and use a token made in PDM: one from " +
    "Proxmox VE does not work here. In PDM, the token and its user must both be enabled and not expired."

const val PDM_READ_TIMEOUT = "PDM did not answer for its servers in time. One of them may be offline."

private const val NO_ACCESS = "PDM accepted this sign-in, but it has no permission to see resources. The missing permission is Resource.Audit. " +
    "In PDM, open Configuration > Access Control > Permissions and choose Add > "
private const val GRANT = "path /resource, role Auditor, Propagate on."

const val PDM_TOKEN_NO_ACCESS = "${NO_ACCESS}Token Permission: $GRANT The token's user needs the same permission, unless it is root@pam."

/** The sign-in worked, but its account may not see any resource. New PDM users and tokens start with no permissions at all. */
class PdmPermissionException(passwordLogin: Boolean) : IllegalStateException(
    if (passwordLogin) "${NO_ACCESS}User Permission: $GRANT" else PDM_TOKEN_NO_ACCESS,
)

/** Said before a token is used: without this step PDM accepts the token and then shows it nothing. */
const val PDM_TOKEN_HINT = "PDM gives a new token no access, not even one of root@pam. Add a Token Permission for it in PDM (path /resource, " +
    "role Auditor), or choose Password: root@pam needs no setup."

/**
 * The Connect form for the same PDM with a password, when an API token was refused or may see nothing. Null for any other failure.
 * The user is the token's own; the form still shows it and asks for the password.
 */
fun pdmPasswordInstead(state: WorkspaceState): ManualForm? {
    if (!connectionFailed(state) || (state.error != PDM_TOKEN_NO_ACCESS && state.error != PDM_TOKEN_REFUSED)) return null
    val address = state.failedAddress.ifEmpty { state.address }.ifEmpty { return null }
    return ManualForm(address, tokenId = state.account, user = passwordUserAfterSwitch(state.account), kind = PDM_KIND)
}

/** True for the refusals where the account itself was not accepted, so the window can say it was the sign-in. */
fun isPdmSignInRefusal(message: String?) =
    message == PDM_TOKEN_REFUSED || message == PDM_LOGIN_REFUSED || message == PDM_CODE_REFUSED || message == PDM_CODE_UNSUPPORTED

/**
 * Whether the account can see resources somewhere: Resource.Audit on `/`, `/resource` or below, passed on to what is under it.
 * PDM lists its permissions as path, privilege and the propagate flag (server/src/api/access/mod.rs:203-304).
 */
internal fun seesPdmResources(permissions: PermissionDump): Boolean = permissions.paths.any { (path, privileges) ->
    (path == "/" || path == "/resource" || path.startsWith("/resource/")) && privileges["Resource.Audit"] == true
}
