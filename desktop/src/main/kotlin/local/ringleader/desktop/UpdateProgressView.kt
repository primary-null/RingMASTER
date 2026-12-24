package local.ringleader.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import local.ringleader.core.OfferedUpdate
import local.ringleader.core.UpdateInstallState
import local.ringleader.core.UpdateStep
import local.ringleader.core.updateAssetName

internal val LocalUpdateAnimationVisible = staticCompositionLocalOf { true }

internal fun updateBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

internal fun updateTime(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
}

private enum class StepMark(val label: String, val icon: String) {
    Waiting("Waiting", "○"), Current("Now", "◉"), Done("Done", "✓"),
    Ready("Ready", "◇"), Failed("Failed", "!"), Cancelled("Cancelled", "×"),
}

private fun UpdateInstallState.currentStep(): UpdateStep = when (this) {
    UpdateInstallState.Preparing, is UpdateInstallState.Downloading, UpdateInstallState.Cancelled -> UpdateStep.Download
    is UpdateInstallState.Verifying -> if (beforeInstall) UpdateStep.Install else UpdateStep.Verify
    UpdateInstallState.ReadyToRestart, UpdateInstallState.Installing -> UpdateStep.Install
    UpdateInstallState.Restarting, is UpdateInstallState.Done -> UpdateStep.Restart
    is UpdateInstallState.Failed -> stage
}

private fun UpdateInstallState.mark(step: UpdateStep): StepMark = when {
    this is UpdateInstallState.Done && !rebootRequired -> StepMark.Done
    step < currentStep() -> StepMark.Done
    step > currentStep() -> StepMark.Waiting
    this is UpdateInstallState.Failed -> StepMark.Failed
    this == UpdateInstallState.Cancelled -> StepMark.Cancelled
    this == UpdateInstallState.ReadyToRestart || this is UpdateInstallState.Done -> StepMark.Ready
    else -> StepMark.Current
}

internal fun updateProgressTitle(state: UpdateInstallState, handingOff: Boolean = false): String = when (state) {
    UpdateInstallState.Preparing -> "Preparing update"
    is UpdateInstallState.Downloading -> "Downloading package"
    is UpdateInstallState.Verifying -> if (state.beforeInstall) "Checking saved package again" else "Verifying package"
    UpdateInstallState.ReadyToRestart -> if (handingOff) "Preparing to close RingMASTER" else "Ready to restart"
    UpdateInstallState.Installing -> "Installing update"
    UpdateInstallState.Restarting -> "Reopening RingMASTER"
    is UpdateInstallState.Done -> if (state.rebootRequired) "Windows restart required" else "Updated to ${state.version}"
    is UpdateInstallState.Failed -> "Update stopped"
    UpdateInstallState.Cancelled -> "Download cancelled"
}

/** The settings pane and the detached window render the same stages and signed package details. */
@Composable
internal fun UpdateProgressView(
    version: String,
    offer: OfferedUpdate,
    state: UpdateInstallState,
    handingOff: Boolean = false,
    interruption: List<String> = emptyList(),
    actions: @Composable FlowRowScope.() -> Unit = {},
) {
    val downloading = state as? UpdateInstallState.Downloading
    val downloaded = state.mark(UpdateStep.Download) == StepMark.Done
    val fraction = downloading?.let { (it.bytes.toDouble() / it.total).toFloat().coerceIn(0f, 1f) } ?: if (downloaded) 1f else 0f
    val color = when (state) {
        is UpdateInstallState.Failed -> Tech.Red
        is UpdateInstallState.Done -> Tech.Green
        else -> Tech.Amber
    }
    var notes by remember(offer.manifest.version) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(Tech.Panel, Tech.Control).border(1.dp, Tech.Edge, Tech.Control).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("$version → ${offer.manifest.version}", fontSize = 19.sp, color = Tech.Ink, fontWeight = FontWeight.SemiBold)
        UpdateTrack(state)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            UpdateRing(state, fraction, if (color == Tech.Amber) Tech.Motion else color)
            Column(Modifier.widthIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    updateProgressTitle(state, handingOff), Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                        if (state == UpdateInstallState.Installing) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                    },
                    fontSize = 16.sp, color = color, fontWeight = FontWeight.SemiBold,
                )
                Text(updateAssetName(offer.asset), fontSize = 12.sp, color = Tech.Ink)
                Text(
                    downloading?.let { "${updateBytes(it.bytes)} of ${updateBytes(it.total)}" } ?: updateBytes(offer.asset.size),
                    fontSize = 12.sp, fontFamily = Tech.Mono, color = Tech.Muted,
                )
                if (downloading != null) {
                    val details = listOfNotNull(
                        "${updateBytes(downloading.rate)}/s".takeIf { downloading.rate > 0 },
                        downloading.eta?.let { "${updateTime(it)} left" },
                    )
                    if (details.isNotEmpty()) Text(details.joinToString(" · "), fontSize = 12.sp, color = Tech.Muted)
                }
            }
        }
        // What went wrong and what to do come before the package details.
        if (state is UpdateInstallState.Failed) {
            Text(state.reason, fontSize = 13.sp, color = Tech.Red)
            Text(state.next, fontSize = 13.sp, color = Tech.Ink)
            state.command?.let { command ->
                val clipboard = LocalClipboardManager.current
                SelectionContainer { Text(command, fontSize = 12.sp, fontFamily = Tech.Mono, color = Tech.Ink) }
                MiniAction("Copy command") { clipboard.setText(AnnotatedString(command)) }
            }
        }
        UpdateVerification(offer, state)
        when {
            state == UpdateInstallState.ReadyToRestart && interruption.isNotEmpty() ->
                interruption.forEach { Text(it, fontSize = 12.sp, color = Tech.Ink) }
            state == UpdateInstallState.Installing && offer.asset.platform != "windows-x64-msi" ->
                Text("Your system may ask for your password.", fontSize = 12.sp, color = Tech.Muted)
            state is UpdateInstallState.Done && state.rebootRequired ->
                Text("Restart Windows when convenient, then open RingMASTER.", fontSize = 13.sp, color = Tech.Ink)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            actions()
            MiniAction(if (notes) "Hide release notes" else "Release notes") { notes = !notes }
        }
        if (notes) SelectionContainer { Text(offer.manifest.notes.ifBlank { "No release notes." }, fontSize = 13.sp, color = Tech.Ink) }
    }
}

/** The four stages in a line, or two by two where the width or a large text size leaves no room. */
@Composable private fun UpdateTrack(state: UpdateInstallState) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val perRow = if (maxWidth < 380.dp * LocalDensity.current.fontScale) 2 else 4
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        UpdateStep.entries.chunked(perRow).forEach { steps ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                steps.forEach { step -> UpdateStepCell(step, state.mark(step), Modifier.weight(1f)) }
            }
        }
    }
}

@Composable private fun UpdateStepCell(step: UpdateStep, mark: StepMark, modifier: Modifier) {
    val color = when (mark) {
        StepMark.Done -> Tech.Green
        StepMark.Current, StepMark.Ready -> Tech.Motion
        StepMark.Failed -> Tech.Red
        StepMark.Cancelled, StepMark.Waiting -> Tech.Muted
    }
    val bar by animateColorAsState(if (mark == StepMark.Waiting) Tech.Edge else color, LocalMotion.current.fade(MotionDur.Short))
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Box(Modifier.fillMaxWidth().height(3.dp).background(bar))
        Spacer(Modifier.height(3.dp))
        Text(step.name, fontSize = 13.sp, color = if (mark == StepMark.Waiting) Tech.Muted else Tech.Ink, fontWeight = FontWeight.Medium)
        Text("${mark.icon} ${mark.label}", fontSize = 11.sp, color = color)
    }
}

@Composable private fun UpdateVerification(offer: OfferedUpdate, state: UpdateInstallState) {
    val verifying = state is UpdateInstallState.Verifying
    val matched = state.mark(UpdateStep.Verify) == StepMark.Done && !verifying
    val verifyFailed = state is UpdateInstallState.Failed && state.stage == UpdateStep.Verify
    Text("Release signature verified", fontSize = 12.sp, color = Tech.Green)
    if (verifying || matched || verifyFailed) {
        val label = when {
            matched -> "SHA-256 matched"
            verifyFailed -> "Package verification failed"
            else -> "Matching SHA-256"
        }
        Text(label, fontSize = 12.sp, color = if (matched) Tech.Green else Tech.Ink)
        SelectionContainer { Text(offer.asset.sha256, fontSize = 12.sp, fontFamily = Tech.Mono, color = Tech.Muted, softWrap = true) }
    }
}

private const val RING_PARTS = 36

/**
 * The centrepiece: segments fill as bytes arrive. An installer reports no progress, so installing shows a short run of
 * segments travelling round instead of a made-up number, and only while that stage is on screen.
 */
@Composable private fun UpdateRing(state: UpdateInstallState, progress: Float, accent: Color) {
    val downloading = state is UpdateInstallState.Downloading
    val busy = state == UpdateInstallState.Installing || state == UpdateInstallState.Restarting
    val ease = LocalUpdateAnimationVisible.current && LocalMotion.current.full && !LocalReduceMotion.current
    val smooth = if (ease && downloading) animateFloatAsState(progress, tween(140), label = "Package bytes").value else progress
    val travel = if (ease && busy) rememberInfiniteTransition(label = "Installing").animateFloat(
        0f, RING_PARTS.toFloat(), infiniteRepeatable(tween(2_600, easing = LinearEasing)), label = "Installing",
    ) else null
    val edge = Tech.Edge
    val word = when (state) {
        is UpdateInstallState.Downloading -> "${(progress * 100).toInt()}%"
        is UpdateInstallState.Done -> if (state.rebootRequired) "Restart" else "Done"
        is UpdateInstallState.Failed -> "Stopped"
        is UpdateInstallState.Verifying -> "Checking"
        UpdateInstallState.ReadyToRestart -> "Ready"
        UpdateInstallState.Installing -> "Installing"
        UpdateInstallState.Restarting -> "Opening"
        UpdateInstallState.Preparing -> "Starting"
        UpdateInstallState.Cancelled -> "Cancelled"
    }
    Box(Modifier.size(132.dp).semantics {
        if (downloading) progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val outer = size.minDimension / 2 - 2.dp.toPx()
            val inner = outer - 14.dp.toPx()
            val head = travel?.value
            repeat(RING_PARTS) { i ->
                val fill = when {
                    head != null -> (1f - ((head - i + RING_PARTS) % RING_PARTS) / 10f).coerceIn(0f, 1f)
                    busy -> if (i % 3 == 0) 1f else 0f
                    else -> (smooth * RING_PARTS - i).coerceIn(0f, 1f)
                }
                val angle = Math.toRadians(i * 360.0 / RING_PARTS - 90)
                val along = Offset(cos(angle).toFloat(), sin(angle).toFloat())
                drawLine(lerp(edge, accent, fill), center + along * inner, center + along * outer, 5.dp.toPx())
            }
        }
        val number = downloading
        Text(word, color = Tech.Ink, fontSize = if (number) 24.sp else 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
