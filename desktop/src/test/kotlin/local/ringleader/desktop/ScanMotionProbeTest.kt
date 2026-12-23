package local.ringleader.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import local.ringleader.core.NetworkPlan
import local.ringleader.core.NetworkProgress
import local.ringleader.core.ScanInterface
import local.ringleader.core.ScanNetwork
import org.jetbrains.skia.Bitmap
import kotlin.test.Test

/**
 * Opt-in measurement of the Scan page's motion at 144 frames a second (RINGMASTER_MOTION_PROBE=1), printed to the test output.
 * The clock is honest: a frame that took longer to draw than its slot moves the clock by the slots it used, as a screen would.
 * Drawn on the CPU, so compare two versions of the app with each other and not with a window.
 */
class ScanMotionProbeTest {
    private val cards = listOf(ScanInterface("Ethernet", "192.0.2.8", 24), ScanInterface("Wi-Fi", "198.51.100.8", 24))

    private class Run(val scene: ImageComposeScene) {
        var clock = 0L; var lastMs = 0.0
        suspend fun frame(look: (Bitmap) -> Unit = {}) {
            clock += SLOT * maxOf(1L, Math.ceil(lastMs * 1e6 / SLOT).toLong())
            val started = System.nanoTime()
            val image = scene.render(clock)
            lastMs = (System.nanoTime() - started) / 1e6
            val bitmap = Bitmap.makeFromImage(image)
            try { look(bitmap) } finally { bitmap.close(); image.close() }
            yield()
        }
    }

    private fun page(body: suspend Run.(ScanSession, PageFade, (String) -> Unit) -> Unit) = runSceneTest {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val session = quietSession(scope, FakeScanEnvironment(cards)); val fade = PageFade(); val target = mutableStateOf("Desk")
        val scene = ImageComposeScene(1600, 900, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) { CompositionLocalProvider(LocalReduceMotion provides false) {
                ProvideMotionSystem(tierOverride = MotionTier.Full) { Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                    PageTransitionHost(target.value, Modifier.fillMaxSize().padding(16.dp), direction = ::pageDirection, fade = fade) { name ->
                        if (name == "Scan") ScanScreen(session, emptyList()) {} else Box(Modifier.fillMaxSize())
                    }
                } }
            } }
        }
        try { Run(scene).apply { repeat(5) { frame() } }.body(session, fade) { target.value = it } } finally { scene.close(); scope.cancel() }
    }

    @Test fun measure() {
        if (System.getenv("RINGMASTER_MOTION_PROBE") != "1") return
        repeat(4) { run -> page { _, fade, open ->
            open("Scan")
            val seen = ArrayList<Float>(); val cost = ArrayList<Double>()
            var i = 0
            while (i++ < 120 && !(seen.size > 4 && fade.progress >= 1f)) { frame(); seen += fade.progress; cost += lastMs }
            val moving = seen.count { it > 0f && it < 1f }
            println("PROBE open run $run: fade frames $moving, largest step %.3f, first progress %.3f, worst frame %.1f ms".format(
                (listOf(0f) + seen.dropWhile { it >= 1f }).zipWithNext { a, b -> b - a }.max(),
                seen.firstOrNull { it > 0f && it < 1f } ?: 1f, cost.max()))
        } }
        val plan = NetworkPlan(listOf(ScanNetwork(cards[0], "192.0.2.0/24", null, (1..254).map { "192.0.2.$it" }, onLink = true)))
        repeat(3) { run -> page { session, _, open ->
            open("Scan"); repeat(60) { frame() }
            // The widest amber run of a finished bar says which line of the picture the bar is on.
            fun amber(b: Bitmap, y: Int) = (16 until 1584).count { x -> b.getColor(x, y) == AMBER }
            session.show(NetworkProgress(plan, 254), running = true); repeat(60) { frame() }
            var row = 0; frame { b -> row = (0 until 900).maxBy { amber(b, it) } }
            session.show(NetworkProgress(plan, 0), running = true); repeat(60) { frame() }
            val widths = ArrayList<Int>(); val cost = ArrayList<Double>()
            val began = clock
            while (clock - began < 1_500_000_000L) {
                val updates = (clock - began) / 50_000_000L
                session.show(NetworkProgress(plan, (updates * 6).toInt().coerceAtMost(254)), running = true, seconds = 1)
                frame { widths += amber(it, row) }; cost += lastMs
            }
            val steps = widths.drop(20).zipWithNext { a, b -> b - a }
            println("PROBE scan run $run: ${steps.size} frames, bar moved in ${steps.count { it > 0 }}, " +
                "largest step ${steps.max()} px, median frame %.1f ms, worst %.1f ms".format(
                cost.sorted()[cost.size / 2], cost.max()))
        } }
    }

    private companion object {
        const val SLOT = 6_944_444L
        val AMBER: Int get() = Tech.Amber.let { c ->
            (0xFF shl 24) or ((c.red * 255 + .5f).toInt() shl 16) or ((c.green * 255 + .5f).toInt() shl 8) or (c.blue * 255 + .5f).toInt()
        }
    }
}
