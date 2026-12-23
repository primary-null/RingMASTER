@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.yield
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Frame-by-frame tests for [rememberSmoothFraction] and the waiting sweep of [TechProgress] at 144 Hz. */
class SmoothProgressTest {
    private val frame144Ns = 6_944_444L

    private fun runSmooth(
        initial: Float,
        reduce: Boolean = false,
        block: suspend (target: MutableFloatState, step: suspend () -> Float, clockNs: () -> Long) -> Unit,
    ) = runSceneTest {
        val target = mutableFloatStateOf(initial)
        var drawn = Float.NaN
        var clock = 0L
        val scene = ImageComposeScene(200, 20, Density(1f), coroutineContext = coroutineContext) {
            CompositionLocalProvider(LocalReduceMotion provides reduce) {
                val smooth = rememberSmoothFraction(target.floatValue)
                Canvas(Modifier.fillMaxSize()) { drawn = smooth.value }
            }
        }
        try {
            suspend fun step(): Float {
                clock += frame144Ns
                scene.render(clock).close()
                yield()
                return drawn
            }
            block(target, ::step) { clock }
        } finally {
            scene.close()
        }
    }

    @Test fun firstFrameShowsTargetAtOnceAndClampsInput() {
        assertEquals(0f, clampProgress(Float.NaN))
        assertEquals(0f, clampProgress(-0.5f))
        assertEquals(1f, clampProgress(1.5f))
        assertEquals(0.42f, clampProgress(0.42f), 1e-6f)
        runSmooth(0.42f) { _, step, _ ->
            assertEquals(0.42f, step(), 1e-4f)
            assertEquals(0.42f, step(), 1e-4f)
        }
    }

    @Test fun steppedUpdatesMoveEvenlyAt144HzAndNeverOvershoot() {
        runSmooth(0f) { target, step, clockNs ->
            assertEquals(0f, step(), 1e-4f)
            var nextBumpNs = clockNs()
            val samples = mutableListOf<Float>()
            repeat(120) {
                if (clockNs() >= nextBumpNs && target.floatValue < 0.9f) {
                    target.floatValue = (target.floatValue + 0.02f).coerceAtMost(1f)
                    nextBumpNs += 50_000_000L
                }
                val value = step()
                assertTrue(value <= target.floatValue + 1e-5f, "never above target: $value > ${target.floatValue}")
                samples += value
            }
            val steady = samples.drop(40)
            val deltas = steady.zipWithNext { a, b -> b - a }
            deltas.forEach { d -> assertTrue(d >= -1e-6f, "monotonic non-decreasing: step $d") }
            val positive = deltas.filter { it > 1e-6f }.sorted()
            assertTrue(positive.size >= deltas.size * 95 / 100, "rises on every 6.94 ms frame: ${positive.size}/${deltas.size}")
            val median = positive[positive.size / 2]
            assertTrue(positive.last() <= median * 1.6f, "even per-frame steps: max=${positive.last()}, median=$median")
            assertTrue(samples.last() > 0.25f, "tracks the rising target: ended at ${samples.last()}")
        }
    }

    @Test fun lowerTargetIsShownAtOnce() {
        runSmooth(0.6f) { target, step, _ ->
            assertEquals(0.6f, step(), 1e-4f)
            target.floatValue = 0.1f
            assertEquals(0.1f, step(), 1e-4f)
            assertEquals(0.1f, step(), 1e-4f)
        }
    }

    @Test fun reduceMotionJumpsStraightToTarget() {
        runSmooth(0.1f, reduce = true) { target, step, _ ->
            assertEquals(0.1f, step(), 1e-4f)
            target.floatValue = 0.75f
            assertEquals(0.75f, step(), 1e-4f)
            target.floatValue = 0.2f
            assertEquals(0.2f, step(), 1e-4f)
        }
    }

    @Test fun waitingHighlightStaysInsideFilledPart() {
        for (i in 0..100) {
            val (start, end) = sweepSpan(100f, i / 100f)
            assertTrue(start in 0f..100f && end in start..100f, "sweepSpan($i%): $start..$end")
        }
        runSceneTest {
            var clock = 0L
            val scene = ImageComposeScene(200, 20, Density(1f), coroutineContext = coroutineContext) {
                CompositionLocalProvider(LocalReduceMotion provides false, LocalWindowActive provides true) {
                    Box(Modifier.fillMaxSize()) { TechProgress(fraction = 0.5f, waiting = true) }
                }
            }
            try {
                fun readRow(atNanos: Long): IntArray {
                    val image = scene.render(atNanos)
                    try {
                        val bitmap = Bitmap.makeFromImage(image)
                        try {
                            return IntArray(200) { x -> bitmap.getColor(x, 1) }
                        } finally {
                            bitmap.close()
                        }
                    } finally {
                        image.close()
                    }
                }
                val first = readRow(clock)
                yield()
                val baseFill = first[50]
                val baseTrack = first[150]
                assertNotEquals(baseFill, baseTrack, "filled amber differs from unfilled track")
                var sawHighlight = false
                repeat(40) { frame ->
                    clock += 40_000_000L
                    val row = readRow(clock)
                    yield()
                    for (x in 100 until 200) {
                        assertEquals(baseTrack, row[x], "frame $frame painted past the fill at x=$x")
                    }
                    if ((0 until 100).any { x -> row[x] != baseFill }) sawHighlight = true
                }
                assertTrue(sawHighlight, "waiting highlight moved along the filled half")
            } finally {
                scene.close()
            }
        }
    }
}
