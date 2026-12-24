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
import androidx.compose.ui.graphics.Color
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

/**
 * Opt-in pictures of the accent colours: RINGMASTER_ACCENT_SHOTS=<folder>. Demo data only. Writes, for each theme,
 * fleet-<theme>-<look>.png, settings-<theme>.png, settings-narrow-<theme>.png and picker-<theme>.png.
 */
class AccentShotsTest {
    @Test fun shots() {
        val out = System.getenv("RINGMASTER_ACCENT_SHOTS")?.let(::File) ?: return
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("accent-shots-home")
        System.setProperty("user.home", sandbox.toString())
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val workspace = sampleWorkspace(scope)
        workspace.setLive(false)
        val looks = listOf("amber" to null, "sky" to Color(0xFF66B5FF), "violet" to Color(0xFFB79CFF), "rose" to Color(0xFFFF8FC0))
        val mixed = AccentColors().with(AccentArea.Highlight, Color(0xFF66B5FF)).with(AccentArea.Charts, Color(0xFF3FD0C9))
            .with(AccentArea.Motion, Color(0xFF2030C0))
        try {
            out.mkdirs()
            for (theme in listOf(ThemeMode.Dark, ThemeMode.PitchBlack, ThemeMode.Light, ThemeMode.HighContrast)) {
                Appearance.preview(theme)
                val name = theme.name.lowercase()
                for ((look, color) in looks) {
                    Appearance.previewAccents(AccentColors().with(AccentArea.Highlight, color))
                    render(1440, 900) { val state by workspace.state.collectAsState(); InventoryScreen(state, workspace, null, "", {}, "All", {}, {}, {}) }
                        .let { File(out, "fleet-$name-$look.png").writeBytes(it) }
                }
                Appearance.chooseAccents(mixed)
                render(760, 1300) { Settings(680) }.let { File(out, "settings-$name.png").writeBytes(it) }
                render(520, 1100, textScale = 1.5f) { Settings(470) }.let { File(out, "settings-narrow-$name.png").writeBytes(it) }
                if (theme != ThemeMode.HighContrast) {
                    render(760, 900) { Settings(680, AccentArea.Motion) }.let { File(out, "picker-$name.png").writeBytes(it) }
                }
            }
        } finally {
            Appearance.preview(false); workspace.close(); scope.cancel()
            System.setProperty("user.home", home); sandbox.toFile().deleteRecursively()
        }
    }

    @Composable private fun Settings(width: Int, pick: AccentArea? = null) {
        Column(Modifier.width(width.dp).verticalScroll(rememberScrollState())) { AccentSettingsSection(initialPick = pick) }
    }

    private fun render(w: Int, h: Int, textScale: Float = 1f, content: @Composable () -> Unit): ByteArray {
        val scene = ImageComposeScene(w, h, Density(1f, textScale)) {
            MaterialTheme(colorScheme = ringColors) {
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
