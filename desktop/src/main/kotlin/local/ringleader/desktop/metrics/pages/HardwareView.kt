package local.ringleader.desktop.metrics.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.MetricData
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.MetricUnit
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.SteadyRanking
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechPanel
import local.ringleader.desktop.metrics.ChartSpan
import local.ringleader.desktop.metrics.MetricHeatmap

/** Everything the Engine on [of] has said, for a [SectionPlan]. */
internal fun insideKeys(data: MetricData, of: MetricTarget): List<MetricKey> = data.keys(MetricTarget.Inside(of)).toList()

/** What an Engine measures and its charts, made once for every answer. */
internal class EngineView(val bands: SectionBands, val state: EngineMetricState, val guest: Boolean) {
    val charts = hardwareCharts(bands, state, guest)
    val cores = coreRows(bands)
    /** What the CSV file gets: the charts, and the heat map as lines. */
    val exported = charts + listOfNotNull(coresForExport(cores))
    val empty get() = charts.isEmpty() && cores.isEmpty()
}

@Composable internal fun rememberEngineView(section: MetricSection, of: MetricTarget, state: EngineMetricState?, guest: Boolean): EngineView? {
    val answer = section.answer
    val palette = Appearance.palette
    return remember(answer, of, state?.limits, state?.status, palette) {
        state?.let { EngineView(SectionBands(MetricTarget.Inside(of), answer?.bands.orEmpty()), it, guest) }
    }
}

/** A sentence for a paired Engine that has nothing to show yet or has stopped answering; null when all is well. */
internal fun engineText(state: EngineMetricState, empty: Boolean): String? = state.note ?: when {
    state.status == EngineMetricStatus.Outdated -> "This Engine is too old to send metrics. Update it."
    state.status == EngineMetricStatus.Unreachable -> "The Engine does not answer. Trying again."
    state.status == EngineMetricStatus.CertificateChanged -> "The Engine's certificate changed. Pair it again."
    state.status == EngineMetricStatus.TokenRefused -> "The Engine did not accept the pairing token. Pair it again."
    empty -> "The Engine is paired. Its first values arrive in a few seconds."
    else -> null
}

/** The figures, the cores and the charts of one Engine. The charts of an Engine that stopped answering stay. */
@Composable internal fun EngineCharts(section: MetricSection, view: EngineView, spans: List<ChartSpan>, largeTitle: String) {
    val time = section.view
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val note = engineText(view.state, view.empty)
        if (note != null) SectionText(note, failed = view.state.status != EngineMetricStatus.Reading && view.state.status != EngineMetricStatus.Waiting)
        if (!view.empty) {
            val figures = remember(view, time.from, time.to) { hardwareFigures(view.bands, view.state, time) }
            SectionFigures(figures)
        }
        if (view.cores.isNotEmpty()) CoreMap(section, view)
        SectionCharts(section, view.charts, spans, largeTitle)
    }
}

@Composable private fun CoreMap(section: MetricSection, view: EngineView) {
    val answer = section.answer
    val cores = view.cores
    var all by remember(section) { mutableStateOf(cores.size <= MOST_CORES) }
    val ranking = remember(section) { SteadyRanking<String>() }
    val rows = remember(cores, all) {
        if (all || cores.size <= MOST_CORES) cores
        else busiestCores(cores, ranking, answer?.askedFrom ?: section.view.from, answer?.askedTo ?: section.view.to)
    }
    val from = section.view.from
    val to = section.view.to
    val note = remember(rows, from, to) {
        listOfNotNull(if (rows.size < cores.size) "the ${rows.size} busiest of ${cores.size}" else null, resolutionText(rows.map { it.band }, from, to))
            .joinToString(" · ").ifEmpty { null }
    }
    MetricHeatmap("Every CPU core", rows, MetricUnit.Fraction, section.view, top = 1.0, note = note) {}
    if (cores.size > MOST_CORES) MiniAction(if (all) "Show the busiest $BUSIEST_CORES" else "Show all ${cores.size} cores") { all = !all }
}

/** Shown once, in the Hardware view only: what an Engine would add, and a way to set it up where there is one. */
@Composable internal fun EngineOffer(onSetUpEngine: (() -> Unit)?) = TechPanel {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Hardware details come from the RingMASTER Engine", fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
        Text("Proxmox does not measure these itself. A RingMASTER Engine on this node adds the load of every CPU core, temperatures, fans, " +
            "clock speed, and the traffic of each disk and network port.", fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
        if (onSetUpEngine != null) MiniAction("Set up the Engine", primary = true, onClick = onSetUpEngine)
    }
}
