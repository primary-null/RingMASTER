package local.ringleader.desktop.metrics.pages

import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.util.TreeSet
import local.ringleader.core.historyUtc
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.metrics.lowerBound
import local.ringleader.desktop.metrics.upperBound

/** Asks where to save; null when the person cancels. */
internal fun askForCsvFile(): File? {
    val dialog = FileDialog(null as Frame?, "Export visible history", FileDialog.SAVE)
    return try {
        dialog.file = "history.csv"
        dialog.isVisible = true
        dialog.file?.let { File(dialog.directory, it) }
    } finally {
        dialog.dispose()
    }
}

/**
 * A quoted cell. A spreadsheet runs a cell that starts with one of these characters as a formula, and names of guests,
 * disks and sensors come from outside, so such a cell gets an apostrophe first.
 */
internal fun csvText(text: String): String {
    val safe = if (text.firstOrNull() in setOf('=', '+', '-', '@', '\t', '\r', '\n')) "'$text" else text
    return "\"" + safe.replace("\"", "\"\"") + "\""
}

private fun unitText(unit: MetricUnit): String = when (unit) {
    MetricUnit.Fraction -> "share, 0 to 1"
    MetricUnit.Percent -> "%"
    MetricUnit.Bytes -> "bytes"
    MetricUnit.BytesPerSecond -> "bytes per second"
    MetricUnit.OpsPerSecond -> "per second"
    MetricUnit.Milliseconds -> "ms"
    MetricUnit.Load -> "load"
    MetricUnit.Cores -> "cores"
    MetricUnit.Celsius -> "°C"
    MetricUnit.Megahertz -> "MHz"
    MetricUnit.TurnsPerMinute -> "rpm"
    MetricUnit.MegabitsPerSecond -> "Mbit/s"
}

/** One line of a chart as a column. [values] has a number, or NaN for a gap, at each of the band's times. */
private class CsvColumn(val name: String, val band: MetricBand, val values: DoubleArray)

/**
 * Every line of [charts] from [from] to [to], one row for each moment any of them has a sample. An empty cell is a moment
 * without one; nothing is filled in. Where finer samples lie behind a value, their lowest and highest get columns too.
 */
internal fun metricCsv(charts: List<SectionChart>, from: Double, to: Double): String {
    val columns = charts.flatMap { chart ->
        (chart.series.map { it to chart.unit } + chart.exported.map { it to chart.exportedUnit }).flatMap { (series, unit) ->
            val name = "${chart.title}: ${series.name}"
            val band = series.band
            listOf(CsvColumn("$name (${unitText(unit)})", band, band.avg)) +
                listOfNotNull(band.min?.let { "lowest" to it }, band.max?.let { "highest" to it })
                    .filter { (_, values) -> values.any { it.isFinite() } }
                    .map { (word, values) -> CsvColumn("$name, $word (${unitText(unit)})", band, values) }
        }
    }
    val times = TreeSet<Double>()
    for (column in columns) {
        for (i in lowerBound(column.band.times, from) until upperBound(column.band.times, to)) if (column.values[i].isFinite()) times += column.band.times[i]
    }
    val next = IntArray(columns.size)
    return buildString {
        append("time,time_utc")
        columns.forEach { append(',').append(csvText(it.name)) }
        append('\n')
        for (time in times) {
            append(java.math.BigDecimal(time).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString())
            append(',').append(historyUtc(time))
            columns.forEachIndexed { c, column ->
                val at = column.band.times
                while (next[c] < at.size && at[next[c]] < time) next[c]++
                append(',')
                if (next[c] < at.size && at[next[c]] == time) column.values[next[c]].takeIf { it.isFinite() }?.let { append(it) }
            }
            append('\n')
        }
    }
}
