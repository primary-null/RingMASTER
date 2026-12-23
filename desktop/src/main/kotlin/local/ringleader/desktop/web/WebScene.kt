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
import kotlinx.serialization.json.*
import local.ringleader.core.Trace
import local.ringleader.core.TraceOutcome
import local.ringleader.core.TraceSource
import local.ringleader.desktop.*
import org.jetbrains.skia.*
import java.nio.ByteBuffer

/** The tiles that changed since the last frame. Pixels are compared first, so only a changed tile is encoded. */
class TileDiff(private val encode: (Image, Int, Int, Int, Int) -> ByteArray = ::encodeTile) {
    /** The last frame's pixels, one entry per row of tiles. */
    private var previous = emptyList<ByteArray?>()
    private var width = 0
    private var height = 0
    fun reset() { previous = emptyList() }
    fun frame(image: Image, width: Int = image.width, height: Int = image.height): List<ByteArray> {
        if(width != this.width || height != this.height) { reset(); this.width = width; this.height = height }
        val current = ArrayList<ByteArray?>()
        val changed = buildList {
            for(y in 0 until height step TILE) {
                val h = minOf(TILE, height-y)
                val before = previous.getOrNull(y / TILE); val now = rowPixels(image, y, width, h)
                current += now
                for(x in 0 until width step TILE) {
                    val w = minOf(TILE, width-x)
                    if(before != null && now != null && sameTile(before, now, width, x, w, h)) continue
                    val png = encode(image, x, y, w, h)
                    add(ByteBuffer.allocate(16+png.size).putInt(x).putInt(y).putInt(w).putInt(h).put(png).array())
                }
            }
        }
        previous = current
        return changed
    }
    /** Null when the pixels cannot be read: the row is then sent as changed. */
    private fun rowPixels(image: Image, y: Int, width: Int, h: Int): ByteArray? = Bitmap().use { row ->
        if(row.allocN32Pixels(width, h) && image.readPixels(row, 0, y)) row.readPixels(row.imageInfo, width * 4, 0, 0) else null
    }
    private fun sameTile(a: ByteArray, b: ByteArray, width: Int, x: Int, w: Int, h: Int): Boolean = (0 until h).all { line ->
        val from = (line * width + x) * 4
        java.util.Arrays.equals(a, from, from + w * 4, b, from, from + w * 4)
    }
}
private const val TILE = 64
private fun encodeTile(image: Image, x: Int, y: Int, w: Int, h: Int): ByteArray =
    Surface.makeRasterN32Premul(w,h).use { tile -> tile.canvas.drawImage(image, -x.toFloat(), -y.toFloat()); tile.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.PNG)!!.use { data -> data.bytes } } }

/** [onInput] runs after an input message is handled; the server counts it as session activity. */
class WebScene(private val hostActions: Boolean = false, private val onInput: () -> Unit = {}) : AutoCloseable {
    private val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"browser-scene").apply { isDaemon=true } }.asCoroutineDispatcher()
    override fun close() = dispatcher.close()
    suspend fun run(socket: WebSocketSession) = withContext(dispatcher) {
        val host = AppHost(true, hostActions)
        val modals = ModalStack()
        var dpr by androidx.compose.runtime.mutableStateOf(1f)
        // Constraints can change without disposing the composition or its remembered Workspace/ProfileDesk.
        var width = 960; var height = 640
        val scene = ImageComposeScene(3840,2160, density = Density(1f), coroutineContext = coroutineContext) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(dpr)) { RingApp(host, modals = modals) } }
        scene.constraints = Constraints.fixed(width,height)
        val diff = TileDiff()
        var forceRender = true
        var ignored = 0
        try {
            while(isActive) {
                val started = System.nanoTime()
                for (count in 0 until 128) {
                    val next = socket.incoming.tryReceive().getOrNull() ?: break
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
                            else -> continue
                        }
                        onInput()
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        // One bad message is dropped; the socket and the Desk stay. A flood is noted only a few times.
                        if (ignored++ < 20) Trace.emit(TraceSource.Web, "message", "Browser message ignored", mapOf("error" to e.javaClass.simpleName), outcome = TraceOutcome.Warn)
                    }
                }
                // Idle and absolute session limits are enforced by the server, which closes the socket with a reason.
                if(socket.incoming.isClosedForReceive) break
                if(forceRender || scene.hasInvalidations()) {
                    forceRender = false
                    scene.render(System.nanoTime()).use { image -> for(tile in diff.frame(image,width,height)) socket.send(Frame.Binary(true,tile)) }
                }
                delay(((33333334L-(System.nanoTime()-started))/1000000).coerceAtLeast(1))
            }
        } finally { scene.close() }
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
