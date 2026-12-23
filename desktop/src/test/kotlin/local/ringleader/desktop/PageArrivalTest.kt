package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import local.ringleader.core.ScanInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How a page that is slow to build comes in: the whole fade is seen, and what the page reads waits until it stands. */
class PageArrivalTest {
    private class Run(val scene: ImageComposeScene) {
        var clock = 0L
        suspend fun frame(ms: Long = FRAME_MS) { clock += ms * 1_000_000L; scene.render(clock).close(); yield() }
    }

    private fun host(target: MutableState<String>, fade: PageFade, reduce: Boolean = false, page: @Composable (String) -> Unit,
                     body: suspend Run.() -> Unit) = runSceneTest {
        val scene = ImageComposeScene(200, 100, Density(1f), coroutineContext = coroutineContext) {
            CompositionLocalProvider(LocalReduceMotion provides reduce) {
                PageTransitionHost(target.value, Modifier.fillMaxSize(), fade = fade) { name ->
                    Box(Modifier.fillMaxSize().background(if (name == "A") Color.Red else Color.Blue)) { page(name) }
                }
            }
        }
        try { Run(scene).apply { repeat(3) { frame() } }.body() } finally { scene.close() }
    }

    @Test fun aSlowPageDoesNotEatTheStartOfItsOwnFade() {
        val target = mutableStateOf("A"); val fade = PageFade(); var built = false
        host(target, fade, page = { if (it == "B") SideEffect { built = true } }) {
            target.value = "B"
            repeat(10) { if (!built) frame() }
            assertTrue(built, "the new page was built")
            // Building it took eleven frames' worth of time: the next frame comes that much later.
            frame(80)
            assertEquals(0f, fade.progress, "the old page is still whole after the slow frame")
            val seen = ArrayList<Float>()
            repeat(40) { frame(); seen += fade.progress }
            val steps = seen.zipWithNext { a, b -> b - a }
            // The curve itself moves by up to .148 in a 7 ms frame, where it is steepest. The old clock began with a jump past .8.
            assertTrue(steps.max() < .16f, "no step of the fade is a jump: $seen")
            assertTrue(seen.count { it > 0f && it < 1f } >= 20, "the whole fade is seen: $seen")
            assertEquals(1f, fade.progress); assertNull(fade.picture)
        }
    }

    @Test fun aPageIsSettledOnlyWhenItsFadeIsOver() {
        val target = mutableStateOf("A"); val fade = PageFade(); var settled: (() -> Boolean)? = null
        host(target, fade, page = { settled = LocalPageSettled.current }) {
            assertTrue(settled!!(), "nothing is changing")
            target.value = "B"
            repeat(6) { frame() }
            assertTrue(!settled!!(), "the page is still coming in")
            repeat(40) { frame() }
            assertTrue(settled!!())
        }
    }

    @Test fun reduceMotionHasNothingToWaitFor() {
        val target = mutableStateOf("A"); var settled: (() -> Boolean)? = null
        host(target, PageFade(), reduce = true, page = { settled = LocalPageSettled.current }) {
            target.value = "B"; frame()
            assertTrue(settled!!())
        }
    }

    /** There and back within a frame: the change is dropped, and the fade it interrupted still ends. */
    @Test fun aChangeTakenBackAtOnceLeavesNoPictureBehind() {
        val target = mutableStateOf("A"); val fade = PageFade()
        host(target, fade, page = {}) {
            target.value = "B"
            repeat(12) { frame() }
            assertTrue(fade.progress > 0f && fade.progress < 1f, "in the middle of the fade: ${fade.progress}")
            target.value = "C"
            clock += FRAME_MS * 1_000_000L; scene.render(clock).close()
            target.value = "B"
            repeat(80) { frame() }
            assertEquals(1f, fade.progress); assertNull(fade.picture)
        }
    }

    @Test fun theNetworksWaitForThePageButNeverForAPageThatIsGone() = kotlinx.coroutines.runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val env = FakeScanEnvironment(listOf(ScanInterface("Ethernet", "192.0.2.8", 24)))
        try {
            val stands = CompletableDeferred<Unit>()
            val session = quietSession(scope, env)
            session.refresh(settled = { stands.await() })
            withTimeout(5_000) { while (env.cardReads == 0) delay(5) }
            delay(50)
            assertNull(session.cards, "read, but not shown while the page comes in")
            stands.complete(Unit)
            withTimeout(5_000) { while (session.reading) delay(5) }
            assertEquals(1, session.cards?.size)

            val left = quietSession(scope, FakeScanEnvironment(listOf(ScanInterface("Ethernet", "192.0.2.8", 24))))
            left.refresh(settled = { CompletableDeferred<Unit>().await() })
            withTimeout(5_000) { while (left.reading) delay(5) }
            assertEquals(1, left.cards?.size, "the read ends although the page never settled")
        } finally { scope.cancel() }
    }

    private companion object { const val FRAME_MS = 7L }
}
