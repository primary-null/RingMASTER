package local.ringleader.core.backups

import java.io.IOException
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.ringleader.core.AI_BACKUP_LOG_LINES
import local.ringleader.core.AI_BACKUP_SCHEDULE_PATH
import local.ringleader.core.AI_TASK_LOG_BYTES
import local.ringleader.core.AiBackupJobEnd
import local.ringleader.core.AiParseException
import local.ringleader.core.AiServerTask
import local.ringleader.core.AiTaskOutcome
import local.ringleader.core.AnswerRefusedException
import local.ringleader.core.Connection
import local.ringleader.core.DIRECT_PVE_KIND
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.LoginRefusedException
import local.ringleader.core.PERMISSIONS_PATH
import local.ringleader.core.ProxmoxTransport
import local.ringleader.core.SessionExpiredException
import local.ringleader.core.StorageRejected
import local.ringleader.core.TwoFactorRequiredException
import local.ringleader.core.UploadCancel
import local.ringleader.core.aiNodeAuditPath
import local.ringleader.core.aiPveTasksPath
import local.ringleader.core.aiValidNodeNameOrNull
import local.ringleader.core.authorizationHeader
import local.ringleader.core.effectivePrivileges
import local.ringleader.core.parseAiBackupJobLog
import local.ringleader.core.parseAiLogPage
import local.ringleader.core.parseAiNodeAudit
import local.ringleader.core.parseAiTaskPage
import local.ringleader.core.parseAiUnscheduled
import local.ringleader.core.parsePermissions
import local.ringleader.core.readAnswer
import local.ringleader.core.serverOrigin
import local.ringleader.core.storageWire
import local.ringleader.core.taskLogPath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private const val RESOURCES = "/api2/json/cluster/resources"
private const val JOBS = "/api2/json/cluster/backup"
private const val STORAGE = "/api2/json/storage"
private const val LOG_LIMIT = 100
private const val LOG_PAGES = 12
private val HISTORY_PERIOD = Duration.ofDays(35)
private const val HTTP_MISSING = "Backup read path was not found."

/** Reads a direct connection using its existing authentication and pin. Storage content has a separate, explicit entry point. */
class BackupReader internal constructor(private val wire: suspend (String) -> String, private val clock: Clock = Clock.systemUTC()) {
    private val scanLock = Mutex()

    companion object {
        fun forConnection(connection: Connection): BackupReader {
            require(connection.kind == DIRECT_PVE_KIND)
            val transport = ProxmoxTransport()
            return BackupReader({ path ->
                if (path.substringBefore('?').endsWith("/content")) {
                    cancellable { cancel -> transport.storageExchange(connection, path, cancel = cancel) }
                } else if (path.substringBefore('?').endsWith("/log")) {
                    cancellable { cancel -> readBackupLog(connection, path, cancel) }
                } else {
                    runInterruptible(Dispatchers.IO) { transport.direct(connection, path, missing = HTTP_MISSING) }
                }
            })
        }
    }

    suspend fun overview(): BackupOverview {
        val readAt = clock.instant()
        val since = readAt.minus(HISTORY_PERIOD)
        val index = read { BackupRead(backupRows(wire(RESOURCES))) }
        val guests = index.value?.let { rows ->
            val guestRows = JsonArray(rows.filter { (it as? JsonObject)?.plain("type") in setOf("qemu", "lxc", "openvz") })
            parseBackupRows(guestRows, ::parseBackupGuest).distinctBy { it.key }.let { parsed ->
                if (rows.any { (it as? JsonObject)?.plain("type").isNullOrBlank() }) parsed.copy(problem = BackupProblem.Unreadable) else parsed
            }
        } ?: BackupRead(problem = index.problem)
        val nodes = nodes(index)
        val jobs = readJobs()
        val uncovered = read {
            val (rows, skipped) = parseAiUnscheduled(wire(AI_BACKUP_SCHEDULE_PATH))
            BackupRead(rows.mapTo(mutableSetOf()) { (kind, id) -> BackupGuestKey(kind.apiName, id) },
                BackupProblem.Unreadable.takeIf { skipped > 0 })
        }
        val zones = readZones(guests.value.orEmpty(), jobs.value.orEmpty())
        return BackupOverview(readAt, guests, jobs, uncovered, history(nodes, since), since, zones)
    }

    suspend fun scan(onProgress: suspend (BackupScanProgress) -> Unit = {}): BackupCopies = scanLock.withLock {
        val readAt = clock.instant()
        val resources = read { BackupRead(backupRows(wire(RESOURCES))) }
        val nodes = nodes(resources)
        val stores = read { parseBackupRows(backupRows(wire(STORAGE)), ::parseBackupStore).distinctBy { it.name } }
        if (nodes.value == null || stores.value == null) {
            return@withLock BackupCopies(readAt, emptyList(), nodes.problem ?: stores.problem ?: BackupProblem.Missing)
        }
        val targets = backupTargets(stores.value, nodes.value)
        val copies = mutableListOf<BackupCopy>()
        val routes = targets.value.orEmpty()
        var problem = nodes.problem ?: stores.problem ?: targets.problem
        val permissions = if (routes.isEmpty()) null else read { BackupRead(parsePermissions(wire(PERMISSIONS_PATH))) }
        problem = problem ?: permissions?.problem
        val acl = permissions?.value
        val restricted = if (acl == null) emptySet() else {
            val withoutAllocate = routes.map { it.storage }.distinct().map { effectivePrivileges(acl, "/storage/$it").privileges }
                .filterNot { "Datastore.Allocate" in it }
            resources.value.orEmpty().mapNotNull { (it as? JsonObject)?.guestKey() }.filterTo(mutableSetOf()) { guest ->
                withoutAllocate.isNotEmpty() && ("VM.Backup" !in effectivePrivileges(acl, "/vms/${guest.id}").privileges ||
                    withoutAllocate.any { "Datastore.AllocateSpace" !in it })
            }
        }
        for ((index, target) in routes.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(BackupScanProgress(index, routes.size, target.storage, target.node))
            val path = "/api2/json/nodes/${target.node}/storage/${target.storage}/content?content=backup"
            val part = read { parseBackupRows(backupRows(wire(path))) { parseBackupCopy(it, target, clock.instant()) } }
            problem = problem ?: part.problem
            copies += part.value.orEmpty().groupBy { it.key to it.failedVerification }.values.mapNotNull { it.maxByOrNull(BackupCopy::created) }
        }
        BackupCopies(readAt, copies, problem, restricted, routes.mapTo(mutableSetOf()) { it.storage })
    }

    private suspend fun readJobs(): BackupRead<List<BackupJob>> = read {
        val jobs = parseBackupRows(backupRows(wire(JOBS)), ::parseBackupJob).distinctBy { it.id }
        val mapped = jobs.value.orEmpty().map { job ->
            val pool = job.selection as? BackupSelection.Pool ?: return@map job
            val members = read {
                val root = backupData(wire("$JOBS/${job.id}/included_volumes"))
                val children = root["children"] as? JsonArray ?: throw MissingBackupData()
                val known = JsonArray(children.filter { (it as? JsonObject)?.plain("type") != "unknown" })
                val rows = parseBackupRows(known) { it.guestKey("id") }.distinctBy { it }
                BackupRead(rows.value?.toSet().takeIf { rows.problem == null }, rows.problem)
            }
            job.copy(selection = pool.copy(members = members))
        }
        BackupRead(mapped, jobs.problem)
    }

    private suspend fun readZones(guests: List<BackupGuest>, jobs: List<BackupJob>): Map<String, BackupRead<ZoneId>> {
        val needingZone = guests.filter { guest -> guest.template == false && jobs.any { it.enabled && it.covers(guest) == true } }
        return needingZone.map { it.node }.distinct().associateWith { node ->
            read {
                val row = backupData(wire("/api2/json/nodes/$node/time"))
                val zone = ZoneId.of(row.plain("timezone") ?: throw MissingBackupData())
                val serverTime = row.epoch("time") ?: throw MissingBackupData()
                if (Duration.between(serverTime, clock.instant()).abs() > Duration.ofMinutes(5)) throw InvalidBackupData()
                BackupRead(zone)
            }
        }
    }

    private suspend fun history(nodes: BackupRead<List<BackupNode>>, since: Instant): BackupRead<List<BackupRun>> {
        val tasks = mutableListOf<AiServerTask>()
        var problem = nodes.problem ?: BackupProblem.Missing.takeIf { nodes.value.isNullOrEmpty() }
        for (node in nodes.value.orEmpty()) {
            if (!node.online) {
                problem = problem ?: BackupProblem.Unavailable
                continue
            }
            val page = read {
                if (!parseAiNodeAudit(wire(aiNodeAuditPath(node.name)), node.name)) throw GuestPermissionException()
                val path = aiPveTasksPath(node.name, since.epochSecond, onlyFailed = false, vmid = null, backup = true)
                    .replace("source=all", "source=archive")
                val page = parseAiTaskPage(wire(path), node.name, pdm = false)
                BackupRead(page.rows, when {
                    page.skipped > 0 -> BackupProblem.Unreadable
                    page.limited -> BackupProblem.Incomplete
                    else -> null
                })
            }
            tasks += page.value.orEmpty()
            problem = problem ?: page.problem
        }
        if (tasks.size > LOG_LIMIT) problem = problem ?: BackupProblem.Incomplete
        val runs = mutableListOf<BackupRun>()
        for (task in tasks.sortedByDescending { it.start }.take(LOG_LIMIT)) {
            val log = read { BackupRead(readRuns(task)) }
            runs += log.value.orEmpty()
            problem = problem ?: log.problem
        }
        return BackupRead(runs, problem)
    }

    private suspend fun readRuns(task: AiServerTask): List<BackupRun> {
        val end = task.end ?: throw MissingBackupData()
        if (task.type != "vzdump" || end > clock.instant() ||
            task.outcome !in setOf(AiTaskOutcome.Succeeded, AiTaskOutcome.Warnings, AiTaskOutcome.Failed)
        ) throw InvalidBackupData()
        val lines = mutableListOf<String>()
        var total: Int? = null
        for (page in 0 until LOG_PAGES) {
            val start = page * AI_BACKUP_LOG_LINES
            if (total != null && start >= total) break
            val raw = wire(taskLogPath(task.node, task.upid, start, AI_BACKUP_LOG_LINES))
            val log = parseAiLogPage(raw, start, AI_BACKUP_LOG_LINES)
            if (log.skipped > 0 || total != null && total != log.total) throw InvalidBackupData()
            if (log.total > LOG_PAGES * AI_BACKUP_LOG_LINES) throw IncompleteBackupData()
            total = log.total
            for ((_, line) in log.lines) {
                if (line.any { it == '\r' || it == '\n' || it == '\u0000' }) throw InvalidBackupData()
                lines += line
            }
        }
        return backupRunsFromLog(task, end, lines)
    }
}

/** Reuses the ordered per-guest parser without the AI guest visibility filter; raw log text is discarded. */
internal fun backupRunsFromLog(task: AiServerTask, end: Instant, lines: List<String>): List<BackupRun> {
    val log = parseAiBackupJobLog(lines)
    val subject = task.subject?.toIntOrNull()?.takeIf { it in 100..999_999_999 }
    val failed = task.outcome == AiTaskOutcome.Failed
    if (failed && subject != null && lines.none { "Backup of VM" in it }) {
        return listOf(BackupRun(BackupGuestKey("", subject), task.node, task.start, end, failed = true))
    }
    if (!log.ordered || log.unfinished || log.end == AiBackupJobEnd.Missing || (log.end == AiBackupJobEnd.Errors) != failed ||
        subject != null && log.guests.any { it.vmid != subject }
    ) throw InvalidBackupData()
    return log.guests.map { item ->
        val kind = item.kind?.apiName
        // A failure before the guest's opening line still names a cluster-unique VMID.
        BackupRun(BackupGuestKey(kind.orEmpty(), item.vmid), task.node, task.start, end, item.failed,
            !item.failed && task.outcome == AiTaskOutcome.Warnings)
    }
}

private fun nodes(index: BackupRead<JsonArray>): BackupRead<List<BackupNode>> {
    val rows = index.value ?: return BackupRead(problem = index.problem)
    val nodeRows = JsonArray(rows.filter { (it as? JsonObject)?.plain("type") == "node" })
    val parsed = parseBackupRows(nodeRows) { row ->
        val node = row.plain("node")?.let(::aiValidNodeNameOrNull) ?: return@parseBackupRows null
        val status = row.plain("status") ?: return@parseBackupRows null
        BackupNode(node, status == "online")
    }.distinctBy { it.name }
    return parsed.copy(problem = parsed.problem ?: BackupProblem.Missing.takeIf { parsed.value.isNullOrEmpty() })
}

private fun <T, K> BackupRead<List<T>>.distinctBy(key: (T) -> K): BackupRead<List<T>> {
    val original = value ?: return this
    val distinct = original.distinctBy(key)
    return if (distinct.size == original.size) this else BackupRead(distinct, BackupProblem.Unreadable)
}

private class IncompleteBackupData : IllegalStateException()

private suspend fun <T> read(block: suspend () -> BackupRead<T>): BackupRead<T> = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: GuestPermissionException) {
    BackupRead(problem = BackupProblem.Refused)
} catch (_: SessionExpiredException) {
    BackupRead(problem = BackupProblem.Refused)
} catch (_: LoginRefusedException) {
    BackupRead(problem = BackupProblem.Refused)
} catch (_: TwoFactorRequiredException) {
    BackupRead(problem = BackupProblem.Refused)
} catch (failure: StorageRejected) {
    BackupRead(problem = when (failure.status) {
        401, 403 -> BackupProblem.Refused
        404, 501 -> BackupProblem.Unsupported
        else -> BackupProblem.Unavailable
    })
} catch (failure: IOException) {
    currentCoroutineContext().ensureActive()
    val problem = when (failure.cause) {
        is LoginRefusedException, is TwoFactorRequiredException -> BackupProblem.Refused
        else -> BackupProblem.Unavailable
    }
    BackupRead(problem = problem)
} catch (_: MissingBackupData) {
    BackupRead(problem = BackupProblem.Missing)
} catch (_: IncompleteBackupData) {
    BackupRead(problem = BackupProblem.Incomplete)
} catch (_: DateTimeException) {
    BackupRead(problem = BackupProblem.Unsupported)
} catch (_: AnswerRefusedException) {
    BackupRead(problem = BackupProblem.Unreadable)
} catch (_: AiParseException) {
    BackupRead(problem = BackupProblem.Unreadable)
} catch (_: InvalidBackupData) {
    BackupRead(problem = BackupProblem.Unreadable)
} catch (_: IllegalArgumentException) {
    BackupRead(problem = BackupProblem.Unreadable)
} catch (failure: IllegalStateException) {
    currentCoroutineContext().ensureActive()
    BackupRead(problem = when (failure.message) {
        HTTP_MISSING, "The server returned HTTP 501." -> BackupProblem.Unsupported
        else -> BackupProblem.Unavailable
    })
}

/** A cancelled scan closes its one-shot socket and never visits the next storage. */
private suspend fun <T> cancellable(call: (UploadCancel) -> T): T = coroutineScope {
    val cancel = UploadCancel()
    val watcher = launch(Dispatchers.Unconfined) {
        try { awaitCancellation() } finally { cancel.cancel() }
    }
    try { runInterruptible(Dispatchers.IO) { cancel.check(); call(cancel) } } finally { watcher.cancel() }
}

private fun readBackupLog(connection: Connection, path: String, cancel: UploadCancel): String = connection.withSecret { secret ->
    val headers = if (connection.passwordLogin) {
        mapOf("Cookie" to connection.tickets.get(connection).cookie)
    } else {
        mapOf("Authorization" to authorizationHeader(connection.kind, connection.tokenId, secret))
    }
    // The path contains the task owner. Keep both the raw log and path out of diagnostics.
    storageWire(
        origin = serverOrigin(connection.address), fingerprint = connection.fingerprint, path = path,
        method = "GET", headers = headers, contentType = null, length = null, write = null,
        connectTimeoutMs = 10_000, readTimeoutMs = 20_000, cancel = cancel, beforeHeaders = { cancel.check() },
    ) { code, body ->
        if (code == 200) readAnswer(body, AI_TASK_LOG_BYTES) else throw StorageRejected(code)
    }
}
