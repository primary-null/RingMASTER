@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import local.ringleader.core.*
import kotlin.test.Test
import kotlin.test.assertEquals

/** The fleet says why guests are unknown when a server stops reporting. RINGMASTER_VIEW_SHOTS=<folder> also writes a picture. */
class StatusSilenceTest {
    private val origin = "https://192.0.2.10:8006"

    private fun gateway(node: String, guest: String) = object : InventoryGateway {
        override suspend fun overview(connection: Connection) = Overview(1,
            listOf(100, 101).map { Guest(origin, it, "", "pve-east", "VM", guest) },
            members = listOf(RecordedMember(origin, "pve-east", node, null, null, null, null, null, null, null, null)))
        override suspend fun details(connection: Connection, guest: Guest) = sampleDetails(guest)
    }

    private fun notices(node: String, guest: String, picture: String? = null): Int {
        var count = 0
        runSceneTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val workspace = Workspace(scope, gateway(node, guest))
            workspace.connect(Connection(origin, "reader@pve!view", "test", "aa".repeat(32)))
            Appearance.preview(ThemeMode.Dark)
            val scene = ImageComposeScene(1200, 700, Density(1f), coroutineContext = coroutineContext) {
                MaterialTheme(colorScheme = ringColors) {
                    CompositionLocalProvider(LocalReduceMotion provides true) {
                        Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                            val state by workspace.state.collectAsState()
                            androidx.compose.foundation.layout.Box(Modifier.padding(16.dp)) {
                                InventoryScreen(state, workspace, null, "", {}, "All", {}, {}, {})
                            }
                        }
                    }
                }
            }
            try {
                repeat(8) { scene.render().close(); yield() }
                fun texts(node: SemanticsNode): List<String> =
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
                count = scene.semanticsOwners.flatMap { texts(it.unmergedRootSemanticsNode) }.count { "pve-east has stopped reporting" in it }
                val folder = System.getenv("RINGMASTER_VIEW_SHOTS")
                if (picture != null && folder != null) {
                    scene.render().use { File(folder, picture).writeBytes(it.encodeToData()!!.bytes) }
                }
            } finally {
                scene.close(); scope.cancel(); Appearance.preview(false)
            }
        }
        return count
    }

    @Test fun aServerWithoutReadingsIsExplainedOnce() = assertEquals(1, notices("unknown", "unknown", "silent-server.png"))

    @Test fun aServerThatReportsHasNoNotice() = assertEquals(0, notices("online", "running"))
}
