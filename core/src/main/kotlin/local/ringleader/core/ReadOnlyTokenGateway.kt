package local.ringleader.core

import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Proves that a connection's API token holds only read-only audit privileges by making a single
 * `GET /api2/json/access/permissions` request through the app's existing pinned transport.
 */
interface ReadOnlyTokenGateway {
    suspend fun check(connection: Connection): ReadOnlyTokenCheck
}

/**
 * Live implementation for both direct Proxmox VE and PDM connections.
 * Password sign-ins are refused before any network request. Any network, certificate, sign-in, 404,
 * or other HTTP failure returns [ReadOnlyTokenCheck.CouldNotCheck] and never counts as read-only.
 */
class LiveReadOnlyTokenGateway(
    connectTimeoutMs: Int = 10_000,
    readTimeoutMs: Int = 20_000,
) : ReadOnlyTokenGateway {
    private val http = ProxmoxTransport(connectTimeoutMs, readTimeoutMs)
    private val detached = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun check(connection: Connection): ReadOnlyTokenCheck {
        if (connection.passwordLogin) return ReadOnlyTokenCheck.PasswordLoginNotAllowed
        // This transport cannot be interrupted while a server stalls, so a cancelled caller leaves at once and the
        // single read runs out its own short timeout with nobody waiting for the answer.
        val reading = detached.async { checkBlocking(connection) }
        return try {
            reading.await()
        } finally {
            reading.cancel()
        }
    }

    fun checkBlocking(connection: Connection): ReadOnlyTokenCheck {
        if (connection.passwordLogin) return ReadOnlyTokenCheck.PasswordLoginNotAllowed
        val body = try {
            readPermissionsBody(connection)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AnswerRefusedException) {
            return ReadOnlyPermissionsVerdict.InvalidAnswer
        } catch (e: SessionExpiredException) {
            return ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.SignIn, TOKEN_CHECK_SIGN_IN_REFUSED)
        } catch (e: LoginRefusedException) {
            return ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.SignIn, TOKEN_CHECK_SIGN_IN_REFUSED)
        } catch (e: GuestPermissionException) {
            return ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.PermissionDenied, TOKEN_CHECK_PERMISSION_DENIED)
        } catch (e: SSLException) {
            return mapSslFailure(e, connection.knownSpki)
        } catch (e: IOException) {
            return mapIoFailure(e, connection.knownSpki)
        } catch (e: IllegalStateException) {
            return mapStateFailure(e)
        } catch (e: IllegalArgumentException) {
            return ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.HttpError, TOKEN_CHECK_INVALID_SETTINGS)
        }
        return checkReadOnlyPermissions(body, connection.kind)
    }

    private fun readPermissionsBody(connection: Connection): String = when (connection.kind) {
        DIRECT_PVE_KIND -> http.direct(
            connection,
            PERMISSIONS_PATH,
            missing = PERMISSIONS_NOT_FOUND,
            badRequest = PERMISSIONS_REFUSED,
        )
        PDM_KIND -> connection.withSecret { secret ->
            val span = Trace.begin(
                TraceSource.PdmApi,
                "GET $PERMISSIONS_PATH",
                mapOf("url" to Redact.url(connection.address + PERMISSIONS_PATH)),
            )
            try {
                http.pdm(connection.address, connection.tokenId, secret, connection.fingerprint, PERMISSIONS_PATH)
                    .also { span.end(status = 200, bytesIn = it.toByteArray(Charsets.UTF_8).size.toLong()) }
            } catch (e: Throwable) {
                span.end(error = e)
                throw e
            }
        }
        else -> throw IllegalArgumentException("Choose a direct Proxmox VE or PDM connection.")
    }

    private fun mapSslFailure(error: SSLException, knownSpki: String?): ReadOnlyTokenCheck.CouldNotCheck {
        val failure = networkFailure(error, knownSpki)
        val reason = if (failure == null || failure.certificate) {
            ReadOnlyCheckFailure.Certificate
        } else {
            ReadOnlyCheckFailure.Network
        }
        return ReadOnlyTokenCheck.CouldNotCheck(reason, failure?.sentence ?: CERTIFICATE_ERROR)
    }

    private fun mapIoFailure(error: IOException, knownSpki: String?): ReadOnlyTokenCheck.CouldNotCheck {
        val failure = networkFailure(error, knownSpki)
        val reason = if (failure?.certificate == true) {
            ReadOnlyCheckFailure.Certificate
        } else {
            ReadOnlyCheckFailure.Network
        }
        return ReadOnlyTokenCheck.CouldNotCheck(reason, failure?.sentence ?: TOKEN_CHECK_UNREACHABLE)
    }

    private fun mapStateFailure(error: IllegalStateException): ReadOnlyTokenCheck.CouldNotCheck {
        val msg = error.message.orEmpty()
        return when {
            msg == "This connection is closed." ->
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.Closed, TOKEN_CHECK_CLOSED)
            msg == PERMISSIONS_NOT_FOUND || msg == "The PDM read returned HTTP 404." ->
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.NotSupported, TOKEN_CHECK_NOT_SUPPORTED)
            msg.startsWith("The server redirected") ->
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.HttpError, TOKEN_CHECK_REDIRECTED)
            else ->
                ReadOnlyTokenCheck.CouldNotCheck(ReadOnlyCheckFailure.HttpError, TOKEN_CHECK_HTTP_ERROR)
        }
    }
}
