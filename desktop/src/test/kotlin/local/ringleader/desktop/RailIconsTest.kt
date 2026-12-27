package local.ringleader.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.skia.Bitmap
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies every sidebar rail icon draws visible pixels inside its canvas bounds, stays distinct from every other
 * page icon, and omits soft fills under high contrast. Set RINGMASTER_ICON_SHOTS=<folder> to save a visual sheet.
 */
class RailIconsTest {
    private val pageKinds = ringPages + WATCHER_PAGE
    private val extraKinds = listOf("Notifications", "Settings", "Collapse", "Expand")
    private val allKinds = pageKinds + extraKinds
    private val margin = 6
    private val ground = Color(0xFF101111)
    private val ink = Color(0xFFFF9800)

    private data class RenderedIcon(val pixels: IntArray, val inside: Int, val outside: Int)

    private fun renderIcon(kind: String, dp: Int, tint: Color = ink): RenderedIcon {
        val side = dp + margin * 2
        val scene = ImageComposeScene(side, side, Density(1f)) {
            Box(Modifier.fillMaxSize().background(ground).padding(margin.dp)) {
                Canvas(Modifier.size(dp.dp)) { railIcon(kind, tint) }
            }
        }
        return try {
            scene.render(0).close()
            scene.render(16_000_000).use { image ->
                Bitmap.makeFromImage(image).use { bitmap ->
                    val bg = ground.toArgb()
                    val inner = IntArray(dp * dp)
                    var inside = 0
                    var outside = 0
                    for (y in 0 until side) {
                        for (x in 0 until side) {
                            val color = bitmap.getColor(x, y)
                            val inBox = x in margin until margin + dp && y in margin until margin + dp
                            if (inBox) {
                                inner[(y - margin) * dp + (x - margin)] = color
                                if (color != bg) inside++
                            } else if (color != bg) {
                                outside++
                            }
                        }
                    }
                    RenderedIcon(inner, inside, outside)
                }
            }
        } finally {
            scene.close()
        }
    }

    @Test fun everyRailIconDrawsInsideItsCanvasBounds() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        try {
            for (dp in listOf(20, 22)) {
                for (kind in allKinds) {
                    val shot = renderIcon(kind, dp)
                    assertTrue(shot.inside > 0, "$kind at ${dp}dp drew no visible pixels")
                    assertEquals(0, shot.outside, "$kind at ${dp}dp drew ${shot.outside} pixels outside its canvas")
                }
            }
        } finally {
            Appearance.preview(false)
        }
    }

    @Test fun everyPageIconDiffersPixelwiseFromAllOthers() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        try {
            val shots = allKinds.associateWith { renderIcon(it, 22).pixels }
            for (i in allKinds.indices) {
                for (j in i + 1 until allKinds.size) {
                    val a = allKinds[i]
                    val b = allKinds[j]
                    assertFalse(
                        shots.getValue(a).contentEquals(shots.getValue(b)),
                        "rail icons '$a' and '$b' rendered identical pixels",
                    )
                }
            }
        } finally {
            Appearance.preview(false)
        }
    }

    @Test fun highContrastSkipsSoftDuotoneFill() = runSceneTest {
        try {
            val duotoneKinds = listOf(
                "Desk", "Fleet", "Storage", "Backups", "Metrics", "Scan", "VPN", "Site links", "Firewall", "Tools", "Schedules", "Settings",
            )
            for (kind in duotoneKinds) {
                Appearance.preview(ThemeMode.Dark)
                val normal = renderIcon(kind, 44)
                Appearance.preview(ThemeMode.HighContrast)
                val contrast = renderIcon(kind, 44)
                assertTrue(contrast.inside > 0, "$kind in high contrast drew nothing")
                assertEquals(0, contrast.outside, "$kind in high contrast overflowed bounds")
                assertTrue(
                    contrast.inside < normal.inside,
                    "$kind should omit its soft fill in high contrast (normal=${normal.inside}, hc=${contrast.inside})",
                )
            }
        } finally {
            Appearance.preview(false)
        }
    }

    @Test fun iconShotsSheet() = runSceneTest {
        val out = System.getenv("RINGMASTER_ICON_SHOTS")?.let(::File) ?: return@runSceneTest
        val sizes = listOf(20, 22, 44, 88)
        val themes = listOf(
            "dark" to ThemeMode.Dark,
            "light" to ThemeMode.Light,
            "pitchblack" to ThemeMode.PitchBlack,
            "highcontrast" to ThemeMode.HighContrast,
        )
        try {
            out.mkdirs()
            for ((name, mode) in themes) {
                Appearance.preview(mode)
                val scene = ImageComposeScene(1180, 1680, Density(1f)) {
                    MaterialTheme(colorScheme = ringColors) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Panel, contentColor = Tech.Ink) {
                            Column(
                                Modifier.fillMaxSize().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "Rail icons · ${mode.label} (20 / 22 / 44 / 88dp × muted / hover / active)",
                                    fontSize = 14.sp,
                                    color = Tech.Ink,
                                )
                                for (kind in allKinds) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        Text(kind, Modifier.width(120.dp), fontSize = 12.sp, color = Tech.Muted)
                                        for (dp in sizes) {
                                            for (tint in listOf(Tech.Muted, Tech.Ink, Tech.Amber)) {
                                                Canvas(Modifier.size(dp.dp)) { railIcon(kind, tint) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                try {
                    scene.render(0).close()
                    scene.render(16_000_000).use { image ->
                        image.encodeToData()!!.use { File(out, "rail-icons-$name.png").writeBytes(it.bytes) }
                    }
                } finally {
                    scene.close()
                }
            }
        } finally {
            Appearance.preview(false)
        }
    }
}
