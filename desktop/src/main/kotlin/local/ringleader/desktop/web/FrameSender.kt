package local.ringleader.desktop.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope

/** Frames on their way to a browser that it has not drawn yet. One more than one, so the next is ready when it has. */
internal const val FRAMES_AHEAD = 2

/** Packing is shared by all browsers and leaves the rest of the computer alone. */
private val packing = Dispatchers.Default.limitedParallelism(4)

/**
 * Packs and sends frames beside the scene, so a slow connection never holds up input. The page answers each frame it has
 * drawn. While [FRAMES_AHEAD] are unanswered no new one is made: a slow browser then gets the present picture next, not a
 * queue of old ones. [offer], [drawn] and [ready] are used from the scene's thread only.
 */
internal class FrameSender(private val send: suspend (ByteArray) -> Unit) {
    private class Numbered(val number: Int, val parts: List<TilePart>)
    private val queue = Channel<Numbered>(FRAMES_AHEAD)
    private var made = 0
    private var answered = 0

    val ready: Boolean get() = made - answered < FRAMES_AHEAD

    /** Queues one frame. An empty one is not sent. */
    fun offer(parts: List<TilePart>) {
        if (parts.isEmpty()) return
        check(ready) { "The browser has not drawn the last frames" }
        made++
        check(queue.trySend(Numbered(made, parts)).isSuccess) { "A frame was refused" }
    }

    /** The page has drawn frame [number] and all before it. An answer for a frame that was never made is ignored. */
    fun drawn(number: Int) { if (number in answered + 1..made) answered = number }

    suspend fun run() {
        for (frame in queue) {
            val messages = coroutineScope {
                frame.parts.mapIndexed { i, part -> async(packing) { part.pack(frame.number, last = i == frame.parts.lastIndex) } }.awaitAll()
            }
            messages.forEach { send(it) }
        }
    }
}
