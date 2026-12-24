package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import local.ringleader.core.*
import kotlin.test.*

class NodeUpdatesScreenTest {
    private suspend fun CoroutineScope.shot(name: String, width: Int, height: Int, content: @Composable ColumnScope.() -> Unit) {
        val scene = ImageComposeScene(width, height, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Column(Modifier.fillMaxSize().background(Tech.Canvas).padding(16.dp), Arrangement.spacedBy(10.dp), content = content)
                }
            }
        }
        try {
            repeat(12) { scene.render((it + 1) * 16_000_000L).close(); yield() }
            val png = assertNotNull(scene.render(400_000_000L).encodeToData()).bytes
            assertTrue(png.size > 5_000, name)
            val dir = File(System.getenv("RINGMASTER_NODE_UPDATE_SHOTS") ?: "build/node-updates").apply { mkdirs() }
            File(dir, "$name.png").writeBytes(png)
        } finally { scene.close() }
    }

    @Test fun drawsEveryStep() = runSceneTest {
        val workspace = sampleWorkspace(this)
        try {
            workspace.state.first { it.overview != null }
            val center = workspace.nodeMaintenance.updates
            center.loadAll()
            center.overview.first { all -> all.nodes.size == 2 && all.nodes.values.all { it.versions.value != null } }
            center.review("demo-node-a")
            center.overview.first { it.nodes["demo-node-a"]?.security?.done == true && it.notBackedUp.value != null }
            val state = workspace.state.value
            val member = assertNotNull(state.overview).members.first { it.name == "demo-node-a" }
            for ((width, suffix) in listOf(1200 to "", 620 to "-narrow")) {
                shot("overview$suffix", width, 520) { NodeUpdatesScreen(state, workspace, {}) }
                shot("review$suffix", width, 1150) { NodeUpdatesScreen(state, workspace, {}, initialReview = "demo-node-a") }
            }
            val asking = UpgradeProgress(UpgradePhase.Installing, total = 38, downloaded = 38, configured = 21, current = "openssh-server",
                question = UpgradeQuestion(UpgradeQuestionKind.ConfigFile, "*** sshd_config (Y/I/N/O/D/Z) [default=N] ?", "/etc/ssh/sshd_config"))
            shot("updating", 1000, 330) { NodeUpgradeHeader("demo-node-a", asking, null, {}) {} }
            shot("finished", 1000, 200) {
                NodeUpgradeHeader("demo-node-a", UpgradeProgress(UpgradePhase.Done, 38, configured = 38, rebootAdvised = true), null, {}) {}
            }
            shot("sign-in", 900, 560) { RootSignInDialog("demo-node-a", {}) { _, _ -> } }
            fun running(id: Int, name: String, kind: String) = Guest(member.remote, id, name, member.name, kind, "running")
            val plan = NodeMovePlan(member.name, listOf(GuestMove(running(120, "debian-workbench", "VM"), "demo-node-b"),
                GuestMove(running(121, "web-services", "Container"), "demo-node-b"), GuestMove(running(122, "media-library", "VM"), null, "uses a local disk")))
            shot("restart", 900, 640) { NodeRestartDialog(state, center.overview.value, member, ReadSection.loaded(plan, java.time.Instant.EPOCH), {}) {} }
            shot("restart-narrow", 420, 760) {
                NodeRestartDialog(state, center.overview.value, member, ReadSection.loaded(plan, java.time.Instant.EPOCH), {}) {}
            }
            shot("restart-checking", 900, 560) { NodeRestartDialog(state, center.overview.value, member, ReadSection(loading = true), {}) {} }
        } finally { workspace.close() }
    }

    @Test fun theSummaryNeverCountsAnUnreadNodeAsCurrent() {
        assertEquals("No updates are listed for any node.", nodeUpdatesSummary(listOf(NodeUpdateNeed.Current)))
        assertEquals("1 of 3 nodes has updates. 1 node needs a restart. 1 node could not be read.",
            nodeUpdatesSummary(listOf(NodeUpdateNeed.Updates, NodeUpdateNeed.Restart, NodeUpdateNeed.Offline)))
    }

    @Test fun stepsAndHeadlinesFollowTheNode() {
        val working = UpgradeProgress(UpgradePhase.Installing, total = 4, configured = 2)
        assertEquals(listOf("Download" to UpgradeMark.Done, "Install · 2 of 4" to UpgradeMark.Now, "Finish" to UpgradeMark.Next), upgradeSteps(working))
        assertTrue(upgradeSteps(working.copy(phase = UpgradePhase.Done)).all { it.second == UpgradeMark.Done })
        assertNull(upgradeFraction(UpgradeProgress()))
        assertTrue(upgradeHeadline(working, "The terminal connection was lost.").contains("before the node said it was finished"))
        assertEquals("This node is updated.", upgradeHeadline(working.copy(phase = UpgradePhase.Done), "The terminal connection closed."))
    }

    @Test fun kernelAndSecurityPackagesComeFirst() {
        val shown = filterPackages(samplePackageUpdates, setOf("openssl"), PackageFilter.All).map { it.name }
        assertEquals(listOf("proxmox-kernel-6.14", "openssl", "pve-manager"), shown.take(3))
        assertEquals(listOf("openssl"), filterPackages(samplePackageUpdates, setOf("openssl"), PackageFilter.Security).map { it.name })
    }
}
