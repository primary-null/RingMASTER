@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.delay
import local.ringleader.core.*
import java.nio.file.Files
import kotlin.test.*

/** The pages in a window as narrow as a phone: names, buttons and labels keep their room, also with large text. */
class NarrowWindowTest {
    private val width = 388

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = buildList {
        fun visit(n: SemanticsNode) { add(n); n.children.forEach(::visit) }
        scene.semanticsOwners.forEach { visit(it.unmergedRootSemanticsNode) }
    }

    private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    /** What is wrong with [node]: outside the window's width, cut short, or squeezed into a column of single letters. */
    private fun fault(node: SemanticsNode): String? {
        val b = node.boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val layout = layouts.firstOrNull() ?: return "has no layout"
        return when {
            b.width < 6f || b.height < 6f -> "has no room: $b"
            b.left < 0f || b.right > width + 1f -> "is outside the window: $b"
            (0 until layout.lineCount).any { layout.isLineEllipsized(it) || layout.getLineRight(it) > layout.size.width + 1f } -> "is cut short"
            node.words().length > 6 && layout.lineCount > node.words().length / 3 -> "runs down the page in ${layout.lineCount} lines"
            else -> null
        }
    }

    private fun assertWhole(scene: ImageComposeScene, label: String) {
        val found = nodes(scene).filter { it.words().equals(label, ignoreCase = true) }
        assertTrue(found.isNotEmpty(), "\"$label\" is not on the page")
        val faults = found.map(::fault)
        assertTrue(faults.any { it == null }, "\"$label\" ${faults.first()}")
    }

    /** Draws [content] in the narrow window at normal and at large text, and runs [check] on each. */
    private fun narrow(content: @Composable (MatrixLab, Workspace) -> Unit, check: suspend (ImageComposeScene, MatrixLab) -> Unit) = runSceneTest {
        val root = Files.createTempDirectory("narrow-window")
        val workspace = Workspace(this)
        try {
            val lab = MatrixLab(root)
            for (text in listOf(1f, 1.3f)) {
                val scene = ImageComposeScene(width, 1400, Density(1f, text), coroutineContext = coroutineContext) {
                    MaterialTheme(colorScheme = ringColors) {
                        CompositionLocalProvider(LocalReduceMotion provides true, LocalHoodProbe provides true) {
                            Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { content(lab, workspace) }
                        }
                    }
                }
                try { MatrixDriver().frames(scene, 8); check(scene, lab) } finally { scene.close() }
            }
        } finally { workspace.close(); root.toFile().deleteRecursively() }
    }

    private fun guestTab(tab: String, check: suspend (ImageComposeScene, MatrixLab) -> Unit) = narrow({ lab, workspace ->
        GuestDetailPage(lab.state(lab.vm), workspace, {}, { _, _ -> }, initialTab = tab, pins = lab.pins, connectionKey = lab.origin)
    }, check)

    @Test fun everySnapshotShowsItsNameBesideItsButtons() = guestTab("Snapshots") { scene, lab ->
        val snapshots = lab.inspectionFor(lab.vm).snapshots.value.orEmpty()
        assertTrue(snapshots.size > 2)
        snapshots.forEach { assertWhole(scene, it.name) }
        for (button in listOf("Rollback", "Delete")) {
            val buttons = nodes(scene).filter { it.words().equals(button, ignoreCase = true) }
            assertEquals(snapshots.count { !it.current }, buttons.size)
            buttons.forEach { assertNull(fault(it), button) }
        }
    }

    @Test fun hardwareKeepsVolumesAndAdaptersWhole() = guestTab("Hardware") { scene, lab ->
        val hardware = assertNotNull(lab.inspectionFor(lab.vm).hardware.value)
        assertTrue(hardware.disks.isNotEmpty() && hardware.nics.isNotEmpty())
        hardware.disks.forEach { d ->
            assertWhole(scene, d.key)
            d.size?.let { assertWhole(scene, it) }
            d.storage?.let { assertWhole(scene, it) }
        }
        hardware.nics.forEach { n -> n.properties["bridge"]?.let { assertWhole(scene, "bridge $it") } }
    }

    @Test fun summaryKeepsAddressesAndGauges() = guestTab("Summary") { scene, lab ->
        assertWhole(scene, lab.inspectionFor(lab.vm).addresses.value.orEmpty().joinToString("  ·  "))
        for (label in listOf("Addresses", "CPU", "Memory")) assertWhole(scene, label)
    }

    @Test fun guestNamesKeepTheirLineInTheFleet() = narrow({ lab, workspace ->
        InventoryScreen(lab.state(), workspace, "Sample", "", {}, "All", {}, {}, {}, lab.pins, lab.origin)
    }) { scene, lab ->
        val names = lab.overview.guests.map { it.name }.filter { it.length in 3..16 }.toSet()
        val shown = nodes(scene).filter { it.words() in names && it.boundsInRoot.height > 0f }
        assertTrue(shown.isNotEmpty(), "no guest row was drawn")
        shown.forEach { assertNull(fault(it), it.words()) }
        assertWhole(scene, "Search name · node · ID · tag")
    }

    @Test fun vpnPeersKeepTheirNames() = narrow({ _, _ ->
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val session = androidx.compose.runtime.remember { VpnSession(scope, VpnScreenScenesTest.FakeVpn(VpnScreenScenesTest.snapshot()), hostActions = true) }
        VpnScreen(session, "https://100.64.0.10:8006", emptyList()) {}
    }) { scene, _ ->
        val driver = MatrixDriver(clockStart = 1_000_000_000L)
        var tries = 0
        while (nodes(scene).none { it.words() == "pve-alpha" } && tries++ < 100) { delay(20); driver.frames(scene, 2) }
        for (label in listOf("pve-alpha", "subnet-gw", "laptop-07", "Include machines shared by others", "Find Proxmox")) assertWhole(scene, label)
    }

    @Test fun underTheHoodFitsTheWindow() = narrow({ _, _ ->
        UnderTheHoodScreen(WorkspaceState(connected = true, address = SAMPLE_ADDRESS))
    }) { scene, _ -> for (label in listOf("Errors only", "Diagnostics…", "ENGINE", "INSPECTOR")) assertWhole(scene, label) }
}
