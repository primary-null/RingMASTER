package local.ringleader.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.text.AnnotatedString
import java.nio.file.Path

/** [close] follows the close-to-tray policy; [quit] always exits (used after Clear everything). */
data class WindowControls(val minimize: () -> Unit, val maximize: () -> Unit, val close: () -> Unit, val quit: () -> Unit = close)

/** The resident runtime (tray and scheduler) of the desktop window. Null in browser mode, tests and when not the owner. */
internal val LocalResident = staticCompositionLocalOf<ResidentRuntime?> { null }

open class AppHost(val web: Boolean, val hostActions: Boolean = !web) {
    open val windowControls: WindowControls? = null
    val filePicker get() = !web
    val nativeSpice get() = !web
    val embeddedConsole get() = !web
    val traceView get() = !web
    /** Console keyboard state. A browser session has its own, so no session steers another's console or the window's. */
    internal val input: WindowInput = if (web) WindowInput() else WindowInput.desktop
    /** A browser session's private clipboard; null on the desktop, which uses the system one. */
    internal val sessionClipboard: SessionClipboard? = if (web) SessionClipboard() else null
    var shortcuts: ((KeyEvent) -> Boolean)? = null
    open fun pickFile(title: String, extensions: Set<String>): Path? = null
}
class DesktopAppHost(override val windowControls: WindowControls? = null) : AppHost(false) {
    override fun pickFile(title: String, extensions: Set<String>): Path? {
        val dialog = java.awt.FileDialog(null as java.awt.Frame?, title, java.awt.FileDialog.LOAD)
        try {
            dialog.setFilenameFilter { _, name -> name.substringAfterLast('.').lowercase() in extensions }
            if (System.getProperty("os.name").startsWith("Windows")) dialog.file = extensions.joinToString(";") { "*.$it" }
            dialog.isVisible = true
            return dialog.file?.let { Path.of(dialog.directory, it) }
        } finally { dialog.dispose() }
    }
}
val LocalAppHost = staticCompositionLocalOf<AppHost> { DesktopAppHost() }

/** Keyboard state of one window or one browser session. */
internal class WindowInput {
    /** A console has the keyboard, so window shortcuts stand down. */
    @Volatile var captured: Boolean = false
    /** The guest page's console shortcuts, set while its Console tab is on screen. */
    @Volatile var consoleHandler: ((KeyEvent) -> Boolean)? = null
    /** Alt held down: hovering a blurred value reveals it fully. */
    var revealHeld by mutableStateOf(false)

    companion object { val desktop = WindowInput() }
}

/** Compatibility access for the desktop window's console focus. Browser sessions have their own input state. */
object VncKeyboard {
    var captured: Boolean
        get() = WindowInput.desktop.captured
        set(value) { WindowInput.desktop.captured = value }
}

/**
 * Copy and paste inside one browser session. Compose would otherwise use the clipboard of the computer RingMASTER runs
 * on, which a signed-in browser must neither read nor replace. Nothing here reaches that clipboard or another session.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Suppress("DEPRECATION")
internal class SessionClipboard : androidx.compose.ui.platform.ClipboardManager, androidx.compose.ui.platform.Clipboard {
    private val store = java.awt.datatransfer.Clipboard("RingMASTER browser session")
    override val nativeClipboard: Any get() = store
    override fun getText(): AnnotatedString? =
        runCatching { store.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String }.getOrNull()?.let { AnnotatedString(it) }
    override fun setText(annotatedString: AnnotatedString) =
        store.setContents(java.awt.datatransfer.StringSelection(annotatedString.text), null)
    override fun getClip(): ClipEntry? = store.getContents(null)?.let { ClipEntry(it) }
    override fun setClip(clipEntry: ClipEntry?) = store.setContents(
        clipEntry?.nativeClipEntry as? java.awt.datatransfer.Transferable ?: java.awt.datatransfer.StringSelection(""), null)
    override suspend fun getClipEntry(): ClipEntry? = getClip()
    override suspend fun setClipEntry(clipEntry: ClipEntry?) = setClip(clipEntry)
}

/**
 * Gives [content] the browser session's own clipboard; does nothing on the desktop. Every dialog and popup that copies or
 * holds a text field needs it again inside, because Compose puts the system clipboard back at the root of each layer.
 */
@Suppress("DEPRECATION")
@Composable internal fun SessionClipboardScope(content: @Composable () -> Unit) {
    val own = LocalAppHost.current.sessionClipboard
    if (own == null) content()
    else CompositionLocalProvider(androidx.compose.ui.platform.LocalClipboardManager provides own,
        androidx.compose.ui.platform.LocalClipboard provides own, content = content)
}
