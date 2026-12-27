@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop.backups

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.yield
import local.ringleader.core.PDM_KIND
import local.ringleader.core.WorkspaceState
import local.ringleader.core.backups.BackupCopies
import local.ringleader.core.backups.BackupCopy
import local.ringleader.core.backups.BackupGuest
import local.ringleader.core.backups.BackupGuestKey
import local.ringleader.core.backups.BackupJob
import local.ringleader.core.backups.BackupOverview
import local.ringleader.core.backups.BackupRead
import local.ringleader.core.backups.BackupRun
import local.ringleader.core.backups.BackupSelection
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ThemeMode
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackupsPageTest {
    private val now = Instant.parse("2026-12-26T12:00:00Z")
    private val mail = BackupGuest(BackupGuestKey("qemu", 101), "Mail.example.test", "north", false)
    private val build = BackupGuest(BackupGuestKey("lxc", 102), "Build.example.test", "south", false)
    private val template = BackupGuest(BackupGuestKey("qemu", 900), "Test template", "north", true)
    private val job = BackupJob("nightly-vault", true, "03:00", now.plusSeconds(54000), "vault", "7 daily", null,
        BackupSelection.All(emptySet()))
    private val started = now.minusSeconds(8 * 3600)
    private val overview = BackupOverview(
        now, BackupRead(listOf(mail, build, template)), BackupRead(listOf(job)), BackupRead(emptySet()),
        BackupRead(listOf(
            BackupRun(mail.key, mail.node, started, started.plusSeconds(300), false),
            BackupRun(build.key, build.node, started, started.plusSeconds(150), true),
        )), now.minusSeconds(35 * 86400L), mapOf("north" to BackupRead(ZoneId.of("UTC")), "south" to BackupRead(ZoneId.of("UTC"))),
    )
    private val copies = BackupCopies(now, listOf(BackupCopy(mail.key, mail.node, "vault", started, 1024L * 1024)))

    @Test fun tableShowsAttentionFirstAndOpensDetailsJobsAndTemplates() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        var reads = 0
        val scene = ImageComposeScene(1100, 900, Density(1f), coroutineContext = coroutineContext) {
            Frame { BackupsView(overview, copies, now, false, false, null, {}, { reads++ }, {}) }
        }
        try {
            frame(scene)
            val initial = texts(scene)
            assertEquals(0, reads)
            assertTrue(initial.any { "1 at risk" in it && "1 protected" in it }, initial.toString())
            assertTrue(initial.indexOfFirst { it.contains(build.name) } in 0 until initial.indexOfFirst { it.contains(mail.name) })
            assertTrue(initial.none { it.contains(template.name) })
            click(scene, "Build.example.test")
            frame(scene)
            assertTrue(texts(scene).any { "last recorded backup attempt failed" in it })
            click(scene, "Close details")
            frame(scene)
            click(scene, "Protected")
            frame(scene)
            assertTrue(texts(scene).none { build.name in it })
            click(scene, "All states")
            frame(scene)
            val search = nodes(scene).firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
            assertTrue(search(AnnotatedString("Build")))
            frame(scene)
            assertTrue(texts(scene).none { mail.name in it })
            assertTrue(search(AnnotatedString("")))
            frame(scene)
            click(scene, "Check backup storage")
            assertEquals(1, reads)
            click(scene, "Jobs")
            frame(scene)
            assertTrue(texts(scene).any { "nightly-vault" in it })
            assertTrue(texts(scene).any { "7 daily" in it })
            click(scene, "Templates")
            frame(scene)
            assertTrue(texts(scene).any { "Test template" in it })
        } finally {
            scene.close()
            Appearance.preview(false)
        }
    }

    @Test fun aNarrowWindowWithLargeTextStillShowsWhatAJobCovers() = runSceneTest {
        Appearance.preview(ThemeMode.Dark)
        val scene = ImageComposeScene(900, 900, Density(1f, 1.5f), coroutineContext = coroutineContext) {
            Frame { BackupsView(overview, copies, now, false, false, null, {}, {}, {}) }
        }
        try {
            frame(scene)
            click(scene, "Jobs")
            frame(scene)
            for (fact in listOf("03:00", "vault", "7 daily", "Mail.example.test (101)")) {
                val shown = nodes(scene).last { node -> node.labels().any { fact in it } }.boundsInWindow
                assertTrue(shown.height > 10f, "$fact is cut off: $shown")
            }
        } finally {
            scene.close()
            Appearance.preview(false)
        }
    }

    @Test fun pdmRequiresADirectConnection() = runSceneTest {
        val scene = ImageComposeScene(900, 750, Density(1f, 1.5f), coroutineContext = coroutineContext) {
            Frame { BackupsPage(WorkspaceState(kind = PDM_KIND), null) }
        }
        try {
            frame(scene)
            assertTrue(texts(scene).any { "Open the Proxmox cluster directly" in it })
        } finally { scene.close() }
    }

    /** Writes pictures of both views in every theme when RINGMASTER_BACKUP_SHOTS names a folder. */
    @Test fun pictures() = runSceneTest {
        val folder = System.getenv("RINGMASTER_BACKUP_SHOTS")?.let(::File) ?: return@runSceneTest
        folder.mkdirs()
        try {
            for (theme in ThemeMode.entries.filterNot { it == ThemeMode.System }) {
                Appearance.preview(theme)
                for ((width, scale) in listOf(900 to 1.5f, 1600 to 1f)) {
                    val scene = ImageComposeScene(width, 900, Density(1f, scale), coroutineContext = coroutineContext) {
                        Frame { BackupsView(overview, copies, now, false, false, null, {}, {}, {}) }
                    }
                    try {
                        frame(scene)
                        capture(scene, File(folder, "backups-${theme.name.lowercase()}-$width.png"))
                        click(scene, "Jobs")
                        frame(scene)
                        capture(scene, File(folder, "jobs-${theme.name.lowercase()}-$width.png"))
                    } finally { scene.close() }
                }
            }
        } finally { Appearance.preview(false) }
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        MaterialTheme(colorScheme = ringColors) {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Surface(color = Tech.Canvas, contentColor = Tech.Ink, content = content)
            }
        }
    }

    private fun capture(scene: ImageComposeScene, file: File) {
        scene.render().use { file.writeBytes(it.encodeToData()!!.bytes) }
    }

    private suspend fun frame(scene: ImageComposeScene) {
        repeat(4) { scene.render().close(); yield() }
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = buildList {
        fun visit(node: SemanticsNode) {
            add(node)
            node.children.forEach(::visit)
        }
        scene.semanticsOwners.forEach { visit(it.rootSemanticsNode) }
    }

    private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun texts(scene: ImageComposeScene) = nodes(scene).flatMap { it.labels() }

    private fun click(scene: ImageComposeScene, label: String) {
        val action = nodes(scene).filter { node -> node.labels().any { it.contains(label, ignoreCase = true) } }
            .firstNotNullOfOrNull { node ->
                generateSequence(node) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }
            }
        assertTrue(action?.invoke() == true, "Could not click $label. Visible: ${texts(scene)}")
    }
}
