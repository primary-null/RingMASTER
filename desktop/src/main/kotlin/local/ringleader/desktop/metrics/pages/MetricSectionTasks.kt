package local.ringleader.desktop.metrics.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import local.ringleader.core.ClusterTask
import local.ringleader.core.Guest
import local.ringleader.core.TaskOutcome
import local.ringleader.desktop.MetricTone
import local.ringleader.desktop.metrics.ChartSpan
import local.ringleader.desktop.metrics.MetricTimeView
import local.ringleader.desktop.taskTypeName

private const val TASKS_NAMED = 6

/** A task the app already knows, as a mark on a chart. Null without a start. No request is made. */
private fun span(task: ClusterTask, name: String): ChartSpan? {
    val from = task.startedAt?.epochSecond?.toDouble() ?: return null
    val to = task.endedAt?.epochSecond?.toDouble()
    val failed = task.outcome == TaskOutcome.Unsuccessful
    val running = task.outcome == TaskOutcome.Running
    val label = (if (failed) "$name failed" else name) + when {
        to != null -> ", " + lengthText(to - from)
        running -> ", running"
        else -> ""
    }
    // Without an end and not running, only the start is known: a mark, not a stretch of time.
    return ChartSpan(from, if (running) null else to ?: from, label,
        when { failed -> MetricTone.Critical; running -> MetricTone.Attention; else -> MetricTone.Neutral })
}

/** The tasks of one guest. */
internal fun guestSpans(tasks: List<ClusterTask>, guest: Guest?): List<ChartSpan> {
    val id = guest?.id?.toString() ?: return emptyList()
    return tasks.filter { it.subjectId == id && it.node == guest.node }.mapNotNull { span(it, taskTypeName(it.type)) }
}

/** The backups of a node: the tasks that most often explain a busy disk. [name] is what the app calls a guest. */
internal fun backupSpans(tasks: List<ClusterTask>, node: String, name: (String) -> String?): List<ChartSpan> =
    tasks.filter { it.type == "vzdump" && it.node == node }.mapNotNull { task ->
        span(task, name(task.subjectId)?.let { "Backup of $it" } ?: "Backup")
    }

/** "Tasks: Backup, 9 min (14:32). Start VM, 2 s (14:50)." The marks on the charts say it only to those who can see them. */
internal fun taskList(spans: List<ChartSpan>, from: Double, to: Double, zone: ZoneId = ZoneId.systemDefault()): String? {
    val shown = spans.filter { it.from <= to && (it.to ?: to) >= from }.sortedByDescending { it.from }.ifEmpty { return null }
    val clock = DateTimeFormatter.ofPattern(if (to - from > 20 * 3600) "d MMM HH:mm" else "HH:mm", Locale.ENGLISH).withZone(zone)
    val named = shown.take(TASKS_NAMED).joinToString(". ") { "${it.label} (${clock.format(Instant.ofEpochSecond(it.from.toLong()))})" }
    return "Tasks in this window: $named." + if (shown.size > TASKS_NAMED) " ${shown.size - TASKS_NAMED} more are in Activity." else ""
}

@Composable internal fun SectionTasks(spans: List<ChartSpan>, view: MetricTimeView) {
    val from = view.from
    val to = view.to
    remember(spans, from, to) { taskList(spans, from, to) }?.let { SectionText(it) }
}
