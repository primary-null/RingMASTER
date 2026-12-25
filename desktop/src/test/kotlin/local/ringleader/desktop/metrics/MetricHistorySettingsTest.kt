@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package local.ringleader.desktop.metrics

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricTarget
import local.ringleader.core.metrics.archive.ARCHIVE_MB
import local.ringleader.core.metrics.archive.MetricArchives
import local.ringleader.desktop.AppData
import local.ringleader.desktop.AppHost
import local.ringleader.desktop.Appearance
import local.ringleader.desktop.CreateScene
import local.ringleader.desktop.LocalAppHost
import local.ringleader.desktop.LocalReduceMotion
import local.ringleader.desktop.MotionPreferences
import local.ringleader.desktop.Tech
import local.ringleader.desktop.ringColors
import local.ringleader.desktop.runSceneTest

class MetricHistorySettingsTest {
    @Test fun settingsPersistChoicesShowUsageAndDeleteWithConfirmation() = runSceneTest {
        Appearance.preview(false)
        MetricHistoryPreference.preview(enabled = true, limitMb = 250)
        val sandbox = Files.createTempDirectory("metric-history-ui")
        val prefsFile = sandbox.resolve("motion.txt")
        val prefs = MotionPreferences(prefsFile)
        val archiveRoot = sandbox.resolve("metric-history")
        val t0 = 1_760_000_000.0
        val archives = MetricArchives(archiveRoot, clock = { t0 + 60.0 })
        val key = MetricKey(MetricTarget.Node("pve-ui"), Metric.Cpu)
        val handle = archives.open("https://192.0.2.55:8006")
        handle.append(listOf(MetricPoint(key, t0, 0.42)))
        archives.flush()

        val scene = ImageComposeScene(900, 720, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Column(Modifier.padding(20.dp)) {
                            MetricHistorySettings(archives = archives, prefs = prefs)
                        }
                    }
                }
            }
        }
        val ui = CreateScene(scene)
        try {
            ui.frames()
            ui.text("Metric history")
            ui.text("Keep metric history on this computer")
            ui.text("100 MB")
            ui.text("250 MB")
            ui.text("1 GB")
            ui.text("Now using < 1 MB")
            ui.text("Delete saved history")
            ui.text("Values RingMASTER has read are kept for up to 90 days, on this computer only. Proxmox keeps its own history either way.")

            suspend fun clickText(label: String) {
                val node = ui.nodes().first { n ->
                    n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.equals(label, ignoreCase = true) } == true
                }
                val at = node.boundsInWindow.center
                scene.sendPointerEvent(PointerEventType.Move, at)
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
                ui.frames()
            }

            clickText("1 GB")
            assertEquals(1024, MetricHistoryPreference.limitMb)
            assertEquals(1024, MotionPreferences(prefsFile).number(METRIC_HISTORY_LIMIT_MB_KEY, -1))

            clickText("100 MB")
            assertEquals(100, MetricHistoryPreference.limitMb)
            assertEquals(100, MotionPreferences(prefsFile).number(METRIC_HISTORY_LIMIT_MB_KEY, -1))

            // Open confirmation dialog and cancel first.
            clickText("Delete saved history")
            ui.text("Delete saved metric history?")
            clickText("Cancel")
            assertTrue(archives.usage.value > 0L)

            // Open confirmation dialog and confirm delete.
            clickText("Delete saved history")
            clickText("Delete")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (archives.usage.value != 0L && System.nanoTime() < deadline) {
                Thread.sleep(10L)
                ui.frames()
            }
            ui.frames()
            assertEquals(0L, archives.usage.value)
            ui.text("Now using 0 MB")

            // Toggle preference off via API/state and verify persistence.
            MetricHistoryPreference.setEnabled(false, prefs, archives)
            assertFalse(MotionPreferences(prefsFile).option(METRIC_HISTORY_ENABLED_KEY, true))
        } finally {
            scene.close()
            handle.close()
            archives.close()
            MetricHistoryPreference.preview(enabled = true, limitMb = 250)
            sandbox.toFile().deleteRecursively()
        }
    }

    @Test fun settingsBlockShowsProblemAndIsHiddenInBrowserMode() = runSceneTest {
        Appearance.preview(false)
        MetricHistoryPreference.preview(enabled = true, limitMb = 250)
        val sandbox = Files.createTempDirectory("metric-history-web")
        val prefs = MotionPreferences(sandbox.resolve("motion.txt"))
        val archiveRoot = sandbox.resolve("metric-history")
        // Trigger a real write problem by placing a regular file where the server dir goes.
        Files.createDirectories(archiveRoot)
        val server = "https://192.0.2.56:8006"
        val archives = MetricArchives(archiveRoot, clock = { 1_760_000_000.0 })
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(server.toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        Files.writeString(archiveRoot.resolve(digest), "blocker")
        val handle = archives.open(server)
        handle.append(listOf(MetricPoint(MetricKey(MetricTarget.Node("n1"), Metric.Cpu), 1_760_000_000.0, 0.5)))
        archives.flush()

        val desktopScene = ImageComposeScene(900, 500, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Column(Modifier.padding(20.dp)) { MetricHistorySettings(archives = archives, prefs = prefs) }
                    }
                }
            }
        }
        val webScene = ImageComposeScene(900, 500, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true, LocalAppHost provides AppHost(true)) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Column(Modifier.padding(20.dp)) { MetricHistorySettings(archives = archives, prefs = prefs) }
                    }
                }
            }
        }
        try {
            val dUi = CreateScene(desktopScene)
            dUi.frames()
            dUi.text(archives.problem.value!!)

            val wUi = CreateScene(webScene)
            wUi.frames()
            assertFails { wUi.text("Metric history") }
        } finally {
            desktopScene.close()
            webScene.close()
            handle.close()
            archives.close()
            sandbox.toFile().deleteRecursively()
        }
    }

    @Test fun usageFormattingAndAppDataRemoves() {
        assertEquals("0 MB", formatArchiveUsage(0L))
        assertEquals("< 1 MB", formatArchiveUsage(4096L))
        assertEquals("42 MB", formatArchiveUsage(42L * ARCHIVE_MB))
        assertEquals("1.0 GB", formatArchiveUsage(1024L * ARCHIVE_MB))
        assertTrue("Saved metric history" in AppData.removes)
    }
}
