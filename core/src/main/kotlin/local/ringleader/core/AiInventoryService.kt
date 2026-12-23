package local.ringleader.core

import java.io.IOException
import java.time.Instant
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.apache.hc.core5.http.HttpException

/**
 * Live cancellable AI inventory service over RingMASTER's existing pinned one-shot TLS transport ([storageWire]).
 * Issues only GET requests for the exact paths needed, stops promptly on coroutine cancellation by closing the
 * active socket, and maps every failure into the fixed [AiInventoryFailure] set without exposing exception text,
 * URLs, secrets, or token IDs.
 */
class LiveAiInventoryService(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 20_000,
    private val clock: () -> Instant = Instant::now,
) : AiInventoryService {
    init {
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "Timeouts must be positive." }
    }

    override suspend fun nodes(connection: Connection): AiInventoryResult<AiNodeList> = runSafe {
        val snapshot = AiVisibility(connection.hiddenFromAi).resources(readResources(connection))
        buildAiNodeList(snapshot)
    }

    override suspend fun guests(
        connection: Connection,
        filters: AiGuestFilters,
    ): AiInventoryResult<AiGuestList> = runSafe {
        val snapshot = AiVisibility(connection.hiddenFromAi).resources(readResources(connection))
        buildAiGuestList(snapshot, filters)
    }

    override suspend fun nodeStatus(
        connection: Connection,
        node: String,
        remote: String?,
    ): AiInventoryResult<AiNodeDetail> = runSafe {
        val validNode = aiValidNodeNameOrNull(node) ?: throw AiRequestRefusedException()
        val visibility = AiVisibility(connection.hiddenFromAi)
        val statusPath = when (connection.kind) {
            DIRECT_PVE_KIND -> {
                if (remote != null) throw AiRequestRefusedException()
                aiPveNodeStatusPath(validNode) ?: throw AiRequestRefusedException()
            }
            PDM_KIND -> {
                val validRemote = remote?.let(::aiValidPdmRemoteOrNull) ?: throw AiRequestRefusedException()
                aiPdmNodeStatusPath(validRemote, validNode) ?: throw AiRequestRefusedException()
            }
            else -> throw AiRequestRefusedException()
        }
        // A hidden item is refused only after this read, exactly like one that does not exist.
        val snapshot = visibility.resources(readResources(connection))
        if (remote != null && remote in snapshot.missingRemotes) {
            throw AiUnreachableException()
        }
        val recorded = snapshot.nodes.singleOrNull { it.summary.name == validNode && it.summary.remote == remote }
            ?: throw AiNotFoundException()
        if (recorded.summary.online != true) {
            return@runSafe recordedNodeDetail(recorded)
        }
        val body = fetchGet(connection, statusPath)
        parseAiNodeStatus(body, validNode, remote)
    }

    override suspend fun guestStatus(
        connection: Connection,
        kind: AiGuestKind,
        vmid: Int,
        node: String,
        remote: String?,
    ): AiInventoryResult<AiGuestDetail> = runSafe {
        if (vmid !in AI_VMID_MIN..AI_VMID_MAX) throw AiRequestRefusedException()
        val validNode = aiValidNodeNameOrNull(node) ?: throw AiRequestRefusedException()
        val visibility = AiVisibility(connection.hiddenFromAi)
        val statusPath = when (connection.kind) {
            DIRECT_PVE_KIND -> {
                if (remote != null) throw AiRequestRefusedException()
                aiPveGuestStatusPath(kind, vmid, validNode) ?: throw AiRequestRefusedException()
            }
            PDM_KIND -> {
                val validRemote = remote?.let(::aiValidPdmRemoteOrNull) ?: throw AiRequestRefusedException()
                aiPdmGuestStatusPath(validRemote, kind, vmid, validNode) ?: throw AiRequestRefusedException()
            }
            else -> throw AiRequestRefusedException()
        }
        // A hidden item is refused only after this read, exactly like one that does not exist.
        val snapshot = visibility.resources(readResources(connection))
        if (remote != null && remote in snapshot.missingRemotes) {
            throw AiUnreachableException()
        }
        val listed = snapshot.guests.singleOrNull {
            it.remote == remote && it.kind == kind && it.vmid == vmid && it.node == validNode
        } ?: throw AiNotFoundException()
        val body = fetchGet(connection, statusPath)
        val detail = parseAiGuestStatus(body, kind, vmid, validNode, remote, listed)
        detail.copy(name = visibility.maskName(remote, detail.name))
    }

    override suspend fun checkReachability(connection: Connection): AiInventoryResult<Unit> = runSafe {
        when (connection.kind) {
            DIRECT_PVE_KIND, PDM_KIND -> parseAiVersionCheck(fetchGet(connection, PVE_VERSION_PATH, allowVersion = true))
            else -> throw AiRequestRefusedException()
        }
    }

    override suspend fun storage(
        connection: Connection,
        filters: AiStorageFilters,
    ): AiInventoryResult<AiStorageList> = runSafe {
        val visibility = AiVisibility(connection.hiddenFromAi)
        val snapshot = readStorageResources(connection, visibility)
        visibility.storageText(buildAiStorageList(snapshot, filters))
    }

    private suspend fun readResources(connection: Connection): AiResourceSnapshot = when (connection.kind) {
        DIRECT_PVE_KIND -> parseAiPveResources(fetchGet(connection, AI_PVE_RESOURCES_PATH))
        PDM_KIND -> parseAiPdmResources(fetchGet(connection, AI_PDM_RESOURCES_PATH))
        else -> throw AiRequestRefusedException()
    }

    private suspend fun readStorageResources(connection: Connection, visibility: AiVisibility): AiStorageSnapshot {
        val snapshot = when (connection.kind) {
            DIRECT_PVE_KIND -> fetchGet(connection, AI_PVE_RESOURCES_PATH).let { body ->
                if (visibility.restricted) visibility.indexGuests(parseAiPveResources(body, skipMalformed = true))
                parseAiPveStorage(body)
            }
            PDM_KIND -> fetchGet(connection, AI_PDM_RESOURCES_PATH).let { body ->
                if (visibility.restricted) visibility.indexGuests(parseAiPdmResources(body, skipMalformed = true))
                parseAiPdmStorage(body)
            }
            else -> throw AiRequestRefusedException()
        }
        return visibility.storage(snapshot)
    }

    internal suspend fun <T> runSafe(block: suspend () -> T): AiInventoryResult<T> {
        currentCoroutineContext().ensureActive()
        return try {
            AiInventoryResult.Ok(block(), clock())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: AiNotFoundException) {
            AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, clock())
        } catch (error: AiIdentityMismatchException) {
            AiInventoryResult.Failed(AiInventoryFailure.NOT_FOUND, clock())
        } catch (error: AiRequestRefusedException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock())
        } catch (error: AiUnreachableException) {
            AiInventoryResult.Failed(AiInventoryFailure.SERVER_UNREACHABLE, clock())
        } catch (error: AiParseException) {
            AiInventoryResult.Failed(AiInventoryFailure.ANSWER_NOT_UNDERSTOOD, clock())
        } catch (error: AnswerRefusedException) {
            AiInventoryResult.Failed(AiInventoryFailure.ANSWER_NOT_UNDERSTOOD, clock())
        } catch (error: HttpException) {
            AiInventoryResult.Failed(AiInventoryFailure.ANSWER_NOT_UNDERSTOOD, clock())
        } catch (error: SessionExpiredException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock())
        } catch (error: GuestPermissionException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock())
        } catch (error: SSLException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock(), certificateProblem = true)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            val certificate = networkFailure(error)?.certificate == true
            val failure = if (certificate) {
                AiInventoryFailure.REFUSED
            } else {
                AiInventoryFailure.SERVER_UNREACHABLE
            }
            AiInventoryResult.Failed(failure, clock(), certificateProblem = certificate)
        } catch (error: IllegalArgumentException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock())
        } catch (error: IllegalStateException) {
            AiInventoryResult.Failed(AiInventoryFailure.REFUSED, clock())
        }
    }

    internal suspend fun fetchGet(connection: Connection, path: String, allowVersion: Boolean = false): String {
        if (connection.passwordLogin) throw AiRequestRefusedException()
        validateReadPath(connection.kind, path, allowVersion)
        val cancel = UploadCancel()
        return try {
            coroutineScope {
                val watcher = launch(Dispatchers.Unconfined) {
                    try {
                        awaitCancellation()
                    } finally {
                        runCatching { cancel.cancel() }
                    }
                }
                try {
                    runInterruptible(Dispatchers.IO) {
                        cancel.check()
                        executeGet(connection, path, cancel)
                    }
                } finally {
                    watcher.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: java.util.concurrent.CancellationException) {
            currentCoroutineContext().ensureActive()
            throw CancellationException("AI inventory request cancelled.", cancelled)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        }
    }

    private fun validateReadPath(kind: String, path: String, allowVersion: Boolean) {
        if (allowVersion && path == PVE_VERSION_PATH && (kind == DIRECT_PVE_KIND || kind == PDM_KIND)) return
        when (kind) {
            DIRECT_PVE_KIND -> {
                if (isForbiddenNodeRead(path)) throw AiRequestRefusedException()
                if (path != AI_PVE_RESOURCES_PATH &&
                    !pveNodeStatusRoute.matches(path) &&
                    !pveGuestStatusRoute.matches(path) &&
                    !isAiPveTaskReadPath(path)
                ) {
                    throw AiRequestRefusedException()
                }
            }
            PDM_KIND -> {
                if (path != AI_PDM_RESOURCES_PATH && !isAllowedPdmReadPath(path) && !isAiPdmTaskReadPath(path)) {
                    throw AiRequestRefusedException()
                }
                if (path == "/api2/json/version" || path == "/api2/json/remotes/remote" || path == PERMISSIONS_PATH) {
                    throw AiRequestRefusedException()
                }
            }
            else -> throw AiRequestRefusedException()
        }
    }

    private fun executeGet(connection: Connection, path: String, cancel: UploadCancel): String =
        connection.withSecret { secret ->
            val auth = authorizationHeader(connection.kind, connection.tokenId, secret)
            val origin = serverOrigin(connection.address)
            pinnedSslContext(connection.fingerprint)
            val traceSource = if (connection.kind == PDM_KIND) TraceSource.PdmApi else TraceSource.PveApi
            val taskLogRead = aiTaskTracePath(path) != null
            val span = Trace.begin(
                traceSource,
                "AI read",
                mapOf("url" to Redact.url(connection.address)),
            )
            var statusCode: Int? = null
            var bytesIn: Long? = null
            var failure: Throwable? = null
            try {
                val (code, body) = try {
                    storageWire(
                        origin = origin,
                        fingerprint = connection.fingerprint,
                        path = path,
                        method = "GET",
                        headers = mapOf("Authorization" to auth),
                        contentType = null,
                        length = null,
                        write = null,
                        connectTimeoutMs = connectTimeoutMs,
                        readTimeoutMs = readTimeoutMs,
                        cancel = cancel,
                        beforeHeaders = { cancel.check() },
                    ) { code, stream ->
                        statusCode = code
                        if (code == 200) {
                            val text = readAnswer(stream, if (taskLogRead) AI_TASK_LOG_BYTES else answerLimit(path))
                            bytesIn = text.toByteArray(Charsets.UTF_8).size.toLong()
                            code to text
                        } else {
                            code to null
                        }
                    }
                } catch (error: AnswerRefusedException) {
                    throw error
                } catch (error: IllegalStateException) {
                    throw AiParseException().apply { initCause(error) }
                }
                when (code) {
                    200 -> body ?: throw AiParseException()
                    401 -> throw SessionExpiredException()
                    403 -> throw GuestPermissionException()
                    400, in 300..399 -> throw AiRequestRefusedException()
                    404 -> throw AiNotFoundException()
                    in 500..599 -> throw AiUnreachableException()
                    else -> throw AiUnreachableException()
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                span.end(
                    status = statusCode,
                    bytesIn = bytesIn.takeUnless { connection.hasAiHiddenItems },
                    error = failure?.let { IOException("AI read failed.") },
                )
            }
        }

    private companion object {
        val pveNodeStatusRoute = Regex(
            "^/api2/json/nodes/[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?/status\\z",
        )
        val pveGuestStatusRoute = Regex(
            "^/api2/json/nodes/[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?/(qemu|lxc)/[1-9][0-9]{2,8}/status/current\\z",
        )
    }
}

internal class AiNotFoundException : IllegalStateException("Not found")
internal class AiRequestRefusedException : IllegalStateException("Refused")
internal class AiUnreachableException : IllegalStateException("Unreachable")
