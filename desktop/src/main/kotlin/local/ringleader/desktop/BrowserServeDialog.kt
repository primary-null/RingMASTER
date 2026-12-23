package local.ringleader.desktop
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.desktop.web.*

/** What Settings shows about the browser server the desktop app runs. */
internal sealed interface BrowserServeState {
    /** [problem] says why the last start or stop did not go well. */
    data class Stopped(val problem: String? = null) : BrowserServeState
    data object Starting : BrowserServeState
    data class Serving(val server: WebServer) : BrowserServeState
    data object Stopping : BrowserServeState
}

/**
 * Owns one browser server. [start], [stop] and [close] block for as long as the listener takes (seconds, when stopping),
 * so they never run on the UI thread; they run one at a time. It outlives the Settings dialog.
 */
internal class BrowserServe(private val create: () -> WebServer) {
    private val lock = Any()
    private val current = MutableStateFlow<BrowserServeState>(BrowserServeState.Stopped())
    val state: StateFlow<BrowserServeState> = current.asStateFlow()
    private var closed = false

    fun start(): Unit = synchronized(lock) {
        if (closed || current.value is BrowserServeState.Serving) return
        current.value = BrowserServeState.Starting
        current.value = try {
            val server = create()
            server.start()
            BrowserServeState.Serving(server)
        } catch (e: Exception) { BrowserServeState.Stopped(browserStartProblem(e)) }
    }

    fun stop(): Unit = synchronized(lock) {
        val serving = current.value as? BrowserServeState.Serving ?: return
        current.value = BrowserServeState.Stopping
        current.value = try {
            serving.server.close()
            BrowserServeState.Stopped()
        } catch (e: Exception) { BrowserServeState.Stopped("The browser server did not stop cleanly (${e.javaClass.simpleName}).") }
    }

    /** Stops it for good: the app is quitting, and a start still waiting its turn must not bring it back. */
    fun close(): Unit = synchronized(lock) { closed = true; stop() }
}

/**
 * The desktop app's own server. It takes no fixed key: RINGMASTER_WEB_KEY belongs to `--web`, and one left in the
 * environment would be a reusable login that this page never shows.
 */
internal val DesktopBrowserServer = BrowserServe { WebServer(WebOptions(), key = null) }

/** The server's own message names command-line flags, which do not help in Settings. */
internal fun browserStartProblem(e: Throwable): String =
    if (generateSequence(e) { it.cause }.any { it is java.net.SocketException })
        "Ports $WEB_DEFAULT_PORT to ${WEB_DEFAULT_PORT + 19} are in use or reserved on this computer. Close a program that uses one of them, then start again."
    else "The browser server could not start (${e.javaClass.simpleName})."

@Composable internal fun BrowserSettingsSection(serve: BrowserServe = DesktopBrowserServer) {
    val state by serve.state.collectAsState()
    val scope = rememberCoroutineScope()
    val server = (state as? BrowserServeState.Serving)?.server
    Text("Use RingMASTER in a browser on this computer. Each browser tab has its own Desk. Copy and paste work inside a tab, not between the tab and your clipboard. The server stops when RingMASTER quits.",
        color = Tech.Muted, fontSize = 12.sp)
    Row {
        when (state) {
            is BrowserServeState.Stopped -> TechAction("Start", active = true) { scope.launch(Dispatchers.IO) { serve.start() } }
            BrowserServeState.Starting -> TechAction("Starting…", enabled = false) {}
            is BrowserServeState.Serving -> TechAction("Stop") { scope.launch(Dispatchers.IO) { serve.stop() } }
            BrowserServeState.Stopping -> TechAction("Stopping…", enabled = false) {}
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusTag(if (server != null) "Serving" else "Stopped", server != null)
        server?.let { running ->
            val link by running.link.collectAsState()
            link?.let { current ->
                var copied by remember(current.url) { mutableStateOf(false) }
                var linkProblem by remember(current.url) { mutableStateOf<String?>(null) }
                Row(Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (current.used) "Link used" else current.url, Modifier.weight(1f).identity(), color = if (current.used) Tech.Muted else Tech.Ink, fontFamily = Tech.Mono, fontSize = 12.sp, maxLines = 2)
                    if (!current.used) MiniAction(if (copied) "Copied" else "Copy link", primary = !copied) {
                        copied = runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(current.url), null) }.isSuccess
                        linkProblem = if (copied) null else "The link could not be copied. Another program may be using the clipboard."
                    }
                    MiniAction("New link", primary = current.used) {
                        scope.launch {
                            // The server can stop between the click and here; the page then shows it as stopped.
                            withContext(Dispatchers.IO) { runCatching { running.newLoginLink() } }
                                .onFailure { linkProblem = "A new link could not be made." }
                        }
                    }
                }
                Text(browserLinkHint(current.used), color = Tech.Muted, fontSize = 12.sp)
                linkProblem?.let { Text(it, color = Tech.Red, fontSize = 12.sp) }
            }
        }
        (state as? BrowserServeState.Stopped)?.problem?.let { Text(it, color = Tech.Red, fontSize = 12.sp) }
    }
}
/** Each link signs in one browser; a new link replaces the old one. */
internal fun browserLinkHint(used: Boolean) =
    if (used) "A browser signed in with this link. Make a new link for another browser." else "The link works once. Making a new link cancels this one."
