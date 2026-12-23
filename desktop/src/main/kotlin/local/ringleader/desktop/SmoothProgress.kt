package local.ringleader.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.first

/** Longer than the 50 ms between two updates of a scan, so the movement never stops between them. */
internal const val PROGRESS_FOLLOW_MS = 110

/** A tenth of a pixel on a bar a thousand pixels wide. */
private const val MIN_MOVE = 1e-4f

/** One loop of the waiting highlight across the filled part of a paused progress bar. */
internal const val WAITING_SWEEP_MS = 1400

/** Coerces a progress value into `0..1`, treating `NaN` as `0`. */
internal fun clampProgress(value: Float): Float = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)

/**
 * Start and end x coordinates of a segment travelling across `0..span` at linear [phase] (`0..1`).
 * Always clamped to `0..span`, so a waiting highlight never paints past the filled bar.
 */
internal fun sweepSpan(span: Float, phase: Float, segmentFraction: Float = 0.28f): Pair<Float, Float> {
    if (span <= 0f) return 0f to 0f
    val p = clampProgress(phase)
    val segment = span * segmentFraction.coerceIn(0f, 1f)
    val rawStart = -segment + (span + segment) * p
    return rawStart.coerceIn(0f, span) to (rawStart + segment).coerceIn(0f, span)
}

/**
 * [target] followed at an even pace. One movement that is steered by each new target, not an animation started again for each:
 * a restarted animation stands still for its first frame (one in seven at 144 Hz), and an eased one pulses as well.
 * A target that goes DOWN is a new run, so it is shown at once instead of sliding backwards. Reduce motion shows every value at once.
 * Returns the State itself: read it inside a draw block, so a frame repaints and does not recompose.
 */
@Composable internal fun rememberSmoothFraction(target: Float): State<Float> {
    val goal by rememberUpdatedState(clampProgress(target))
    val reduced by rememberUpdatedState(LocalReduceMotion.current || LocalMotion.current.reduced)
    val shown = remember { mutableFloatStateOf(goal) }
    LaunchedEffect(shown) {
        while (true) {
            // Asks for no frames while there is nothing to move.
            snapshotFlow { goal != shown.floatValue }.first { it }
            var last = withFrameNanos { it }
            var aim = Float.NaN
            var perNano = 0f
            // A difference too small to see is not walked: its steps could round to nothing and ask for frames for ever.
            while (goal - shown.floatValue > MIN_MOVE && !reduced) {
                if (goal != aim) { aim = goal; perNano = (aim - shown.floatValue) / (PROGRESS_FOLLOW_MS * 1_000_000f) }
                val now = withFrameNanos { it }
                shown.floatValue = minOf(aim, shown.floatValue + perNano * (now - last))
                last = now
            }
            // Reached, lowered, or Reduce motion: the value itself.
            shown.floatValue = goal
        }
    }
    return remember(shown) { derivedStateOf { if (reduced) goal else minOf(shown.floatValue, goal) } }
}
