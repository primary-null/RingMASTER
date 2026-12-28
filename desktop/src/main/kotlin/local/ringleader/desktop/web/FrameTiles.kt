package local.ringleader.desktop.web

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.impl.BufferUtil

private const val TILE = 64
private const val PIXEL_BYTES = 4

/** Squares in one message, about 1 MB of pixels: enough to compress well, small enough to pack a page side by side. */
private const val TILES_PER_PART = 64

/** A square of the page, in pixels. The ones at the right and bottom edge are cut off. */
internal data class PageTile(val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * Some changed squares of one frame with a copy of their pixels, so packing them can run on another thread while the
 * next frame is drawn.
 */
internal class TilePart(val tiles: List<PageTile>, private val pixels: ByteArray) {
    /**
     * The message the page draws: the frame number (4 bytes), how many squares (2), whether this is the frame's last
     * message (2), each square's x, y, width and height (2 each), then the pixels of all squares as raw-deflated RGBA.
     * The quickest compression level: the page is flat colour and text, and a slower level costs more time than it saves.
     */
    fun pack(frame: Int, last: Boolean): ByteArray {
        val out = ByteArrayOutputStream(pixels.size / 16 + 256)
        val head = ByteBuffer.allocate(8 + tiles.size * 8).putInt(frame).putShort(tiles.size.toShort()).putShort(if (last) 1 else 0)
        for (t in tiles) head.putShort(t.x.toShort()).putShort(t.y.toShort()).putShort(t.w.toShort()).putShort(t.h.toShort())
        out.write(head.array())
        val deflater = Deflater(Deflater.BEST_SPEED, true)
        try { DeflaterOutputStream(out, deflater, 32 * 1024).use { it.write(pixels) } } finally { deflater.end() }
        return out.toByteArray()
    }
}

/**
 * The squares of the page that changed since the last frame. Two pages of pixels are kept and swapped, and are compared
 * where Skia wrote them: copying a whole page out for every frame cost more than drawing it.
 */
internal class TileDiff : AutoCloseable {
    private class Page(val width: Int, val height: Int) : AutoCloseable {
        private val bitmap = Bitmap()
        /** The bitmap's own memory: valid until [close]. */
        val bytes: ByteBuffer

        init {
            check(bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL), width * PIXEL_BYTES)) {
                "No memory for a page of $width x $height"
            }
            bytes = BufferUtil.getByteBufferFromPointer(checkNotNull(bitmap.peekPixels()).addr, width * height * PIXEL_BYTES)
        }

        fun read(image: Image) = check(image.readPixels(bitmap, 0, 0)) { "The page's pixels could not be read" }
        override fun close() = bitmap.close()
    }

    private var shown: Page? = null
    private var spare: Page? = null
    /** False when what the browser shows is unknown: the whole next frame then counts as changed. */
    private var known = false

    fun reset() { known = false }

    /** The changed squares of the top left [width] by [height] pixels of [image]. */
    fun changed(image: Image, width: Int = image.width, height: Int = image.height): List<PageTile> {
        if (shown?.let { it.width == width && it.height == height } != true) {
            close()
            shown = Page(width, height); spare = Page(width, height)
        }
        val before = checkNotNull(shown).bytes
        val page = checkNotNull(spare).also { it.read(image) }
        val now = page.bytes
        val changed = buildList {
            for (y in 0 until height step TILE) {
                val h = minOf(TILE, height - y)
                // Most rows of most frames did not change at all.
                if (known && same(before, now, y * width, width * h)) continue
                for (x in 0 until width step TILE) {
                    val w = minOf(TILE, width - x)
                    if (known && (y until y + h).all { same(before, now, it * width + x, w) }) continue
                    add(PageTile(x, y, w, h))
                }
            }
        }
        spare = shown; shown = page; known = true
        return changed
    }

    /** Copies the pixels of [tiles], as the last [changed] read them, into messages to pack. */
    fun cut(tiles: List<PageTile>): List<TilePart> {
        val page = checkNotNull(shown) { "Nothing has been read" }
        return tiles.chunked(TILES_PER_PART) { some ->
            val pixels = ByteArray(some.sumOf { it.w * it.h } * PIXEL_BYTES)
            var at = 0
            for (t in some) for (line in t.y until t.y + t.h) {
                page.bytes.get((line * page.width + t.x) * PIXEL_BYTES, pixels, at, t.w * PIXEL_BYTES)
                at += t.w * PIXEL_BYTES
            }
            // chunked reuses its list, so the part keeps its own.
            TilePart(some.toList(), pixels)
        }
    }

    private fun same(a: ByteBuffer, b: ByteBuffer, fromPixel: Int, pixels: Int): Boolean {
        val from = fromPixel * PIXEL_BYTES; val size = pixels * PIXEL_BYTES
        return a.slice(from, size).mismatch(b.slice(from, size)) == -1
    }

    override fun close() {
        shown?.close(); spare?.close()
        shown = null; spare = null; known = false
    }
}
