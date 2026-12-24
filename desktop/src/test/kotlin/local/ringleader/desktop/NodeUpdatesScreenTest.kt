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
            shot("restart", 900, 640) {
                NodeRestartDialog(state, center.overview.value, member, ReadSection.loaded(plan, java.time.Instant.EPOCH), {}) { _, _ -> }
            }
            shot("restart-narrow", 420, 760) {
                NodeRestartDialog(state, center.overview.value, member, ReadSection.loaded(plan, java.time.Instant.EPOCH), {}) { _, _ -> }
            }
            shot("restart-checking", 900, 560) { NodeRestartDialog(state, center.overview.value, member, ReadSection(loading = true), {}) { _, _ -> } }
            val warned = center.overview.value.copy(cluster = ReadSection.loaded(
                ClusterHealth(true, true, 2, 2, "demo-node-b", ClusterVotes(mapOf("demo-node-a" to 1, "demo-node-b" to 1),
                    setOf("demo-node-a", "demo-node-b"))), java.time.Instant.EPOCH))
            val unsure = NodeMovePlan(member.name, plan.guests + GuestMove(running(123, "backup-target", "VM").copy(status = "unknown"), null,
                "its state is not known"))
            shot("restart-warned", 900, 760) {
                NodeRestartDialog(state, warned, member, ReadSection.loaded(unsure, java.time.Instant.EPOCH), {}) { _, _ -> }
            }
            shot("restarting", 1000, 330) {
                val rows = center.overview.value.nodes.mapValues { (name, row) -> row.copy(restarting = name == "demo-node-a") }
                MaintenanceStatusLine(NodeMaintenanceStatus("demo-node-a", false, "Restart sent. The node goes offline for a few minutes."))
                assertNotNull(state.overview).members.sortedBy { it.name }.forEach { one ->
                    NodeUpdateItem(state, one, rows[one.name], nodeUpdateNeed(one, rows[one.name]), false, {}) {}
                }
            }
            shot("shell-open", 1000, 230) {
                NodeUpgradeHeader("demo-node-a", asking.copy(question = null, shellOpen = true), null, {}) {}
            }
        } finally { workspace.close() }
    }

    @Test fun theSummaryNeverCountsAnUnreadNodeAsCurrent() {
        assertEquals("No updates are listed for any node.", nodeUpdatesSummary(listOf(NodeUpdateNeed.Current)))
        assertEquals("1 of 3 nodes has updates. 1 node needs a restart. 1 node could not be read.",
            nodeUpdatesSummary(listOf(NodeUpdateNeed.Updates, NodeUpdateNeed.Restart, NodeUpdateNeed.Offline)))
    }

    @Test fun aRestartSaysWhatHappensToTheQuorum() {
        val member = RecordedMember("https://fixture.test:8006", "n0", "online", null, null, null, null, null, null, null, null)
        fun warning(health: ClusterHealth) = quorumWarning(ReadSection.loaded(health, java.time.Instant.EPOCH), member)
        val votes = ClusterVotes(mapOf("n0" to 1, "n1" to 1), setOf("n0", "n1"))
        assertNull(warning(ClusterHealth(true, true, 2, 2, "n0", votes.copy(device = 1, deviceConnected = true))))
        assertTrue("only 1 of 2 votes" in warning(ClusterHealth(true, true, 2, 2, "n0", votes)).orEmpty())
        assertTrue("may lose" in warning(ClusterHealth(true, true, 2, 2, "n0")).orEmpty())
        assertNull(quorumWarning(ReadSection(loading = true), member))
        assertTrue("could not be read" in quorumWarning(ReadSection<ClusterHealth>().failed("no answer"), member).orEmpty())
    }

    @Test fun aRestartingNodeIsNeitherDueNorDone() {
        val member = RecordedMember("https://fixture.test:8006", "n0", "online", null, null, null, null, null, null, null, null)
        val row = NodeUpdateRow(ReadSection.loaded(emptyList(), java.time.Instant.EPOCH), restarting = true)
        assertEquals(NodeUpdateNeed.Restarting, nodeUpdateNeed(member, row))
        assertEquals("1 node is restarting.", nodeUpdatesSummary(listOf(NodeUpdateNeed.Restarting, NodeUpdateNeed.Current)))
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
