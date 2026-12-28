package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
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

/** A page can defer work while it slides in, without holding the work if the page goes away. */
class PageArrivalTest {
    private class Run(val scene: ImageComposeScene) {
        var clock = 0L
        suspend fun frame() { clock += FRAME_MS * 1_000_000L; scene.render(clock).close(); yield() }
    }

    private fun host(target: MutableState<String>, reduce: State<Boolean> = mutableStateOf(false), page: @Composable (String) -> Unit,
                     body: suspend Run.() -> Unit) = runSceneTest {
        val scene = ImageComposeScene(200, 100, Density(1f), coroutineContext = coroutineContext) {
            CompositionLocalProvider(LocalReduceMotion provides reduce.value) {
                PageTransitionHost(target.value, Modifier.fillMaxSize(), direction = { a, b -> b.compareTo(a) }) { name ->
                    Box(Modifier.fillMaxSize().background(if (name == "A") Color.Red else Color.Blue)) { page(name) }
                }
            }
        }
        try { Run(scene).apply { repeat(3) { frame() } }.body() } finally { scene.close() }
    }

    @Test fun aPageIsSettledOnlyWhenItsSlideIsOver() {
        val target = mutableStateOf("A"); var settled: (() -> Boolean)? = null
        host(target, page = { settled = LocalPageSettled.current }) {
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
        host(target, reduce = mutableStateOf(true), page = { settled = LocalPageSettled.current }) {
            target.value = "B"; frame()
            assertTrue(settled!!())
        }
    }

    @Test fun enablingReduceMotionSettlesAnInFlightPage() {
        val target = mutableStateOf("A"); val reduce = mutableStateOf(false)
        var settled: (() -> Boolean)? = null
        host(target, reduce = reduce, page = { settled = LocalPageSettled.current }) {
            target.value = "B"
            frame()
            val waiting = settled!!
            assertTrue(!waiting(), "work can still wait for the slide")
            reduce.value = true
            frame()
            assertTrue(waiting(), "work already waiting can now continue")
        }
    }

    @Test fun returningToThePreviousPageSettlesAfterAnInterruptedSlide() {
        val target = mutableStateOf("A"); var settled: (() -> Boolean)? = null
        host(target, page = { settled = LocalPageSettled.current }) {
            target.value = "B"
            repeat(6) { frame() }
            assertTrue(!settled!!(), "B is still arriving")
            target.value = "A"
            frame()
            assertTrue(!settled!!(), "A starts its own slide")
            repeat(40) { frame() }
            assertTrue(settled!!(), "A settles")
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
