package local.ringleader.desktop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.lang.ref.Reference

/**
 * What [layer] shows now as a picture, with an [older] picture still fading on top of it.
 *
 * GraphicsLayer.toImageBitmap() is not used: nothing holds its canvas while native code draws into it, so a memory
 * cleanup at that moment frees the canvas and the app closes. Here the canvas is held until the drawing is done.
 */
internal fun layerPicture(layer: GraphicsLayer, older: ImageBitmap? = null, olderAlpha: Float = 0f): ImageBitmap {
    val picture = ImageBitmap(layer.size.width, layer.size.height)
    val canvas = Canvas(picture)
    try {
        val size = Size(picture.width.toFloat(), picture.height.toFloat())
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, size) {
            drawLayer(layer)
            if (older != null) drawImage(older, alpha = olderAlpha)
        }
    } finally { Reference.reachabilityFence(canvas) }
    return picture
}
