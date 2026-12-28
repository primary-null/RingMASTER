@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.swing.Swing
import kotlinx.serialization.json.*
import local.ringleader.core.Trace
import local.ringleader.core.TraceOutcome
import local.ringleader.core.TraceSource
import local.ringleader.desktop.*

/** The soonest one frame follows another: right after input, and otherwise (an animation nobody is steering). */
private const val ANSWER_FRAME_MS = 16L
private const val IDLE_FRAME_MS = 33L
/** How long after an input message frames keep the quick pace: the page change a click started runs in that time. */
private const val ANSWER_FOR_MS = 500L

/**
 * One browser's page. [onInput] runs after an input message is handled; the server counts it as session activity.
 *
 * Every session runs on the thread the desktop windows use. Compose keeps tables for the whole process that only one thread
 * may touch, and runs work of its own on that thread. A thread per session corrupts them: pages freeze or the session ends.
 */
class WebScene(private val hostActions: Boolean = false, private val onInput: () -> Unit = {}) {
    suspend fun run(socket: WebSocketSession) = withContext(Dispatchers.Swing) {
        val host = AppHost(true, hostActions)
        val modals = ModalStack()
        var dpr by androidx.compose.runtime.mutableStateOf(1f)
        // Constraints can change without disposing the composition or its remembered Workspace/ProfileDesk.
        var width = 960; var height = 640
        val scene = ImageComposeScene(3840,2160, density = Density(1f), coroutineContext = coroutineContext) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(dpr)) { RingApp(host, modals = modals) } }
        scene.constraints = Constraints.fixed(width,height)
        val diff = TileDiff()
        val frames = FrameSender { socket.send(Frame.Binary(true, it)) }
        val sending = launch { frames.run() }
        var forceRender = true
        var ignored = 0
        var lastFrame = webElapsedMillis() - IDLE_FRAME_MS
        var lastInput = lastFrame - ANSWER_FOR_MS
        fun pace() = if (webElapsedMillis() - lastInput < ANSWER_FOR_MS) ANSWER_FRAME_MS else IDLE_FRAME_MS
        /** Zero or less when a frame may be made now. */
        fun untilNextFrame() = lastFrame + pace() - webElapsedMillis()
        try {
            while(isActive) {
                // Input is answered when it arrives; without any, the scene is looked at once per frame.
                val first = select {
                    socket.incoming.onReceiveCatching { it.getOrNull() }
                    onTimeout(untilNextFrame().takeIf { it > 0 } ?: pace()) { null }
                }
                for (count in 0 until 128) {
                    val next = (if (count == 0) first else null) ?: socket.incoming.tryReceive().getOrNull() ?: break
                    if(next is Frame.Text) try {
                        val msg = Json.parseToJsonElement(next.readText()).jsonObject
                        fun number(k: String, default: Float = 0f) =
                            msg[k]?.jsonPrimitive?.floatOrNull?.takeIf { it.isFinite() } ?: default
                        fun str(k: String) = msg[k]?.jsonPrimitive?.content.orEmpty()
                        when(str("t")) {
                            "resize" -> {
                                dpr = number("dpr",1f).coerceIn(.5f,3f)
                                val w = (number("w",960f).coerceIn(160f,2560f)*dpr).toInt().coerceAtMost(3840)
                                val h = (number("h",640f).coerceIn(120f,1600f)*dpr).toInt().coerceAtMost(2160)
                                width=w; height=h
                                scene.constraints = Constraints.fixed(w,h)
                                // Density supplied inside the content preserves remembered state across DPR changes.

                                diff.reset(); forceRender = true
                            }
                            "pointer", "wheel" -> {
                                val kind = str("kind")
                                val type = if(str("t")=="wheel") PointerEventType.Scroll else when(kind) { "down" -> PointerEventType.Press; "up" -> PointerEventType.Release; "leave" -> PointerEventType.Exit; else -> PointerEventType.Move }
                                val buttons = number("buttons").toInt()
                                val mods = msg["mods"]?.jsonObject
                                fun mod(k: String) = mods?.get(k)?.jsonPrimitive?.booleanOrNull ?: false
                                scene.sendPointerEvent(type, Offset(number("x")*dpr,number("y")*dpr), scrollDelta = Offset(number("dx")/100f,number("dy")/100f), keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed=mod("ctrl"),isShiftPressed=mod("shift"),isAltPressed=mod("alt"),isMetaPressed=mod("meta")), buttons = PointerButtons(isPrimaryPressed=buttons and 1 != 0, isSecondaryPressed=buttons and 2 != 0, isTertiaryPressed=buttons and 4 != 0), button = when(number("button").toInt()) { 1 -> PointerButton.Tertiary; 2 -> PointerButton.Secondary; else -> PointerButton.Primary })
                            }
                            "key" -> {
                                val mods = msg["mods"]?.jsonObject
                                fun mod(k: String) = mods?.get(k)?.jsonPrimitive?.booleanOrNull ?: false
                                val key = browserKey(str("key"),str("code"))
                                val event = KeyEvent(key, if(str("kind")=="up") KeyEventType.KeyUp else KeyEventType.KeyDown, isCtrlPressed=mod("ctrl"),isShiftPressed=mod("shift"),isAltPressed=mod("alt"),isMetaPressed=mod("meta"))
                                // A browser has no platform back key: an Escape nothing in the scene used closes the top overlay.
                                if(host.shortcuts?.invoke(event) != true && !scene.sendKeyEvent(event)) escapeFallback(event, modals)
                            }
                            "text" -> sendText(scene,str("text"))
                            // The page drew a frame. That is no input: it must not keep an idle session alive.
                            "drawn" -> { frames.drawn(msg["frame"]?.jsonPrimitive?.intOrNull ?: 0); continue }
                            else -> continue
                        }
                        lastInput = webElapsedMillis()
                        onInput()
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        // One bad message is dropped; the socket and the Desk stay. A flood is noted only a few times.
                        if (ignored++ < 20) Trace.emit(TraceSource.Web, "message", "Browser message ignored", mapOf("error" to e.javaClass.simpleName), outcome = TraceOutcome.Warn)
                    }
                }
                // Idle and absolute session limits are enforced by the server, which closes the socket with a reason.
                if(socket.incoming.isClosedForReceive) break
                if(frames.ready && untilNextFrame() <= 0 && (forceRender || scene.hasInvalidations())) {
                    forceRender = false
                    lastFrame = webElapsedMillis()
                    scene.render(System.nanoTime()).use { image -> frames.offer(diff.cut(diff.changed(image,width,height))) }
                }
                // The app's own coroutines and other browsers share this thread: a stream of input must not keep them waiting.
                yield()
            }
        } finally { sending.cancel(); scene.close(); diff.close() }
    }
}
/** Closes the top Escape-closable overlay for an unused plain Escape key-down. True when one was closed. */
internal fun escapeFallback(event: KeyEvent, modals: ModalStack): Boolean =
    event.type == KeyEventType.KeyDown && event.key == Key.Escape && !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed && !event.isMetaPressed && modals.closeTop()

fun sendText(scene: ImageComposeScene, text: String) {
    for(char in text.take(8192)) {
        val native = java.awt.event.KeyEvent(java.awt.Canvas(), java.awt.event.KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, java.awt.event.KeyEvent.VK_UNDEFINED, char)
        scene.sendKeyEvent(native.toComposeEvent())
    }
}
fun browserKey(key: String, code: String): Key {
    val awt = when(key) {
        "ArrowLeft" -> 37; "ArrowUp" -> 38; "ArrowRight" -> 39; "ArrowDown" -> 40
        "Enter" -> 10; "Escape" -> 27; "Backspace" -> 8; "Delete" -> 127; "Tab" -> 9
        "Home" -> 36; "End" -> 35; "PageUp" -> 33; "PageDown" -> 34
        else -> when { code.matches(Regex("Key[A-Z]")) -> code.last().code; code.matches(Regex("Digit[0-9]")) -> code.last().code; key.matches(Regex("F([1-9]|1[0-2])")) -> 111+key.drop(1).toInt(); key.length==1 -> java.awt.event.KeyEvent.getExtendedKeyCodeForChar(key.uppercase()[0].code); else -> 0 }
    }
    return java.awt.event.KeyEvent(java.awt.Canvas(), java.awt.event.KeyEvent.KEY_PRESSED, 0, 0, awt, java.awt.event.KeyEvent.CHAR_UNDEFINED).toComposeEvent().key
}
