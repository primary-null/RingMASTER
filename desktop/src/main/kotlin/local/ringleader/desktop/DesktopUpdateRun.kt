package local.ringleader.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import local.ringleader.core.OfferedUpdate
import local.ringleader.core.PreparedUpdate
import local.ringleader.core.UpdateInstallation
import local.ringleader.core.UpdateInstallState
import local.ringleader.core.UpdateInstallerResult
import local.ringleader.core.UpdatePackages
import local.ringleader.core.UpdateProblem
import local.ringleader.core.UpdateStep
import local.ringleader.core.compareUpdateVersions
import local.ringleader.core.createOwnerOnlyDirectories
import local.ringleader.core.grantOwnerOnly

internal data class VisibleUpdate(val offer: OfferedUpdate, val installation: UpdateInstallation)

/** Owned by the desktop process, so closing Settings never cancels a transfer or loses the restart confirmation. */
internal class DesktopUpdateRun(private val installed: InstalledPackage) {
    private val packages = UpdatePackages(AppData.cacheDir, AppVersion.value, installed.platform)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    var visible by mutableStateOf<VisibleUpdate?>(null)
        private set
    private var prepared: PreparedUpdate? = null
    var handingOff by mutableStateOf(false)
        private set

    fun download(offer: OfferedUpdate) {
        if (handingOff || visible?.installation?.state?.value.isUpdateBusy()) return
        prepared = null
        val installation = UpdateInstallation(packages, AppVersion.value)
        visible = VisibleUpdate(offer, installation)
        scope.launch {
            val outcome = kotlinx.coroutines.withContext(Dispatchers.IO) { installation.download(offer) }
            if (visible?.installation === installation) prepared = outcome
        }
    }

    fun restart(resident: ResidentRuntime) {
        if (handingOff) return
        val pending = prepared ?: return
        val installation = visible?.installation ?: return
        handingOff = true
        scope.launch {
            val launch = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { startUpdateHelper(installed, pending) }
            }
            launch.onSuccess { resident.quit() }.onFailure { error ->
                handingOff = false
                installation.fail(UpdateStep.Install, (error as? UpdateProblem)?.message ?: "The update window could not start.")
            }
        }
    }

    fun retry(resident: ResidentRuntime) {
        val current = visible ?: return
        if (prepared == null) download(current.offer) else restart(resident)
    }
}

private fun UpdateInstallState?.isUpdateBusy() =
    this is UpdateInstallState.Preparing || this is UpdateInstallState.Downloading || this is UpdateInstallState.Verifying

private const val HELPER_DIR = "finisher"
private const val READY_FILE = "finisher.ready"

internal fun copyUpdateImage(installed: InstalledPackage, target: Path): Path {
    require(!Files.exists(target, NOFOLLOW_LINKS))
    createOwnerOnlyDirectories(target)
    val image = installed.image.toRealPath()
    Files.walk(installed.image).use { sources ->
        sources.filter { it != installed.image }.forEach { path ->
            val dest = target.resolve(installed.image.relativize(path))
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) createOwnerOnlyDirectories(dest)
            else {
                val file = path.toRealPath()
                require(file.startsWith(image) && Files.isRegularFile(file, NOFOLLOW_LINKS))
                Files.copy(file, dest, COPY_ATTRIBUTES)
                if (installed.windows) grantOwnerOnly(dest)
                // The containing directories are private. Keep execute permission on Linux binaries.
            }
        }
    }
    return target.resolve(installed.image.relativize(installed.launcher))
}

/**
 * For starting a packaged launcher from this one. A launcher marks its own process with this variable and children inherit it;
 * on Arch, a launcher that finds the mark exits at once instead of starting the app.
 */
internal fun ProcessBuilder.withoutLauncherMark(os: String = System.getProperty("os.name")): ProcessBuilder =
    apply { if (!os.startsWith("Windows", ignoreCase = true)) environment().remove(LAUNCHER_MARK) }

internal const val LAUNCHER_MARK = "_JPACKAGE_LAUNCHER"

internal fun startUpdateHelper(installed: InstalledPackage, prepared: PreparedUpdate) {
    val job = prepared.record.parent
    val ready = job.resolve(READY_FILE)
    Files.deleteIfExists(ready)
    val helper = job.resolve(HELPER_DIR)
    val launcher = helper.resolve(installed.image.relativize(installed.launcher))
    if (!Files.isRegularFile(launcher, NOFOLLOW_LINKS)) {
        val staging = job.resolve("finisher-copy")
        try {
            copyUpdateImage(installed, staging)
            Files.move(staging, helper, ATOMIC_MOVE)
        } finally {
            if (Files.exists(staging, NOFOLLOW_LINKS)) runCatching { removeCopiedUpdateImage(staging) }
        }
    }
    val child = ProcessBuilder(launcher.toString(), "--finish-update", prepared.record.toString()).withoutLauncherMark()
        .directory(helper.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while (child.isAlive && System.nanoTime() < deadline) {
        if (Files.isRegularFile(ready, NOFOLLOW_LINKS)) return
        Thread.sleep(50)
    }
    if (child.isAlive) child.destroy()
    throw UpdateProblem("The update window could not get ready.", "Keep RingMASTER open and retry.")
}

internal fun removeCopiedUpdateImage(dir: Path) {
    Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
}

/** Reject a direct invocation from an installed or development launcher, including one pointed at a valid record. */
internal fun finishDesktopUpdate(record: Path) {
    if (updatesDisabled()) return
    val platform = desktopUpdatePlatform() ?: return
    val installed = installedUpdatePackage(platform, runningHere = false) ?: return
    if (compareUpdateVersions(AppVersion.value, installed.version) != 0) return
    val packages = UpdatePackages(AppData.cacheDir, installed.version, platform)
    val prepared = runCatching { packages.reopen(record) }.getOrNull() ?: return
    val helper = prepared.record.parent.resolve(HELPER_DIR)
    val expected = helper.resolve(installed.image.relativize(installed.launcher))
    if (!Files.isRegularFile(expected, NOFOLLOW_LINKS) || updateLauncher() != expected.toRealPath()) return
    // The launcher that staged the private image has to be the actual installed desktop process.
    val ancestors = generateSequence(ProcessHandle.current().parent().orElse(null)) { it.parent().orElse(null) }
    val source = installedUpdateProcesses(ancestors, expected.toRealPath(), installed.launcher, ::processLauncher)
    if (source.isEmpty()) return
    finishUpdateWindow(installed, packages, prepared, source) {
        val ready = Files.createFile(prepared.record.parent.resolve(READY_FILE))
        grantOwnerOnly(ready)
    }
}

private fun processLauncher(process: ProcessHandle): Path? =
    process.info().command().orElse(null)?.let { runCatching { Path.of(it).toRealPath() }.getOrNull() }

/**
 * The installed app's processes above this one, nearest first; empty when something else started it. On Windows a packaged
 * launcher starts itself a second time and waits for that child, so the helper and the app are each two processes.
 */
internal fun <T> installedUpdateProcesses(ancestors: Sequence<T>, helper: Path, installed: Path, launcher: (T) -> Path?): List<T> =
    ancestors.dropWhile { launcher(it) == helper }.takeWhile { launcher(it) == installed }.toList()

/** Waits for all of [processes]: the outer Windows launcher holds the installed files a moment longer than the app itself. */
internal suspend fun waitForUpdateParents(processes: List<ProcessHandle>) {
    repeat(600) {
        if (processes.none { it.isAlive }) return
        delay(100)
    }
    throw UpdateProblem("The previous RingMASTER process did not close.", "Quit RingMASTER from its tray menu, then retry.")
}

internal fun takeInstallLock(): InstanceLock = when (val lock = InstanceLock.acquire(AppData.configDir)) {
    is InstanceLock.Outcome.Owner -> lock.lock
    InstanceLock.Outcome.Taken -> throw UpdateProblem("RingMASTER is still running.", "Choose Quit RingMASTER in its tray menu, then retry.")
    is InstanceLock.Outcome.Failed -> throw UpdateProblem(lock.reason, "Close RingMASTER and try again.")
}

internal fun runFinishedUpdate(
    installed: InstalledPackage,
    prepared: PreparedUpdate,
    installation: UpdateInstallation,
    terminal: Boolean,
    reopen: Boolean,
): Boolean {
    var lock: InstanceLock? = null
    return try {
        val held = takeInstallLock()
        lock = held
        val current = installedUpdatePackage(installed.platform, runningHere = false)
        if (current != installed) throw UpdateProblem("The installed version changed while the update was waiting.", "Check for updates again.")
        checkUpdateFilesInUse(installed)
        var newPackage = installed
        installation.install(prepared.record, { packageFile ->
            val result = runUpdateInstaller(installed, packageFile, terminal)
            if (result == UpdateInstallerResult.Installed) {
                val registered = installedUpdatePackage(installed.platform, runningHere = false)
                if (registered == null || compareUpdateVersions(registered.version, packageFile.offer.manifest.version) != 0) {
                    throw UpdateProblem("The package manager did not register the expected version.", "Use the release page to repair the install.")
                }
                newPackage = registered
            }
            result
        }, restart = if (reopen) {
            {
                held.release()
                launchInstalledUpdate(newPackage)
            }
        } else null)
    } catch (e: UpdateProblem) {
        installation.fail(UpdateStep.Install, e.message.orEmpty(), e.next, e.command)
        false
    } finally {
        lock?.release()
    }
}

internal fun launchInstalledUpdate(installed: InstalledPackage) {
    launchUpdateApp(installed.launcher)
}

internal fun reopenAfterUpdateFailure(installed: InstalledPackage) {
    val launcher = installedUpdatePackage(installed.platform, runningHere = false)?.launcher ?: updateLauncher()
        ?: throw UpdateProblem("RingMASTER could not reopen.")
    launchUpdateApp(launcher)
}

private fun launchUpdateApp(launcher: Path) {
    ProcessBuilder(launcher.toString()).withoutLauncherMark().directory(launcher.parent.toFile())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
}
