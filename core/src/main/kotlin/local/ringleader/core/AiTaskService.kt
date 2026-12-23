package local.ringleader.core

import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore

private const val AI_TASK_NODE_LIMIT = 64
private const val AI_TASK_LOG_LINE_LENGTH = 160

class LiveAiTaskService(
    private val clock: () -> Instant = Instant::now,
    private val transport: LiveAiInventoryService = LiveAiInventoryService(clock = clock),
) {
    private val references = AiTaskReferences()
    private val backupLogPermits = Semaphore(4)

    suspend fun tasks(
        connection: Connection,
        profile: String,
        epoch: Long,
        filters: AiTaskFilters,
        checkSharing: suspend () -> Unit,
    ): AiInventoryResult<AiTaskList> = transport.runSafe {
        validate(filters, connection.kind)
        val since = clock().minusSeconds(filters.hours * 3_600L).epochSecond.coerceAtLeast(0)
        val reader = AiTaskReader(connection, transport, checkSharing)
        val pdm = connection.kind == PDM_KIND
        val reads = if (pdm) {
            if (reader.visibility.restricted) reader.inventory()
            val query = if (reader.visibility.restricted) AiTaskFilters() else filters
            val page = parseAiTaskPage(reader.get(aiPdmTasksPath(since, query)), null, true, reader.visibility)
            AiTaskReads(listOf(page), emptyList(), 0)
        } else {
            val inventory = reader.inventory()
            reader.nodeTasks(inventory, filters, since)
        }
        val rows = reads.pages.flatMap { it.rows }
            .filter { task ->
                task.start.epochSecond >= since &&
                    (filters.node == null || task.node == filters.node) &&
                    (filters.remote == null || task.remote == filters.remote) &&
                    (filters.vmid == null || task.subject?.toIntOrNull() == filters.vmid) &&
                    (!filters.onlyFailed || task.outcome == AiTaskOutcome.Failed)
            }
            .sortedWith(compareByDescending<AiServerTask> { it.start }.thenBy { it.remote }.thenBy { it.node }.thenBy { it.upid })
        val kept = rows.take(filters.limit).map { task ->
            AiTaskRow(
                task.node, task.remote, reader.cleanFixed(task.type, 48), reader.clean(task.subject, 64, task.remote),
                reader.cleanUser(task.user, task.remote), task.start, task.end, task.outcome,
                reader.cleanStatus(task.status, task.outcome, task.remote),
                if (pdm || !reader.visibility.taskLogAllowed(task.type, task.subject)) null else references.issue(profile, epoch, task.upid),
            )
        }
        val pagesOmitted = reads.pages.sumOf { it.omitted }
        AiTaskList(
            kept, rows.size - kept.size + pagesOmitted, reads.skipped,
            reads.unread.take(AI_TASK_NODE_LIMIT), (reads.unread.size - AI_TASK_NODE_LIMIT).coerceAtLeast(0),
            reads.pages.any { it.limited }, pdm,
        )
    }

    suspend fun taskLog(
        connection: Connection,
        profile: String,
        epoch: Long,
        reference: String,
        lines: Int,
        checkSharing: suspend () -> Unit,
    ): AiInventoryResult<AiTaskLog> = transport.runSafe {
        if (connection.kind != DIRECT_PVE_KIND || lines !in 1..300 || !isAiTaskReference(reference)) {
            throw AiRequestRefusedException()
        }
        val upid = references.resolve(profile, epoch, reference) ?: throw AiNotFoundException()
        val task = parseAiPveUpid(upid) ?: throw AiNotFoundException()
        val node = task.node
        val reader = AiTaskReader(connection, transport, checkSharing)
        if (!reader.visibility.taskLogAllowed(task.type, task.subjectId) || !reader.visibility.node(null, node)) {
            throw AiNotFoundException()
        }
        val known = reader.inventory().nodes.singleOrNull { it.summary.name == node } ?: throw AiNotFoundException()
        if (task.subjectId.toIntOrNull()?.let { !reader.visibility.guestNumber(null, it) } == true) throw AiNotFoundException()
        if (known.summary.online != true) throw AiUnreachableException()
        val (outcome, status) = parseAiTaskLogStatus(reader.get(taskStatusPath(node, upid)), node, upid)
        val first = reader.log(node, upid, 0, 1)
        var start = (first.total - lines).coerceAtLeast(0)
        var context = minOf(start, AI_TASK_LOG_CONTEXT)
        var page = if (first.total <= 1) first else reader.log(node, upid, start - context, lines + context)
        if (page.total < first.total) {
            // The log was replaced by a shorter one between the reads.
            start = (page.total - lines).coerceAtLeast(0)
            context = minOf(start, AI_TASK_LOG_CONTEXT)
            page = reader.log(node, upid, start - context, lines + context)
        }
        // The lines before the tail only help to recognise a secret that began earlier.
        val before = page.lines.count { it.first <= start }
        // A running task can write more lines between the two reads. Those newer lines count as omitted.
        val newer = (page.total - start - lines).coerceAtLeast(0)
        AiTaskLog(
            outcome, reader.cleanStatus(status, outcome),
            reader.cleanLog(page.lines.map { it.second }, AI_TASK_LOG_LINE_LENGTH).drop(before),
            start + newer, (page.skipped - (context - before)).coerceIn(0, if (reader.visibility.restricted) 1 else Int.MAX_VALUE),
        )
    }

    suspend fun backupHealth(
        connection: Connection,
        filters: AiBackupFilters,
        checkSharing: suspend () -> Unit,
    ): AiInventoryResult<AiBackupHealth> = transport.runSafe {
        if (connection.kind != DIRECT_PVE_KIND || filters.days !in 1..30 ||
            filters.node != null && aiValidNodeNameOrNull(filters.node) == null
        ) throw AiRequestRefusedException()
        readAiBackupHealth(AiTaskReader(connection, transport, checkSharing), filters, clock(), backupLogPermits)
    }

    private fun validate(filters: AiTaskFilters, kind: String) {
        if (filters.hours !in 1..168 || filters.limit !in 1..200 ||
            filters.node != null && aiValidNodeNameOrNull(filters.node) == null ||
            filters.vmid != null && filters.vmid !in AI_VMID_MIN..AI_VMID_MAX ||
            filters.remote != null && (kind != PDM_KIND || aiValidPdmRemoteOrNull(filters.remote) == null)
        ) throw AiRequestRefusedException()
    }
}

private val aiTaskReferencePattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

/** True for the shape of a reference issued by [AiTaskReferences]. It says nothing about whether the reference is known. */
fun isAiTaskReference(value: String): Boolean = aiTaskReferencePattern.matches(value)

internal data class AiTaskReads(val pages: List<AiTaskPage>, val unread: List<AiUnreadNode>, val inventorySkipped: Int) {
    val skipped get() = inventorySkipped + pages.sumOf { it.skipped }
}

internal class AiTaskReader(
    private val connection: Connection,
    private val transport: LiveAiInventoryService,
    private val checkSharing: suspend () -> Unit,
) {
    val visibility = AiVisibility(connection.hiddenFromAi)

    suspend fun get(path: String): String {
        checkSharing()
        return try {
            transport.fetchGet(connection, path)
        } finally {
            checkSharing()
        }
    }

    suspend fun <T> part(block: suspend () -> T): AiInventoryResult<T> = transport.runSafe(block)

    suspend fun inventory(): AiResourceSnapshot = visibility.resources(
        if (connection.kind == PDM_KIND) parseAiPdmResources(get(AI_PDM_RESOURCES_PATH), skipMalformed = true)
        else parseAiPveResources(get(AI_PVE_RESOURCES_PATH), skipMalformed = true),
    )

    suspend fun log(node: String, upid: String, start: Int, limit: Int): AiLogPage =
        parseAiLogPage(get(taskLogPath(node, upid, start, limit)), start, limit)

    fun clean(text: String?, length: Int, remote: String? = null): String? = connection.withSecret {
        visibility.mask(remote, aiTaskText(visibility.mask(remote, text), length, it))
    }

    fun cleanStatus(text: String?, outcome: AiTaskOutcome, remote: String? = null): String? = connection.withSecret {
        visibility.status(remote, outcome, aiTaskText(visibility.status(remote, outcome, text), 96, it))
    }

    /** For a word Proxmox chose itself, which cannot name a hidden item. */
    fun cleanFixed(text: String, length: Int): String? = connection.withSecret { aiTaskText(text, length, it) }

    /** Only the account can carry a hidden name. The realm is often "pve", like many nodes. */
    fun cleanUser(user: String, remote: String?): String? {
        val account = user.substringBefore('!')
        return if (visibility.mask(remote, account.substringBefore('@')) == Redact.MASK) Redact.MASK else cleanFixed(account, 64)
    }

    fun cleanLog(lines: List<String>, length: Int): List<String> = connection.withSecret { secret ->
        aiTaskLogText(lines, length, secret).mapIndexed { index, line ->
            if (visibility.mask(null, lines[index]) == Redact.MASK) Redact.MASK else visibility.mask(null, line).orEmpty()
        }
    }

    suspend fun nodeTasks(
        inventory: AiResourceSnapshot,
        filters: AiTaskFilters,
        since: Long,
        backup: Boolean = false,
    ): AiTaskReads {
        val nodes = inventory.nodes.map { it.summary }.filter { filters.node == null || it.name == filters.node }.sortedBy { it.name }
        if (filters.node != null && nodes.isEmpty()) throw AiNotFoundException()
        val online = nodes.filter { it.online == true }
        val unread = nodes.filter { it.online != true }.map { AiUnreadNode(it.name, "The node was not reported online.") }.toMutableList()
        unread += online.drop(AI_TASK_NODE_LIMIT).map { AiUnreadNode(it.name, "The node read limit was reached.") }
        val pages = mutableListOf<AiTaskPage>()
        for (batch in online.take(AI_TASK_NODE_LIMIT).chunked(4)) {
            val results = coroutineScope {
                batch.map { node ->
                    async { node.name to readNodeTasks(node.name, filters, since, backup) }
                }.awaitAll()
            }
            for ((node, result) in results) {
                when (result) {
                    is AiInventoryResult.Ok -> pages += result.value
                    is AiInventoryResult.Failed -> unread += AiUnreadNode(node, result.partReason())
                }
            }
        }
        return AiTaskReads(pages, unread.sortedBy { it.node }, inventory.skippedRows)
    }

    private suspend fun readNodeTasks(node: String, filters: AiTaskFilters, since: Long, backup: Boolean): AiInventoryResult<AiTaskPage> = part {
        if (!parseAiNodeAudit(get(aiNodeAuditPath(node)), node)) throw GuestPermissionException()
        val query = if (visibility.restricted) AiTaskFilters() else filters
        val path = aiPveTasksPath(node, since, query.onlyFailed, query.vmid, backup)
        parseAiTaskPage(get(path), node, false, visibility)
    }
}

internal fun AiInventoryResult.Failed.partReason(): String =
    if (certificateProblem) "The server certificate could not be verified." else failure.summary
