@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import local.ringleader.core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Inspector's tiles, facts and power actions. RINGMASTER_VIEW_SHOTS=<folder> also writes pictures. */
class InspectorTest {
    private val now = 1_800_000_000L
    private val day = 86_400L
    private fun guest(status: String = "running") = Guest("https://pve.example.test:8006", 101, "web", "node-a", "VM", status)
    private fun snapshot(name: String, time: Long?, current: Boolean = false) = GuestSnapshot(name, null, time, null, false, current)
    private fun backup(time: Long?, verification: String? = null) =
        GuestBackup("store:backup/one", "store", time, 1L shl 30, null, false, verification)

    @Test fun theAddressIsTheOrdinaryOneAndTheRestAreCounted() {
        val section = InspectionSection(listOf("100.64.0.7 (Tailscale)", "2001:db8::5/64", "192.0.2.10/24"))
        val fact = addressFact(guest(), section, false)
        assertEquals("192.0.2.10", fact.value); assertEquals("+2 more", fact.note); assertTrue(fact.identity)
        assertEquals(GUEST_OFF_ADDRESSES, addressFact(guest("stopped"), section, false).note, "an old address is not shown for a guest that is off")
        assertEquals("None reported", addressFact(guest(), InspectionSection(emptyList()), false).value)
    }

    @Test fun whatWasNotReadIsNeverShownAsNone() {
        assertEquals("—", backupFact(null, false, now).value)
        assertEquals("Reading…", backupFact(InspectionSection(), true, now).value)
        assertEquals("Unavailable", backupFact(InspectionSection(emptyList(), BACKUPS_NONE_ACTIVE), false, now).value)
        assertEquals("None found", backupFact(InspectionSection(emptyList()), false, now).value)
        assertEquals("Unavailable", snapshotFact(InspectionSection(error = "Not permitted for this token"), false, now).value)
        assertEquals("Not permitted for this token", snapshotFact(InspectionSection(error = "Not permitted for this token"), false, now).note)
    }

    @Test fun backupsAndSnapshotsShowTheirAge() {
        val fact = backupFact(InspectionSection(listOf(backup(now - 2 * day), backup(now - 9 * day))), false, now)
        assertEquals("2 d 0 h ago", fact.value); assertEquals("store", fact.note); assertFalse(fact.warn)
        val failed = backupFact(InspectionSection(listOf(backup(now - day, "failed"))), false, now)
        assertTrue(failed.warn); assertEquals("Verification failed", failed.note)
        val saved = listOf(snapshot("old", now - 40 * day), snapshot("new", now - 3 * day), snapshot("current", null, current = true))
        val counted = snapshotFact(InspectionSection(saved), false, now)
        assertEquals("2", counted.value); assertEquals("newest 3 d 0 h ago", counted.note); assertEquals("Newest: new", counted.help)
        assertEquals("None", snapshotFact(InspectionSection(saved.takeLast(1)), false, now).value)
    }

    @Test fun theReportIsReadOnceAndAgainWhenTheGuestStarts() {
        val lab = MatrixLab(Files.createTempDirectory("inspector"))
        try {
            val read = lab.state(lab.vm).copy(connected = true, inspectionLoading = false, detailsLoading = false, detailsError = null)
            assertFalse(guestReportWanted(read))
            val unread = read.copy(inspection = null)
            assertTrue(guestReportWanted(unread))
            assertFalse(guestReportWanted(unread.copy(stale = true)))
            assertFalse(guestReportWanted(unread.copy(inspectionLoading = true)))
            assertFalse(guestReportWanted(unread.copy(detailsError = "Refused")), "a guest that refused its details is not asked for more")
            assertFalse(guestReportWanted(unread.copy(kind = PDM_KIND)))
            val wasOff = read.copy(inspection = read.inspection!!.copy(addresses = InspectionSection(error = GUEST_OFF_ADDRESSES)))
            assertTrue(guestReportWanted(wasOff))
        } finally { lab.sandbox.toFile().deleteRecursively() }
    }

    @Test fun everyPanelShowsItsTilesAndARunningGuestCanBeRebooted() {
        val lab = MatrixLab(Files.createTempDirectory("inspector"))
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val workspace = Workspace(scope)
        try {
            val vm = words("guest", lab, workspace, lab.state(lab.vm))
            assertTrue(listOf("CPU", "MEMORY", "ADDRESS", "LAST BACKUP", "SNAPSHOTS", "UPTIME", "NODE", "TEMPLATE").all { it in vm }, "$vm")
            assertTrue(listOf("SHUT DOWN", "REBOOT", "HARD STOP").all { it in vm }, "$vm")
            val off = words("guest-off", lab, workspace, lab.state(lab.stoppedVm))
            assertTrue("POWERED OFF" in off && "START" in off && "REBOOT" !in off, "$off")
            val cluster = words("cluster", lab, workspace, lab.state().copy(selected = null, selectedNode = null))
            assertTrue(listOf("GUEST NETWORK", "TOP CPU", "TOP MEMORY").all { it in cluster }, "$cluster")
            words("node", lab, workspace, lab.state().copy(selected = null, selectedNode = "pve-east"))
            words("guest-large", lab, workspace, lab.state(lab.longVm), text = 1.5f)
        } finally { workspace.close(); scope.cancel(); lab.sandbox.toFile().deleteRecursively() }
    }

    private fun words(name: String, lab: MatrixLab, workspace: Workspace, state: WorkspaceState, text: Float = 1f): Set<String> {
        val scene = ImageComposeScene(1440, 1000, Density(1f, text)) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Box(Modifier.fillMaxSize().padding(16.dp)) {
                            InventoryScreen(state, workspace, "Sample", "", {}, "All", {}, {}, {}, lab.pins, lab.origin)
                        }
                    }
                }
            }
        }
        try {
            var time = 0L
            repeat(12) { time += 50_000_000L; scene.render(time).close() }
            val shots = System.getenv("RINGMASTER_VIEW_SHOTS")?.let(::File)?.apply { mkdirs() }
            if (shots != null) scene.render(time).use { File(shots, "inspector-$name.png").writeBytes(it.encodeToData()!!.bytes) }
            val out = HashSet<String>()
            fun visit(node: SemanticsNode) {
                node.config.getOrNull(SemanticsProperties.Text)?.let { out.add(it.joinToString("") { part -> part.text }) }
                node.children.forEach(::visit)
            }
            scene.semanticsOwners.forEach { visit(it.unmergedRootSemanticsNode) }
            return out
        } finally { scene.close() }
    }
}
