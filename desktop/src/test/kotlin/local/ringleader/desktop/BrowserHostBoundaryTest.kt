@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
@file:Suppress("DEPRECATION", "INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package local.ringleader.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import local.ringleader.core.BluetoothScanner
import local.ringleader.core.BtScan
import local.ringleader.desktop.web.WebOptions
import local.ringleader.desktop.web.WebServer

/** A browser session acts on servers, never on the computer RingMASTER runs on. No real clipboard, radio or browser is used. */
class BrowserHostBoundaryTest {
    private class Scene(val scene: ImageComposeScene) {
        private var now = 0L
        suspend fun step(frames: Int = 6) = repeat(frames) { now += 16; scene.render(now * 1_000_000L).close(); yield() }
        fun nodes(): List<SemanticsNode> {
            val out = mutableListOf<SemanticsNode>()
            fun visit(node: SemanticsNode) { out += node; node.children.forEach(::visit) }
            scene.semanticsOwners.forEach { visit(it.rootSemanticsNode) }
            return out
        }
        fun has(text: String) = nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
        fun click(text: String) {
            val node = nodes().firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } &&
                    n.config.getOrNull(SemanticsActions.OnClick) != null
            } ?: return
            node.config[SemanticsActions.OnClick].action?.invoke()
        }
    }
    private fun inScene(host: AppHost, content: @Composable () -> Unit, check: suspend Scene.() -> Unit) = runSceneTest {
        val scene = ImageComposeScene(900, 700, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) { CompositionLocalProvider(LocalAppHost provides host, LocalReduceMotion provides true, content = content) }
        }
        try { Scene(scene).apply { step(); check() } } finally { scene.close() }
    }

    @Test fun eachBrowserSessionKeepsItsOwnClipboard() = runBlocking {
        val first = AppHost(true).sessionClipboard!!
        val second = AppHost(true).sessionClipboard!!
        assertNull(first.getText())
        first.setText(AnnotatedString("only here"))
        assertEquals("only here", first.getText()?.text)
        assertNull(second.getText())
        // Text fields use the newer interface; it must be the same store.
        second.setClipEntry(first.getClipEntry())
        assertEquals("only here", second.getText()?.text)
        assertNull(DesktopAppHost().sessionClipboard, "the desktop keeps the system clipboard")
    }

    @Test fun pagesDialogsAndPopupLayersAllGetTheSessionClipboard() {
        val host = AppHost(true)
        var pageOld: ClipboardManager? = null; var pageNew: Clipboard? = null
        var dialogOld: ClipboardManager? = null; var dialogNew: Clipboard? = null
        inScene(host, {
            SessionClipboardScope {
                pageOld = LocalClipboardManager.current; pageNew = LocalClipboard.current
                TechDialog("Sample", onDismiss = {}) { dialogOld = LocalClipboardManager.current; dialogNew = LocalClipboard.current }
            }
        }) {
            for (seen in listOf(pageOld, pageNew, dialogOld, dialogNew)) assertSame<Any?>(host.sessionClipboard, seen)
        }
    }

    @Test fun consoleKeysAndRevealStayInTheirOwnSession() {
        val first = AppHost(true).input; val second = AppHost(true).input
        assertSame(DesktopAppHost().input, WindowInput.desktop)
        first.captured = true
        val zoomless = KeyEvent(Key.F5, KeyEventType.KeyDown)
        assertFalse(Shortcuts.handle(zoomless, { true }, null, first), "its console owns the key")
        assertTrue(Shortcuts.handle(zoomless, { true }, null, second), "another session still has its shortcuts")
        Shortcuts.handle(KeyEvent(Key.AltLeft, KeyEventType.KeyDown), null, null, first)
        assertTrue(first.revealHeld)
        assertFalse(second.revealHeld); assertFalse(WindowInput.desktop.revealHeld)
    }

    @Test fun bluetoothNeverScansFromABrowserSession() {
        val scans = AtomicInteger()
        val scanner = object : BluetoothScanner {
            override val platform = "Windows sample"
            override fun scan(seconds: Int): BtScan { scans.incrementAndGet(); error("not expected") }
        }
        inScene(AppHost(true, hostActions = true), { BluetoothScreen(scanner) }) {
            assertTrue(has(BLUETOOTH_DESKTOP_ONLY))
            click("Scan"); step()
            assertEquals(0, scans.get())
        }
    }

    @Test fun diagnosticsAreRefusedBeforeAnythingIsReadOrCopied() = runBlocking {
        val host = AppHost(true)
        val said = mutableListOf<String>()
        val scope = CoroutineScope(Job())
        exportDiagnosticsBundle(scope, host, host.sessionClipboard!!, emptyList()) { said += it }
        assertEquals(listOf(DIAGNOSTICS_DESKTOP_ONLY), said)
        assertNull(host.sessionClipboard!!.getText())
        assertTrue(scope.coroutineContext[Job]!!.children.none(), "no work was started")
        scope.cancel()
    }

    @Test fun theDesktopServerStartsStopsAndStaysClosedAfterQuit() {
        val made = AtomicInteger()
        val serve = BrowserServe { made.incrementAndGet(); WebServer(WebOptions(port = 0), key = null) }
        try {
            serve.start(); serve.start()
            assertEquals(1, made.get(), "a second start while serving does nothing")
            val server = assertIs<BrowserServeState.Serving>(serve.state.value).server
            assertNotNull(server.link.value)
            serve.stop()
            assertEquals(BrowserServeState.Stopped(), serve.state.value)
            assertNull(server.link.value)
            serve.start()
            assertIs<BrowserServeState.Serving>(serve.state.value)
        } finally { serve.close() }
        assertEquals(BrowserServeState.Stopped(), serve.state.value)
        serve.start()
        assertEquals(BrowserServeState.Stopped(), serve.state.value, "nothing starts once the app is quitting")
        assertEquals(2, made.get())
    }

    @Test fun aFailedStartSaysWhatToDoWithoutCommandLineFlags() {
        val serve = BrowserServe { throw IllegalStateException("Choose one with --port.", java.net.BindException()) }
        serve.start()
        val problem = assertNotNull(assertIs<BrowserServeState.Stopped>(serve.state.value).problem)
        assertContains(problem, "in use or reserved"); assertFalse("--" in problem)
        assertEquals("The browser server could not start (IllegalArgumentException).", browserStartProblem(IllegalArgumentException("private detail")))
    }
}
