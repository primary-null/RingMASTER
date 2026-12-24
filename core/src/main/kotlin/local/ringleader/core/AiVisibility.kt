package local.ringleader.core

const val AI_HIDDEN_LIMIT = 500
const val AI_HIDDEN_NOTICE = "The owner has hidden some items on this connection."

sealed interface AiHiddenItem {
    val remote: String?

    data class Node(override val remote: String?, val name: String) : AiHiddenItem {
        init {
            require(aiValidNodeNameOrNull(name) != null)
        }
    }

    data class Guest(override val remote: String?, val kind: AiGuestKind, val vmid: Int) : AiHiddenItem {
        init {
            require(vmid in AI_VMID_MIN..AI_VMID_MAX)
        }
    }
}

internal fun validAiHiddenItems(items: Set<AiHiddenItem>, kind: String): Boolean =
    items.size <= AI_HIDDEN_LIMIT && items.all {
        when (kind) {
            DIRECT_PVE_KIND -> it.remote == null
            PDM_KIND -> it.remote?.let(::aiValidPdmRemoteOrNull) != null
            else -> false
        }
    }

/** The policy travels with the AI connection. Text matching uses the same inventory as the structured identity checks. */
internal class AiVisibility(private val hidden: Set<AiHiddenItem>) {
    val restricted get() = hidden.isNotEmpty()
    val hidesNodes = hidden.any { it is AiHiddenItem.Node }
    private var guestsByRemote: Map<String?, List<AiGuestSummary>> = emptyMap()
    private var listedRemotes: Set<String> = emptySet()
    private val matchers = HashMap<String?, Pair<Set<String>, Set<String>>>()

    fun node(remote: String?, node: String): Boolean =
        !hidesNodes || AiHiddenItem.Node(remote, node) !in hidden

    fun guest(remote: String?, kind: AiGuestKind, vmid: Int, node: String?): Boolean =
        (!restricted || AiHiddenItem.Guest(remote, kind, vmid) !in hidden) &&
            (if (node == null) !hidesNodesIn(remote) else node(remote, node))

    private fun hidesNodesIn(remote: String?): Boolean =
        hidesNodes && hidden.any { it is AiHiddenItem.Node && it.remote == remote }

    fun resources(snapshot: AiResourceSnapshot): AiResourceSnapshot {
        if (!restricted) return snapshot
        indexGuests(snapshot)
        return snapshot.copy(
            nodes = snapshot.nodes.filter { node(it.summary.remote, it.summary.name) },
            guests = snapshot.guests.filter { guest(it.remote, it.kind, it.vmid, it.node) }
                .map { it.copy(name = maskName(it.remote, it.name)) },
            skippedRows = snapshot.skippedRows.coerceAtMost(1),
        )
    }

    fun storage(snapshot: AiStorageSnapshot): AiStorageSnapshot {
        if (!restricted) return snapshot
        return snapshot.copy(
            rows = snapshot.rows.filter { node(it.remote, it.node) },
            onlineNodes = snapshot.onlineNodes.filterTo(HashSet()) { (remote, name) -> node(remote, name) },
            skippedRows = snapshot.skippedRows.coerceAtMost(1),
        )
    }

    fun indexGuests(snapshot: AiResourceSnapshot) {
        if (!restricted) return
        guestsByRemote = snapshot.guests.filterNot { guest(it.remote, it.kind, it.vmid, it.node) }.groupBy { it.remote }
        listedRemotes = snapshot.listedRemotes
        matchers.clear()
    }

    fun storageText(list: AiStorageList): AiStorageList {
        if (!restricted) return list
        return list.copy(storages = list.storages.map { it.copy(name = maskName(it.remote, it.name) ?: Redact.MASK) })
    }

    fun guestNumber(remote: String?, vmid: Int): Boolean =
        guestsByRemote[remote].orEmpty().none { it.vmid == vmid } &&
            hidden.none { it is AiHiddenItem.Guest && it.remote == remote && it.vmid == vmid }

    fun task(task: AiServerTask): Boolean {
        if (!node(task.remote, task.node)) return false
        if (!restricted) return true
        // Without this remote's own list, nobody can tell which guests run on its hidden nodes.
        if (task.remote != null && task.remote !in listedRemotes && hidesNodesIn(task.remote)) return false
        val vmid = task.subject?.toIntOrNull()
        if (vmid != null && !guestNumber(task.remote, vmid)) return false
        // A task of a visible guest stays, and so does a backup job for many guests. Their text is masked when it is shown.
        if (vmid != null && vmid in AI_VMID_MIN..AI_VMID_MAX) return true
        if (mentions(task.remote, task.subject)) return false
        return task.type == "vzdump" || task.outcome in fixedOutcomes || !mentions(task.remote, task.status)
    }

    /** Proxmox writes these words itself, so a hidden guest named "ok" must not mask them. */
    fun status(remote: String?, outcome: AiTaskOutcome, text: String?): String? = if (outcome in fixedOutcomes) text else mask(remote, text)

    fun taskLogAllowed(type: String, subject: String?): Boolean =
        !restricted || (subject?.toIntOrNull()?.let { it in AI_VMID_MIN..AI_VMID_MAX } == true && type in singleGuestTasks)

    fun mask(remote: String?, text: String?): String? =
        if (mentions(remote, text)) Redact.MASK else text

    /** For the name of a visible item: "web-2" stays readable when only "web" is hidden. */
    fun maskName(remote: String?, name: String?): String? = if (mentions(remote, name, wholeName = true)) Redact.MASK else name

    @Synchronized private fun mentions(remote: String?, raw: String?, wholeName: Boolean = false): Boolean {
        if (!restricted || raw == null) return false
        val text = sanitizeAiServerText(aiPlainSpaces(raw), Int.MAX_VALUE)?.lowercase() ?: return false
        val (names, ids) = matchers.getOrPut(remote) {
            val entries = hidden.filter { it.remote == remote }
            val guests = guestsByRemote[remote].orEmpty()
            val names = entries.filterIsInstance<AiHiddenItem.Node>().map { it.name } + guests.mapNotNull { it.name }
            val ids = entries.filterIsInstance<AiHiddenItem.Guest>().map { it.vmid } + guests.map { it.vmid }
            names.mapTo(HashSet()) { it.lowercase() } to ids.mapTo(HashSet()) { it.toString() }
        }
        if (wholeName) return text in names || nameWords.findAll(text).any { it.value in names }
        return names.any { hasWord(text, it) } || numbers.findAll(text).any { it.value.trimStart('0') in ids }
    }

    /** Finds [name] between other characters than letters and digits, so "lab" is not found in "available". */
    private fun hasWord(text: String, name: String): Boolean {
        var at = if (name.isEmpty()) -1 else text.indexOf(name)
        while (at >= 0) {
            val end = at + name.length
            if (text.getOrNull(at - 1)?.isLetterOrDigit() != true && text.getOrNull(end)?.isLetterOrDigit() != true) return true
            at = text.indexOf(name, at + 1)
        }
        return false
    }

    private companion object {
        val fixedOutcomes = setOf(AiTaskOutcome.Succeeded, AiTaskOutcome.Warnings, AiTaskOutcome.Running)
        val numbers = Regex("[0-9]+(?![0-9]*%)")
        val nameWords = Regex("[\\p{L}\\p{N}_-]+")
        val singleGuestTasks = setOf(
            "qmstart", "qmstop", "qmshutdown", "qmreboot", "qmreset", "qmsuspend", "qmresume",
            "qmigrate", "vzstart", "vzstop", "vzshutdown", "vzreboot", "vzmigrate", "vzdump",
        )
    }
}
