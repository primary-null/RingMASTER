@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import local.ringleader.core.LOGIN_REFUSED
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PDM_TOKEN_HINT
import local.ringleader.core.PDM_TOKEN_NO_ACCESS
import local.ringleader.core.ProfileDesk
import local.ringleader.core.ProfileStore
import local.ringleader.core.Workspace
import local.ringleader.core.WorkspaceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** A PDM token that sees nothing: one click leads to the same server with a password. */
class PasswordInsteadTest {
    private val server = "https://pdm.example.test:8443"

    @Test fun theFailureCardLeadsToAFilledPasswordForm() = runSceneTest {
        val folder = Files.createTempDirectory("password-instead")
        val preferences = MotionPreferences(folder.resolve("motion.txt"))
        val workspace = Workspace(this)
        val desk = ProfileDesk(workspace, ProfileStore(folder.resolve("profiles.json")))
        var failed by mutableStateOf(WorkspaceState(connected = true, address = server, account = "root@pam!app", error = PDM_TOKEN_NO_ACCESS))
        var onDesk by mutableStateOf(false)
        var closed = 0
        val scene = ImageComposeScene(1280, 900, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true,
                    LocalPasswordInstead provides { form -> preparePasswordForm(desk, form, preferences); onDesk = true }) {
                    Box(Modifier.fillMaxSize().background(Tech.Canvas).padding(16.dp)) {
                        val now by desk.state.collectAsState()
                        if (onDesk) DeskScreen(WorkspaceState(), now, desk, motion = preferences) {}
                        else InventoryScreen(failed, workspace, null, "", {}, "All", {}, {}, { closed++ })
                    }
                }
            }
        }
        val ui = CreateScene(scene)
        fun shot(name: String) = System.getenv("RM_FIELD_SHOTS")?.let { to ->
            scene.render(900_000_000).use { image -> image.encodeToData()!!.use { File(to, "$name.png").writeBytes(it.bytes) } }
        }
        try {
            // Another refusal keeps the plain way back.
            val token = failed
            failed = WorkspaceState(failedAddress = server, account = "root@pam", error = LOGIN_REFUSED); ui.frames()
            assertFails { ui.text("Sign in with a password") }
            failed = token; ui.frames()
            ui.text(PDM_TOKEN_NO_ACCESS); ui.text("Return to Desk")
            shot("pdm-token-without-access")
            ui.click("Sign in with a password"); ui.frames()
            assertEquals(1, closed, "the refused session is closed")
            assertEquals(server, desk.manualForm.address); assertEquals("root@pam", desk.manualForm.user)
            assertEquals(PDM_KIND, desk.manualForm.kind); assertTrue(preferences.option(DESK_PASSWORD_MODE, false))
            ui.text("User · user@realm, for example root@pam or name@pdm")
            assertFails { ui.text(PDM_TOKEN_HINT) }
            shot("pdm-password-form")
            ui.click("API token"); ui.frames()
            ui.text(PDM_TOKEN_HINT)
            shot("pdm-token-form")
        } finally { scene.close(); desk.close(); workspace.close() }
    }
}
