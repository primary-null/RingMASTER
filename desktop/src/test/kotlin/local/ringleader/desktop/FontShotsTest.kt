package local.ringleader.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import local.ringleader.core.sampleWorkspace

/** Opt-in pictures of the fonts: RINGMASTER_FONT_SHOTS=<folder>. Demo data only. Writes fleet-<look>.png and settings-<look>.png. */
class FontShotsTest {
    @Test fun shots() {
        val out = System.getenv("RINGMASTER_FONT_SHOTS")?.let(::File) ?: return
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("font-shots-home")
        System.setProperty("user.home", sandbox.toString())
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val workspace = sampleWorkspace(scope)
        workspace.setLive(false)
        val looks = buildMap {
            put("system", FontChoice())
            for ((name, text, code) in listOf(Triple("inter", TextFont.Inter, CodeFont.JetBrainsMono), Triple("plex", TextFont.PlexSans, CodeFont.PlexMono),
                Triple("roboto", TextFont.Roboto, CodeFont.FiraCode), Triple("manrope", TextFont.Manrope, CodeFont.JetBrainsMono)))
                for (t in FontThickness.entries) put("$name-${t.name.lowercase()}", FontChoice(text, code, t))
        }
        try {
            out.mkdirs()
            Appearance.preview(false)
            for ((look, fonts) in looks) {
                Appearance.chooseFonts(fonts)
                render(1440, 900) { val state by workspace.state.collectAsState(); InventoryScreen(state, workspace, null, "", {}, "All", {}, {}, {}) }
                    .let { File(out, "fleet-$look.png").writeBytes(it) }
                render(760, 560) { Settings(680) }.let { File(out, "settings-$look.png").writeBytes(it) }
            }
            render(520, 900, textScale = 1.5f) { Settings(470) }.let { File(out, "settings-narrow.png").writeBytes(it) }
        } finally {
            Appearance.preview(false); workspace.close(); scope.cancel()
            System.setProperty("user.home", home); sandbox.toFile().deleteRecursively()
        }
    }

    @Composable private fun Settings(width: Int) {
        Column(Modifier.width(width.dp).verticalScroll(rememberScrollState())) { FontSettingsSection() }
    }

    private fun render(w: Int, h: Int, textScale: Float = 1f, content: @Composable () -> Unit): ByteArray {
        val scene = ImageComposeScene(w, h, Density(1f, textScale)) {
            MaterialTheme(colorScheme = ringColors, typography = ringTypography) {
                Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { Box(Modifier.fillMaxSize().padding(16.dp)) { content() } }
            }
        }
        return try {
            var image = scene.render(0)
            // Long enough for a dialog to open and for progress fills to reach their value.
            repeat(60) { i -> image.close(); image = scene.render((i + 1) * 16_000_000L) }
            image.use { it.encodeToData()!!.bytes }
        } finally { scene.close() }
    }
}
