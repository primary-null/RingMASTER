package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The picture a page or theme change takes of what leaves. */
class LayerSnapshotTest {
    @Test fun thePictureHoldsTheLayerAndTheOlderPictureOverIt() {
        fun pictureOf(color: Color, then: (GraphicsLayer) -> Unit) {
            lateinit var layer: GraphicsLayer
            val scene = ImageComposeScene(40, 30, Density(1f)) {
                val own = rememberGraphicsLayer()
                layer = own
                Box(Modifier.fillMaxSize().drawWithContent { own.record { this@drawWithContent.drawContent() }; drawLayer(own) }.background(color))
            }
            try { scene.render().close(); then(layer) } finally { scene.close() }
        }
        pictureOf(Color.Red) { red ->
            val older = layerPicture(red)
            assertEquals(40, older.width); assertEquals(30, older.height)
            assertEquals(Color.Red, older.toPixelMap()[20, 15])
            pictureOf(Color.Blue) { blue ->
                assertEquals(Color.Blue, layerPicture(blue).toPixelMap()[20, 15])
                val mixed = layerPicture(blue, older, .5f).toPixelMap()[20, 15]
                assertTrue(abs(mixed.red - .5f) < .02f && abs(mixed.blue - .5f) < .02f, "$mixed")
            }
        }
    }

    /**
     * GraphicsLayer.toImageBitmap() can end the whole app: nothing holds its canvas while native code draws into it. The
     * crash needs a memory cleanup at the wrong moment, so the call itself is what is forbidden.
     */
    @Test fun nothingUsesTheSnapshotThatCanEndTheApp() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val users = File(root, "desktop/src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
            .filter { file -> file.readLines().any { ".toImageBitmap()" in it.substringBefore("//") && !it.trim().startsWith("*") } }.map { it.name }.toList()
        assertEquals(emptyList(), users, "use layerPicture")
    }
}
