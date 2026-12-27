package local.ringleader.core.backups

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

private val days = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
private val timeSpec = Regex("""([0-9]{1,2}|\*):([0-9]{1,2}(?:,[0-9]{1,2})*)""")

/** Supports recurring wall times and weekday lists/ranges; leaves other Proxmox calendar forms to the server. */
internal fun previousBackupSlot(schedule: String?, zone: ZoneId, now: Instant): Instant? {
    val spec = when (schedule) {
        "hourly" -> "*:00"
        "daily" -> "00:00"
        "weekly" -> "mon 00:00"
        else -> schedule?.trim() ?: return null
    }
    val parts = spec.split(Regex("\\s+"))
    if (parts.size !in 1..2) return null
    val weekdays = if (parts.size == 2) parseDays(parts[0]) ?: return null else DayOfWeek.entries.toSet()
    val time = timeSpec.matchEntire(parts.last()) ?: return null
    val hour = time.groupValues[1]
    val hours = if (hour == "*") 0..23 else hour.toInt().let { it..it }
    val minutes = time.groupValues[2].split(',').map(String::toInt)
    if (hours.first !in 0..23 || minutes.any { it !in 0..59 }) return null
    val localNow = now.atZone(zone).toLocalDateTime()
    for (offset in 0L..7L) {
        val date = localNow.toLocalDate().minusDays(offset)
        if (date.dayOfWeek !in weekdays) continue
        for (h in hours.reversed()) for (m in minutes.distinct().sortedDescending()) {
            val local = date.atTime(LocalTime.of(h, m))
            if (local > localNow) continue
            val valid = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
            return local.toInstant(valid).takeIf { it <= now }
        }
    }
    return null
}

private fun parseDays(spec: String): Set<DayOfWeek>? {
    val indexes = mutableSetOf<Int>()
    for (part in spec.split(',')) {
        val range = part.split("..")
        val start = days.indexOf(range.first())
        val end = days.indexOf(range.last())
        if (range.size > 2 || start < 0 || end < start) return null
        indexes.addAll(start..end)
    }
    return indexes.map { DayOfWeek.of(it + 1) }.toSet()
}
