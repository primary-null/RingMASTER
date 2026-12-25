package local.ringleader.desktop.metrics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.launch
import local.ringleader.core.metrics.archive.ARCHIVE_MB
import local.ringleader.core.metrics.archive.MetricArchives
import local.ringleader.desktop.AppData
import local.ringleader.desktop.LocalAppHost
import local.ringleader.desktop.MiniAction
import local.ringleader.desktop.MotionPreferences
import local.ringleader.desktop.SectionLabel
import local.ringleader.desktop.Tech
import local.ringleader.desktop.TechAction
import local.ringleader.desktop.TechDialog
import local.ringleader.desktop.TechSwitch

internal const val METRIC_HISTORY_ENABLED_KEY = "metricHistory.enabled"
internal const val METRIC_HISTORY_LIMIT_MB_KEY = "metricHistory.limitMb"
internal const val METRIC_HISTORY_DEFAULT_LIMIT_MB = 250

internal val METRIC_HISTORY_LIMITS = listOf(
    100 to "100 MB",
    250 to "250 MB",
    1024 to "1 GB",
)

internal fun normalizeMetricHistoryLimitMb(value: Int): Int =
    if (value == 100 || value == 250 || value == 1024) value else METRIC_HISTORY_DEFAULT_LIMIT_MB

/** Persisted metric history choices, kept beside the other motion and refresh preferences in `motion.txt`. */
internal object MetricHistoryPreference {
    var enabled by mutableStateOf(
        runCatching { MotionPreferences().option(METRIC_HISTORY_ENABLED_KEY, true) }.getOrDefault(true),
    )
        private set

    var limitMb by mutableStateOf(
        normalizeMetricHistoryLimitMb(
            runCatching { MotionPreferences().number(METRIC_HISTORY_LIMIT_MB_KEY, METRIC_HISTORY_DEFAULT_LIMIT_MB) }
                .getOrDefault(METRIC_HISTORY_DEFAULT_LIMIT_MB),
        ),
    )
        private set

    val limitBytes: Long get() = limitMb.toLong() * ARCHIVE_MB

    fun setEnabled(value: Boolean, prefs: MotionPreferences = MotionPreferences(), archives: MetricArchives? = null) {
        enabled = value
        prefs.put(METRIC_HISTORY_ENABLED_KEY, value)
        archives?.setEnabled(value)
    }

    fun setLimitMb(value: Int, prefs: MotionPreferences = MotionPreferences(), archives: MetricArchives? = null) {
        val next = normalizeMetricHistoryLimitMb(value)
        limitMb = next
        prefs.putNumber(METRIC_HISTORY_LIMIT_MB_KEY, next)
        archives?.setLimit(next.toLong() * ARCHIVE_MB)
    }

    /** In memory only, so a test can set choices without writing the owner's preferences. */
    fun preview(enabled: Boolean = true, limitMb: Int = METRIC_HISTORY_DEFAULT_LIMIT_MB) {
        this.enabled = enabled
        this.limitMb = normalizeMetricHistoryLimitMb(limitMb)
    }
}

/** App-wide metric archive on this computer, created lazily with the saved preferences. */
object MetricHistory {
    @Volatile private var created = false

    val archives: MetricArchives by lazy {
        created = true
        MetricArchives(
            root = AppData.configDir.resolve("metric-history"),
            limitBytes = MetricHistoryPreference.limitBytes,
            enabled = MetricHistoryPreference.enabled,
        ).also { opened ->
            // Every way out of the app ends here, so the readings of the last minutes are saved too.
            runCatching { Runtime.getRuntime().addShutdownHook(Thread({ opened.close() }, "ringmaster-metric-archive-close")) }
        }
    }

    /** Closes open archive handles before [AppData.clearAll] wipes the config folder. */
    suspend fun prepareForWipe() {
        if (created) archives.prepareForWipe()
    }
}

internal fun formatArchiveUsage(bytes: Long): String {
    val safe = maxOf(0L, bytes)
    val gb = 1024L * ARCHIVE_MB
    return when {
        safe == 0L -> "0 MB"
        safe < ARCHIVE_MB -> "< 1 MB"
        safe < gb -> "${(safe + ARCHIVE_MB / 2L) / ARCHIVE_MB} MB"
        else -> String.format(Locale.ROOT, "%.1f GB", safe.toDouble() / gb.toDouble())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MetricHistorySettings(
    archives: MetricArchives? = null,
    prefs: MotionPreferences = remember { MotionPreferences() },
) {
    if (LocalAppHost.current.web) return
    val store = archives ?: MetricHistory.archives
    val usageBytes by store.usage.collectAsState()
    val problem by store.problem.collectAsState()
    val enabled = MetricHistoryPreference.enabled
    val limitMb = MetricHistoryPreference.limitMb
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    SectionLabel("Metric history")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TechSwitch(
            checked = enabled,
            onChange = { MetricHistoryPreference.setEnabled(it, prefs, store) },
            modifier = Modifier.semantics { contentDescription = "Keep metric history on this computer" },
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Keep metric history on this computer", fontSize = 14.sp, color = Tech.Ink)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        METRIC_HISTORY_LIMITS.forEach { (mb, label) ->
            MiniAction(label, primary = limitMb == mb) {
                MetricHistoryPreference.setLimitMb(mb, prefs, store)
            }
        }
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Now using ${formatArchiveUsage(usageBytes)}", fontSize = 12.sp, fontFamily = Tech.Mono, color = Tech.Ink)
        MiniAction(if (deleting) "Deleting…" else "Delete saved history", enabled = !deleting) {
            confirmDelete = true
        }
    }
    problem?.let { Text(it, fontSize = 12.sp, color = Tech.Caution) }
    Text(
        "Values RingMASTER has read are kept for up to 90 days, on this computer only. Proxmox keeps its own history either way.",
        fontSize = 12.sp,
        color = Tech.Muted,
    )

    if (confirmDelete) {
        val cancel = remember { FocusRequester() }
        TechDialog(
            title = "Delete saved metric history?",
            onDismiss = { if (!deleting) confirmDelete = false },
            width = 440.dp,
            subtitle = "Charts will fall back to Proxmox's own history.",
            initialFocus = cancel,
            actions = {
                TechAction("Delete", active = true, enabled = !deleting) {
                    deleting = true
                    scope.launch {
                        store.deleteAll()
                        deleting = false
                        confirmDelete = false
                    }
                }
                TechAction("Cancel", Modifier.focusRequester(cancel), enabled = !deleting) {
                    confirmDelete = false
                }
            },
        ) {
            Text(
                "This deletes the metric history RingMASTER saved on this computer for all connections. Nothing on any server is changed.",
                fontSize = 13.sp,
                color = Tech.Ink,
            )
        }
    }
}
