package local.ringleader.desktop

import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import java.awt.EventQueue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.ringleader.desktop.web.FRAMES_AHEAD
import local.ringleader.desktop.web.FrameSender
import local.ringleader.desktop.web.PageTile
import local.ringleader.desktop.web.TileDiff
import local.ringleader.desktop.web.TilePart
import local.ringleader.desktop.web.WebLimits
import local.ringleader.desktop.web.WebOptions
import local.ringleader.desktop.web.WebScene
import local.ringleader.desktop.web.WebServer
import org.jetbrains.skia.Color
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/** A message as the page reads it. */
internal class WebMessage(bytes: ByteArray) {
    val frame: Int
    val last: Boolean
    val tiles: List<PageTile>
    val pixels: ByteArray

    init {
        val head = ByteBuffer.wrap(bytes)
        frame = head.getInt()
        val count = head.getShort().toInt()
        last = head.getShort().toInt() == 1
        tiles = List(count) { PageTile(head.getShort().toInt(), head.getShort().toInt(), head.getShort().toInt(), head.getShort().toInt()) }
        pixels = ByteArray(tiles.sumOf { it.w * it.h } * 4)
        val inflater = Inflater(true)
        try {
            inflater.setInput(bytes, head.position(), head.remaining())
            var at = 0
            while (at < pixels.size) { val n = inflater.inflate(pixels, at, pixels.size - at); check(n > 0) { "The pixels are cut short" }; at += n }
            assertEquals(0, inflater.inflate(ByteArray(1)), "nothing follows the last square")
        } finally { inflater.end() }
    }

    /** The pixel that starts at [at], as Java pictures keep it. */
    fun argb(at: Int): Int = ByteBuffer.wrap(pixels, at, 4).getInt().let { (it ushr 8) or (it shl 24) }
}

/** The pixels a browser gets: which squares, what is in them, and how many frames may be on their way. */
class WebFramesTest {
    private fun Surface.dot(x: Float, y: Float, color: Int = Color.WHITE) =
        Paint().use { it.color = color; canvas.drawRect(Rect.makeXYWH(x, y, 1f, 1f), it) }

    @Test fun onlyChangedSquaresAreSent() {
        Surface.makeRasterN32Premul(200, 140).use { surface ->
            surface.canvas.clear(Color.BLACK)
            TileDiff().use { diff ->
                // The scene's image is larger than the page: the frame is a part of it.
                fun frame(width: Int = 130, height: Int = 70) =
                    surface.makeImageSnapshot().use { diff.changed(it, width, height) }.map { it.x to it.y }
                assertEquals(6, frame().size)
                assertEquals(emptyList(), frame())
                surface.dot(63f, 63f); assertEquals(listOf(0 to 0), frame(), "the last pixel of a square")
                surface.dot(64f, 63f); assertEquals(listOf(64 to 0), frame(), "the first column of the next square")
                surface.dot(129f, 69f); assertEquals(listOf(128 to 64), frame(), "the cut-off corner square")
                surface.dot(150f, 100f); assertEquals(emptyList(), frame(), "outside the page")
                surface.dot(63f, 63f, Color.BLACK); assertEquals(listOf(0 to 0), frame(), "back to what an older frame showed")
                assertEquals(6, frame(100, 140).size, "another size starts over")
                diff.reset(); assertEquals(6, frame(100, 140).size)
            }
        }
    }

    @Test fun thePageGetsTheColoursAndPlacesThatWereDrawn() {
        Surface.makeRasterN32Premul(130, 70).use { surface ->
            surface.canvas.clear(Color.makeRGB(10, 20, 30))
            surface.dot(129f, 69f, Color.makeRGB(200, 100, 50))
            TileDiff().use { diff ->
                val tiles = surface.makeImageSnapshot().use { diff.changed(it) }
                val message = WebMessage(diff.cut(tiles).single().pack(7, last = true))
                assertEquals(7, message.frame); assertTrue(message.last); assertEquals(tiles, message.tiles)
                assertEquals(PageTile(128, 64, 2, 6), message.tiles.last())
                fun rgba(vararg v: Int) = ByteArray(4) { v[it].toByte() }
                assertContentEquals(rgba(10, 20, 30, 255), message.pixels.copyOfRange(0, 4), "red first, as a canvas wants it")
                assertContentEquals(rgba(200, 100, 50, 255), message.pixels.copyOfRange(message.pixels.size - 4, message.pixels.size))
            }
        }
    }

    @Test fun aLargePageIsCutIntoPartsAndPixelsStayThoseOfTheirFrame() {
        Surface.makeRasterN32Premul(1024, 640).use { surface ->
            surface.canvas.clear(Color.BLACK)
            TileDiff().use { diff ->
                fun cut() = diff.cut(surface.makeImageSnapshot().use { diff.changed(it) })
                val first = cut()
                assertEquals(listOf(64, 64, 32), first.map { it.tiles.size })
                assertEquals(160, first.flatMap { it.tiles }.toSet().size)
                surface.canvas.clear(Color.WHITE)
                cut(); surface.canvas.clear(Color.BLUE); cut()
                // Packed late, on another thread, after two more frames: still black.
                val pixels = first.flatMap { WebMessage(it.pack(1, false)).pixels.toList().chunked(4).distinct() }.distinct()
                assertEquals(listOf(listOf<Byte>(0, 0, 0, -1)), pixels)
            }
        }
    }

    @Test fun noMoreThanAFewFramesWaitForASlowBrowser() = runBlocking {
        val sent = Channel<ByteArray>(Channel.UNLIMITED)
        val frames = FrameSender { sent.send(it) }
        val job = launch { frames.run() }
        fun part() = TilePart(listOf(PageTile(0, 0, 1, 1)), ByteArray(4))
        frames.offer(emptyList())
        assertTrue(frames.ready, "an empty frame is not sent")
        repeat(FRAMES_AHEAD) { assertTrue(frames.ready); frames.offer(listOf(part(), part())) }
        assertFalse(frames.ready)
        assertFailsWith<IllegalStateException> { frames.offer(listOf(part())) }
        val got = withTimeout(5_000) { List(FRAMES_AHEAD * 2) { WebMessage(sent.receive()) } }
        assertEquals(listOf(1 to false, 1 to true, 2 to false, 2 to true), got.map { it.frame to it.last })
        frames.drawn(99); frames.drawn(0); frames.drawn(-1)
        assertFalse(frames.ready, "an answer for a frame that was never made says nothing")
        frames.drawn(1); assertTrue(frames.ready)
        frames.offer(listOf(part())); assertFalse(frames.ready)
        // One answer covers the frames before it.
        frames.drawn(3); repeat(FRAMES_AHEAD) { frames.offer(listOf(part())) }
        assertFalse(frames.ready)
        job.cancelAndJoin()
    }

    /** A browser's connection without a browser or a server. */
    private class Line(override val coroutineContext: CoroutineContext) : WebSocketSession {
        override val incoming = Channel<Frame>(Channel.UNLIMITED)
        override val outgoing = Channel<Frame>(Channel.UNLIMITED)
        override val extensions = emptyList<WebSocketExtension<*>>()
        override var masking = false
        override var maxFrameSize = Long.MAX_VALUE
        override suspend fun flush() = Unit
        @Deprecated("Use cancel() instead.", level = DeprecationLevel.ERROR)
        override fun terminate() = Unit
    }

    /** Compose's process-wide tables allow one thread. Sessions on threads of their own froze pages and ended each other. */
    @Test fun everySessionRunsOnTheInterfaceThread() = runBlocking {
        val threads = ConcurrentLinkedQueue<Boolean>()
        val lines = List(2) { Line(coroutineContext) }
        val sessions = lines.map { line -> launch { WebScene { threads += EventQueue.isDispatchThread() }.run(line) } }
        lines.forEach { it.incoming.send(Frame.Text("""{"t":"resize","w":400,"h":300,"dpr":1}""")) }
        withTimeout(120_000) { lines.forEach { it.outgoing.receive() } }
        lines.forEach { it.incoming.close() }
        withTimeout(60_000) { sessions.forEach { it.join() } }
        assertEquals(listOf(true, true), threads.toList())
    }

    private class Page(server: WebServer) : AutoCloseable {
        val messages = LinkedBlockingQueue<WebMessage>()
        val closed = CompletableFuture<Int>()
        private val client = HttpClient.newHttpClient()
        private val socket: WebSocket

        init {
            val login = client.send(HttpRequest.newBuilder(URI(server.loginUrl)).build(), HttpResponse.BodyHandlers.ofString())
            val cookie = login.headers().firstValue("set-cookie").get().substringBefore(';')
            val pieces = java.io.ByteArrayOutputStream()
            socket = client.newWebSocketBuilder().header("Origin", server.origin).header("Cookie", cookie)
                .buildAsync(URI(server.origin.replace("http", "ws") + "/session"), object : WebSocket.Listener {
                    override fun onOpen(ws: WebSocket) { ws.request(Long.MAX_VALUE) }
                    override fun onBinary(ws: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
                        ByteArray(data.remaining()).also { data.get(it); pieces.write(it) }
                        if (last) { messages += WebMessage(pieces.toByteArray()); pieces.reset() }
                        return null
                    }
                    override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? { closed.complete(statusCode); return null }
                }).join()
        }

        fun send(text: String) { socket.sendText(text, true).join() }
        fun drawn(frame: Int) = send("""{"t":"drawn","frame":$frame}""")
        /** The next whole frame, or null when none comes in [seconds]. */
        fun frame(seconds: Long): List<WebMessage>? = buildList {
            do { add(messages.poll(seconds, TimeUnit.SECONDS) ?: return null) } while (!last().last)
        }
        override fun close() { socket.abort(); client.close() }
    }

    @Test fun aBrowserGetsThePageAndTheNextFramesOnlyAsItDrawsThem() {
        WebServer(WebOptions(port = 0), null, WebLimits(failedLoginDelayMs = 0)).use { server ->
            server.start()
            Page(server).use { page ->
                page.send("""{"t":"resize","w":800,"h":600,"dpr":1}""")
                // The first frames can still be of the size a page starts with.
                val whole = generateSequence { page.frame(60) }.onEach { page.drawn(it.last().frame) }
                    .first { f -> f.flatMap { it.tiles }.let { t -> t.maxOf { it.x + it.w } == 800 && t.maxOf { it.y + it.h } == 600 } }
                assertEquals(800 * 600, whole.flatMap { it.tiles }.sumOf { it.w * it.h }, "the whole page, once")
                // Each new size asks for a whole page. Without answers only the frames already on their way arrive.
                repeat(8) { page.send("""{"t":"resize","w":${700 + it},"h":600,"dpr":1}"""); Thread.sleep(60) }
                val unanswered = generateSequence { page.frame(2) }.toList()
                assertTrue(unanswered.size in 1..FRAMES_AHEAD, "${unanswered.size} frames came unasked")
                assertNull(page.frame(1))
                page.drawn(unanswered.last().last().frame)
                val next = assertNotNull(page.frame(20), "an answer lets the present page through")
                assertEquals(707, next.flatMap { it.tiles }.maxOf { it.x + it.w }, "the newest size, not a queue of old ones")
            }
        }
    }

    @Test fun drawingFramesDoesNotKeepAnIdleSessionAlive() {
        WebServer(WebOptions(port = 0), null, WebLimits(failedLoginDelayMs = 0, idleMs = 1_500, recheckMs = 100)).use { server ->
            server.start()
            Page(server).use { page ->
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (!page.closed.isDone && System.nanoTime() < end) { runCatching { page.drawn(1) }; Thread.sleep(100) }
                assertEquals(4001, page.closed.get(1, TimeUnit.SECONDS))
            }
        }
    }
}
