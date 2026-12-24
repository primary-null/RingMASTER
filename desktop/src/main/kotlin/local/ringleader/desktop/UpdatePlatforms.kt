package local.ringleader.desktop

import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit
import local.ringleader.core.PreparedUpdate
import local.ringleader.core.UpdateInstallerResult
import local.ringleader.core.UpdateProblem
import local.ringleader.core.compareUpdateVersions
import local.ringleader.core.grantOwnerOnly
import local.ringleader.core.updatePlatform

internal fun updatesDisabled() = System.getenv("RINGMASTER_DISABLE_UPDATES") == "1"
internal fun desktopUpdatePlatform(): String? = updatePlatform(
    System.getProperty("os.name"), runCatching { Files.readString(Path.of("/etc/os-release")) }.getOrDefault(""),
)

internal data class InstalledPackage(val platform: String, val launcher: Path, val version: String) {
    val windows get() = platform == "windows-x64-msi"
    val image: Path get() = if (windows) launcher.parent else launcher.parent.parent
}

internal fun updateLauncher(): Path? = System.getProperty("jpackage.app-path")?.let {
    runCatching { Path.of(it).toRealPath() }.getOrNull()
}

internal fun installedUpdatePackage(platform: String, runningHere: Boolean): InstalledPackage? = runCatching {
    val installed = if (platform == "windows-x64-msi") windowsPackage() else linuxPackage(platform)
    installed?.takeIf { !runningHere || updateLauncher() == it.launcher }
        ?.takeIf { !runningHere || compareUpdateVersions(it.version, AppVersion.value) == 0 }
}.getOrNull()

private interface MsiQuery : StdCallLibrary {
    fun MsiEnumRelatedProductsW(upgrade: WString, reserved: Int, index: Int, product: CharArray): Int
    fun MsiGetProductInfoExW(product: WString, sid: WString?, context: Int, property: WString, result: CharArray, size: IntByReference): Int
}

private const val MSI_UPGRADE = "{3F6C2A7E-8F4B-4D1E-9B2A-52C0D7E1A9B4}"
private fun windowsPackage(): InstalledPackage? = windowsProducts().singleOrNull()?.first

/** Each registered RingMASTER, with the copy of its installer that Windows keeps. */
private fun windowsProducts(): List<Pair<InstalledPackage, Path?>> {
    val msi = Native.load("msi", MsiQuery::class.java)
    return (0 until 32).mapNotNull { i ->
        val product = CharArray(39)
        if (msi.MsiEnumRelatedProductsW(WString(MSI_UPGRADE), 0, i, product) != 0) return@mapNotNull null
        val id = WString(Native.toString(product))
        // MSIINSTALLCONTEXT_USERUNMANAGED; a system-wide installation is outside this updater's scope.
        fun info(name: String): String? {
            val result = CharArray(2048)
            val rc = msi.MsiGetProductInfoExW(id, null, 2, WString(name), result, IntByReference(result.size))
            return if (rc == 0) Native.toString(result).takeIf(String::isNotBlank) else null
        }
        if (info("State") != "5") return@mapNotNull null
        val version = info("VersionString") ?: return@mapNotNull null
        val root = info("InstallLocation")?.let(Path::of)?.takeIf(Path::isAbsolute) ?: return@mapNotNull null
        val launcher = root.resolve("ringmaster.exe").toRealPath()
        InstalledPackage("windows-x64-msi", launcher, version) to info("LocalPackage")?.let(Path::of)
    }
}

private fun commandOutput(vararg command: String): String? {
    val child = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).apply { environment()["LC_ALL"] = "C" }.start()
    if (!child.waitFor(3, TimeUnit.SECONDS)) {
        child.destroyForcibly()
        return null
    }
    return child.inputStream.use { input -> input.readNBytes(8192).decodeToString().trim().takeIf { child.exitValue() == 0 } }
}

private fun linuxPackage(platform: String): InstalledPackage? {
    val launcher = Path.of("/opt/ringmaster/bin/ringmaster").toRealPath()
    if (!Files.isExecutable(launcher)) return null
    val path = launcher.toString()
    val version = when {
        platform.endsWith("-deb") -> {
            if (commandOutput("/usr/bin/dpkg-query", "-S", "--", path)?.substringBefore(':') != "ringmaster") return null
            val query = commandOutput("/usr/bin/dpkg-query", "-W", "-f=${'$'}{db:Status-Status} ${'$'}{Version}", "ringmaster")
            query?.takeIf { it.startsWith("installed ") }?.substringAfter(' ')?.substringBefore('-')
        }
        platform.endsWith("-rpm") -> commandOutput("/usr/bin/rpm", "-qf", "--qf", "%{NAME} %{VERSION}", "--", path)
            ?.takeIf { it.startsWith("ringmaster ") }?.substringAfter(' ')
        platform == "arch-x86_64-pkg" -> {
            if (commandOutput("/usr/bin/pacman", "-Qqo", "--", path) != "ringmaster") return null
            commandOutput("/usr/bin/pacman", "-Q", "ringmaster")?.substringAfter(' ')?.substringBefore('-')
        }
        else -> null
    } ?: return null
    return InstalledPackage(platform, launcher, version)
}

internal fun packageManagerArgs(platform: String, file: Path): List<String> {
    val path = file.toAbsolutePath().toString()
    return when {
        platform.endsWith("-deb") -> listOf("/usr/bin/apt-get", "install", "-y", "--", path)
        platform.endsWith("-rpm") -> listOf("/usr/bin/dnf", "install", "-y", "--", path)
        platform == "arch-x86_64-pkg" -> listOf("/usr/bin/pacman", "-U", "--noconfirm", "--", path)
        else -> error("No Linux package manager for $platform.")
    }
}

internal fun elevatedPackageArgs(platform: String, file: Path, terminal: Boolean): List<String> =
    listOf("/usr/bin/pkexec") + (if (terminal) emptyList() else listOf("--disable-internal-agent")) + packageManagerArgs(platform, file)

internal fun msiArgs(executable: Path, file: Path): List<String> = listOf(
    executable.toString(), "/i", file.toAbsolutePath().toString(), "/qn", "/norestart", "MSIRESTARTMANAGERCONTROL=Disable",
)

internal fun shellQuote(word: String): String =
    if (word.isNotEmpty() && word.all { it.isLetterOrDigit() || it in "/_-.:" }) word else "'" + word.replace("'", "'\"'\"'") + "'"

private fun manualCommand(packageFile: PreparedUpdate) =
    (listOf("sudo") + packageManagerArgs(packageFile.offer.asset.platform, packageFile.file)).joinToString(" ", transform = ::shellQuote)

internal fun resolveInstallerExit(windows: Boolean, code: Int, manual: () -> String): UpdateInstallerResult = when {
    code == 0 -> UpdateInstallerResult.Installed
    windows && code == 3010 -> UpdateInstallerResult.RebootRequired
    windows && code == 1602 -> throw UpdateProblem("Windows Installer cancelled the update.")
    windows && code == 1618 -> throw UpdateProblem("Windows Installer is busy (1618).", "Wait for the other installation to finish, then retry.")
    windows && code == 1603 -> throw UpdateProblem(
        "Windows Installer could not finish (1603).", "Close other RingMASTER windows and any AI app using its bridge, then retry.",
    )
    windows && code == 32 -> throw UpdateProblem(
        "Another process is using the RingMASTER installation.", "Close any AI app using the RingMASTER bridge, then retry.",
    )
    !windows && code == 126 -> throw UpdateProblem("The system authorization was cancelled.", "Retry or run this command.", manual())
    !windows && code == 127 -> throw UpdateProblem("The system could not authorize the installer.", "Run this command in a terminal.", manual())
    else -> throw UpdateProblem("The package manager could not finish (exit $code).", "Retry, or use the download page.")
}

private fun activeWindowsInstallProcess(installed: InstalledPackage): Boolean {
    val self = ProcessHandle.current().pid()
    return ProcessHandle.allProcesses().use { processes ->
        processes.anyMatch { process ->
            if (process.pid() == self) false
            else process.info().command().orElse(null)?.let { executable ->
                runCatching { Path.of(executable).toAbsolutePath().normalize().startsWith(installed.image) }.getOrDefault(false)
            } == true
        }
    }
}

internal fun checkUpdateFilesInUse(installed: InstalledPackage) {
    if (installed.windows && activeWindowsInstallProcess(installed)) resolveInstallerExit(true, 32) { "" }
}

internal fun runUpdateInstaller(installed: InstalledPackage, packageFile: PreparedUpdate, terminal: Boolean): UpdateInstallerResult {
    if (installed.windows) return runWindowsInstaller(installed, packageFile)
    val args = run {
        if (!Files.isExecutable(Path.of("/usr/bin/pkexec"))) {
            throw UpdateProblem("The system authorization tool is unavailable.", "Run this command in a terminal.", manualCommand(packageFile))
        }
        elevatedPackageArgs(installed.platform, packageFile.file, terminal)
    }
    val builder = ProcessBuilder(args)
    if (terminal) builder.inheritIO()
    else builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
    return resolveInstallerExit(false, builder.start().waitFor()) { manualCommand(packageFile) }
}

private fun runWindowsInstaller(installed: InstalledPackage, packageFile: PreparedUpdate): UpdateInstallerResult {
    val system = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "msiexec.exe")
    fun msi(file: Path) = ProcessBuilder(msiArgs(system, file))
        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor()
    val kept = packageFile.record.parent.resolve("previous.msi")
    val result = installOrPutBack(
        keep = {
            val cached = windowsProducts().singleOrNull()?.second ?: throw UpdateProblem("Windows has no saved installer for this version.")
            Files.copy(cached, kept, REPLACE_EXISTING)
            grantOwnerOnly(kept)
        },
        install = { msi(packageFile.file) },
        registered = { windowsProducts().any { it.first == installed } },
        putBack = { msi(kept) },
    )
    return try {
        resolveInstallerExit(true, result.code) { "" }.also { runCatching { Files.deleteIfExists(kept) } }
    } catch (e: UpdateProblem) {
        throw if (result.putBack) UpdateProblem("${e.message} Your previous version was put back.", e.next) else e
    }
}

internal data class WindowsInstall(val code: Int, val putBack: Boolean)

/**
 * An MSI upgrade removes the old version before it installs the new one. Doing both in one transaction does not help a
 * per-user install: rollback returns the files but not Windows' record of the product, which can then be neither
 * updated nor removed. So the old installer is kept, and run again when a failed update has left nothing installed.
 */
internal fun installOrPutBack(keep: () -> Unit, install: () -> Int, registered: () -> Boolean, putBack: () -> Int): WindowsInstall {
    try {
        keep()
    } catch (e: java.io.IOException) {
        throw UpdateProblem("The installed version could not be saved first, so nothing was changed.", (e as? UpdateProblem)?.next
            ?: "Check your disk space, then retry.")
    }
    val code = install()
    if (code == 0 || code == 3010 || registered()) return WindowsInstall(code, putBack = false)
    if (putBack() in setOf(0, 3010) && registered()) return WindowsInstall(code, putBack = true)
    throw UpdateProblem("The update failed ($code) and RingMASTER has to be installed again.", "Use the download page. Your settings are kept.")
}
