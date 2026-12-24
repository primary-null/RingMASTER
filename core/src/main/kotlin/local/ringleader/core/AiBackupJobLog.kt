package local.ringleader.core

private val backupStart = Regex("""INFO:\s+Starting Backup of VM ([1-9][0-9]{2,8}) \((qemu|lxc)\)""")
private val backupSuccess = Regex("""INFO:\s+Finished Backup of VM ([1-9][0-9]{2,8}) \([0-9]+:[0-9]{2}:[0-9]{2}\)""")
private val backupFailure = Regex("""ERROR:\s+Backup of VM ([1-9][0-9]{2,8}) failed(?:\s+-\s*(.*))?""")
private val backupJobStart = Regex("""INFO:\s+starting new backup job: .*""")
private val backupJobEnd = Regex("""INFO:\s+Backup job finished (successfully|with errors)""")

/** [kind] is null when the guest failed before vzdump said whether it is a VM or a container. */
internal data class AiBackupJobGuest(val vmid: Int, val kind: AiGuestKind?, val failed: Boolean, val reason: String?)

internal enum class AiBackupJobEnd { Missing, Success, Errors }

/**
 * Guest outcomes from one `vzdump` log. [ordered] is false when the lines do not follow vzdump's order, and [guests] is then empty.
 * [unfinished] means a guest was started without an outcome. [end] is the job's own closing line.
 */
internal data class AiBackupJobLog(
    val guests: List<AiBackupJobGuest>,
    val ordered: Boolean,
    val unfinished: Boolean,
    val end: AiBackupJobEnd,
)

/**
 * vzdump copies output from hook scripts and tools into the same log, so a line alone proves nothing. It writes one opening line,
 * handles each guest once in rising number order, and writes one closing line that says whether any guest failed. Outcomes count
 * only when the whole log agrees with that. A guest can fail before its own start line, for example when it cannot be stopped.
 */
internal fun parseAiBackupJobLog(lines: List<String>): AiBackupJobLog {
    val guests = mutableListOf<AiBackupJobGuest>()
    var last = 0
    var open: Pair<Int, AiGuestKind>? = null
    var begun = false
    var end = AiBackupJobEnd.Missing
    val rejected = AiBackupJobLog(emptyList(), ordered = false, unfinished = false, end = AiBackupJobEnd.Missing)
    for (raw in lines) {
        val line = raw.trim()
        val start = backupStart.matchEntire(line)
        val success = backupSuccess.matchEntire(line)
        val failure = backupFailure.matchEntire(line)
        val close = backupJobEnd.matchEntire(line)
        if (start == null && success == null && failure == null && close == null) {
            if (backupJobStart.matches(line)) {
                if (begun) return rejected
                begun = true
            }
            continue
        }
        if (!begun || end != AiBackupJobEnd.Missing) return rejected
        val current = open
        when {
            start != null -> {
                val vmid = start.groupValues[1].toInt()
                if (current != null || vmid <= last) return rejected
                last = vmid
                open = vmid to (AiGuestKind.fromApiName(start.groupValues[2]) ?: return rejected)
            }
            success != null -> {
                if (current == null || current.first != success.groupValues[1].toInt()) return rejected
                guests += AiBackupJobGuest(current.first, current.second, failed = false, reason = null)
                open = null
            }
            failure != null -> {
                val vmid = failure.groupValues[1].toInt()
                if (current != null && current.first != vmid || current == null && vmid <= last) return rejected
                last = vmid
                guests += AiBackupJobGuest(vmid, current?.second, failed = true, reason = failure.groupValues[2].ifBlank { null })
                open = null
            }
            close != null -> {
                end = if (close.groupValues[1] == "successfully") AiBackupJobEnd.Success else AiBackupJobEnd.Errors
                if (current != null || (end == AiBackupJobEnd.Errors) != guests.any { it.failed }) return rejected
            }
        }
    }
    if (!begun) return rejected
    return AiBackupJobLog(guests, ordered = true, unfinished = open != null, end = end)
}
