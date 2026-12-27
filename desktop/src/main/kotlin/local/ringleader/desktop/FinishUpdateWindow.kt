package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.PreparedUpdate
import local.ringleader.core.RELEASE_PAGE
import local.ringleader.core.UpdateInstallation
import local.ringleader.core.UpdateInstallState
import local.ringleader.core.UpdatePackages
import local.ringleader.core.UpdateProblem
import local.ringleader.core.UpdateStep

internal fun finishUpdateWindow(
    installed: InstalledPackage,
    packages: UpdatePackages,
    prepared: PreparedUpdate,
    source: List<ProcessHandle>,
    ready: () -> Unit,
) = application {
    remember { Appearance.load() }
    var attempt by remember { mutableStateOf(UpdateInstallation(packages, installed.version, readyToRestart = true)) }
    var active by remember { mutableStateOf(true) }
    var pending by remember { mutableStateOf(prepared) }
    val status by attempt.state.collectAsState()
    val scope = rememberCoroutineScope()
    val reduced = remember { MotionPreferences().read() }
    fun run(retry: Boolean) {
        if (retry) attempt = UpdateInstallation(packages, installed.version, readyToRestart = java.nio.file.Files.isRegularFile(pending.file))
        val current = attempt
        active = true
        scope.launch {
            try {
                waitForUpdateParents(source)
                val next = withContext(Dispatchers.IO) {
                    if (retry && !java.nio.file.Files.isRegularFile(pending.file)) current.download(prepared.offer) else pending
                } ?: return@launch
                pending = next
                withContext(Dispatchers.IO) { runFinishedUpdate(installed, next, current, terminal = false, reopen = true) }
            } catch (e: UpdateProblem) {
                current.fail(UpdateStep.Install, e.message.orEmpty(), e.next)
            } finally {
                active = false
            }
        }
    }
    val windowState = rememberWindowState(width = 560.dp, height = 610.dp)
    Window(
        onCloseRequest = { if (!active) exitApplication() },
        title = "RingMASTER update",
        icon = AppIcon.large,
        state = windowState,
    ) {
        LaunchedEffect(Unit) {
            withContext(Dispatchers.IO) { ready() }
            run(retry = false)
        }
        LaunchedEffect(status) {
            if ((status as? UpdateInstallState.Done)?.rebootRequired == false) {
                delay(450)
                exitApplication()
            }
        }
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalReduceMotion provides reduced,
            LocalUpdateAnimationVisible provides !windowState.isMinimized,
            LocalDensity provides Density(density.density * Appearance.uiScale, density.fontScale * Appearance.textScale),
        ) {
            MaterialTheme(colorScheme = ringColors, typography = ringTypography) {
                ProvideMotionSystem {
                    Column(Modifier.fillMaxSize().background(Tech.Canvas).verticalScroll(rememberScrollState()).padding(16.dp)) {
                        UpdateProgressView(installed.version, prepared.offer, status, handingOff = active) {
                            if (status is UpdateInstallState.Downloading) MiniAction("Cancel download") { attempt.cancel() }
                            if (!active) {
                                val failure = status as? UpdateInstallState.Failed
                                if (failure != null || status == UpdateInstallState.Cancelled) {
                                    MiniAction("Retry", primary = true) {
                                        if (failure?.stage == UpdateStep.Restart) {
                                            if (runCatching { launchInstalledUpdate(installed) }.isSuccess) exitApplication()
                                        } else run(retry = true)
                                    }
                                    MiniAction("Open download page") { scope.launch(Dispatchers.IO) { openInBrowser(RELEASE_PAGE) } }
                                    MiniAction("Open RingMASTER") {
                                        scope.launch {
                                            val opened = withContext(Dispatchers.IO) { runCatching { reopenAfterUpdateFailure(installed) } }
                                            if (opened.isSuccess) exitApplication()
                                            else attempt.fail(UpdateStep.Restart, "RingMASTER could not reopen.")
                                        }
                                    }
                                }
                                MiniAction("Close") { exitApplication() }
                            }
                        }
                    }
                }
            }
        }
    }
}
