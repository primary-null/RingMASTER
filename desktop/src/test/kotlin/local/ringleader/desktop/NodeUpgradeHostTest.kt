package local.ringleader.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import local.ringleader.core.sampleWorkspace

class NodeUpgradeHostTest {
    /** Draws the node updates dialog with sample data, and once more with the node offline. */
    @Test fun updatesDialogDrawsOnlineAndOffline() = runSceneTest {
        val workspace = sampleWorkspace(this)
        try {
            workspace.state.first { it.overview != null }
            val state = workspace.state.value
            val member = assertNotNull(state.overview).members.first { it.status == "online" }
            for (shown in listOf(member, member.copy(status = "unknown"))) {
                val scene = ImageComposeScene(1200, 800, coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(LocalReduceMotion provides true) { NodePackageUpdatesDialog(state, workspace, shown) {} }
                    }
                }
                try {
                    repeat(5) { scene.render((it + 1) * 16_000_000L).close(); yield() }
                    val png = assertNotNull(scene.render(200_000_000L).encodeToData()).bytes
                    assertTrue(png.size > 5_000)
                    File("build/node-updates-${shown.status}.png").apply { parentFile.mkdirs() }.writeBytes(png)
                } finally { scene.close() }
            }
        } finally { workspace.close() }
    }

    @Test fun closingBeforeTheTerminalOpensNeedsNoConfirmation() = assertFalse(upgradeCloseNeedsConfirmation(null))
}
