package local.ringleader.desktop

import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.charset.Charset
import java.nio.file.Path
import kotlinx.coroutines.*
import local.ringleader.core.*

internal const val UPDATE_CLI_HELP = """Usage: ringmaster --update [--check | --yes]
  --check  Check and print release details without downloading.
  --yes    Download and install without asking for confirmation.
  --help   Print this help.
Exit codes: 0 done or up to date, 1 failed, 2 invalid arguments, 3 update available (--check), 4 declined, 5 Windows handoff."""

internal enum class UpdateCliMode { Ask, Check, Yes, Help }
internal enum class UpdateCliExit(val code: Int) { Success(0), Failed(1), Usage(2), Available(3), Declined(4), HandedOff(5) }

internal fun parseUpdateCli(args: List<String>): UpdateCliMode? = when (args) {
    listOf("--help"), listOf("--update", "--help") -> UpdateCliMode.Help
    listOf("--update") -> UpdateCliMode.Ask
    listOf("--update", "--check") -> UpdateCliMode.Check
    listOf("--update", "--yes") -> UpdateCliMode.Yes
    else -> null
}

internal fun updateTerminalCommand(platform: String, launcher: Path?): String = when (platform) {
    "windows-x64-msi" -> {
        val script = launcher?.parent?.resolve("app/resources/ringmaster-update.ps1")?.toString() ?: "ringmaster-update.ps1"
        "powershell -NoProfile -ExecutionPolicy Bypass -File '" + script.replace("'", "''") + "'"
    }
    "arch-x86_64-pkg" -> "ringmaster --update"
    else -> shellQuote(launcher?.toString() ?: "/opt/ringmaster/bin/ringmaster") + " --update"
}

internal suspend fun runUpdateCli(
    mode: UpdateCliMode,
    check: suspend () -> UpdateState,
    line: (String) -> Unit,
    confirm: () -> String?,
    install: suspend (OfferedUpdate) -> UpdateCliExit,
): UpdateCliExit {
    if (mode == UpdateCliMode.Help) {
        line(UPDATE_CLI_HELP)
        return UpdateCliExit.Success
    }
    val state = check()
    if (state is UpdateState.UpToDate) {
        line(state.message)
        return UpdateCliExit.Success
    }
    if (state !is UpdateState.Available) {
        line(updateStateWords(state))
        line(RELEASE_PAGE)
        return UpdateCliExit.Failed
    }
    val offer = state.update
    line("RingMASTER ${offer.manifest.version}")
    line(offer.manifest.notes)
    line("${updateAssetName(offer.asset)} (${offer.asset.size} bytes)")
    if (mode == UpdateCliMode.Check) return UpdateCliExit.Available
    if (mode == UpdateCliMode.Ask) {
        line("Download and install this update? [y/N]")
        if (confirm()?.trim()?.lowercase() !in setOf("y", "yes")) return UpdateCliExit.Declined
    }
    return install(offer)
}

internal fun updateCommandMain(args: List<String>): Int {
    attachUpdateConsole()
    val mode = parseUpdateCli(args)
    if (mode == null) {
        System.err.println(UPDATE_CLI_HELP)
        return UpdateCliExit.Usage.code
    }
    if (mode != UpdateCliMode.Help && updatesDisabled()) {
        println("Updates are disabled by your packager.")
        return UpdateCliExit.Failed.code
    }
    val checker = UpdateChecker(AppVersion.value, UpdatePreferences(AppData.configDir.resolve("updates.properties")))
    return runBlocking {
        runUpdateCli(mode, { checker.check(explicit = true); checker.state.value }, ::println, ::readlnOrNull, ::installFromTerminal).code
    }
}

private suspend fun installFromTerminal(offer: OfferedUpdate): UpdateCliExit = coroutineScope {
    val platform = offer.asset.platform
    val clone = platform == "windows-x64-msi" && windowsConsoleCopy()
    val installed = installedUpdatePackage(platform, runningHere = !clone)
    if (installed == null || compareUpdateVersions(installed.version, AppVersion.value) != 0) {
        println("In-place updates require a supported RingMASTER package. $RELEASE_PAGE")
        return@coroutineScope UpdateCliExit.Failed
    }
    try {
        takeInstallLock().release()
    } catch (e: UpdateProblem) {
        println("${e.message} ${e.next}")
        return@coroutineScope UpdateCliExit.Failed
    }
    val packages = UpdatePackages(AppData.cacheDir, installed.version, platform)
    val installation = UpdateInstallation(packages, installed.version)
    val display = launch {
        installation.state.collect {
            if (it !is UpdateInstallState.Failed && it !is UpdateInstallState.Done) printUpdateProgress(it)
        }
    }
    try {
        val prepared = withContext(Dispatchers.IO) { installation.download(offer) }
        if (prepared == null) {
            printUpdateProgress(installation.state.value)
            return@coroutineScope UpdateCliExit.Failed
        }
        println("\nPackage verified.")
        if (installed.windows && !clone) {
            val start = withContext(Dispatchers.IO) { runCatching { startUpdateHelper(installed, prepared) } }
            if (start.isFailure) {
                println("The update window could not start. $RELEASE_PAGE")
                return@coroutineScope UpdateCliExit.Failed
            }
            println("The update window will finish after this launcher exits.")
            return@coroutineScope UpdateCliExit.HandedOff
        }
        val done = withContext(Dispatchers.IO) { runFinishedUpdate(installed, prepared, installation, terminal = true, reopen = false) }
        printUpdateProgress(installation.state.value)
        if (done) UpdateCliExit.Success else UpdateCliExit.Failed
    } finally {
        display.cancelAndJoin()
    }
}

private fun printUpdateProgress(state: UpdateInstallState) {
    when (state) {
        is UpdateInstallState.Downloading -> {
            val rate = if (state.rate > 0) " · ${updateBytes(state.rate)}/s" else ""
            print("\r${updateBytes(state.bytes)} of ${updateBytes(state.total)}$rate     ")
            System.out.flush()
        }
        is UpdateInstallState.Verifying -> println("\n${updateProgressTitle(state)}.")
        UpdateInstallState.Installing -> println("Installing update.")
        is UpdateInstallState.Failed -> {
            println("\n${state.reason}\n${state.next}")
            state.command?.let(::println)
            println(RELEASE_PAGE)
        }
        is UpdateInstallState.Done -> println(updateProgressTitle(state) + if (state.rebootRequired) ". Restart Windows when convenient." else ".")
        else -> Unit
    }
}

private fun windowsConsoleCopy(): Boolean {
    val launcher = updateLauncher() ?: return false
    val temp = System.getenv("LOCALAPPDATA")?.let { Path.of(it, "Temp") } ?: return false
    val dirname = launcher.parent.fileName.toString()
    return dirname.matches(Regex("RingMASTER-update-cli-[a-f0-9]{32}")) &&
        runCatching { launcher.parent.parent == temp.toRealPath() }.getOrDefault(false)
}

private interface UpdateConsoleApi : StdCallLibrary {
    fun AttachConsole(pid: Int): Boolean
    fun GetConsoleCP(): Int
    fun GetConsoleOutputCP(): Int
}

/** The jpackage GUI launcher does not open standard console streams. Reopen the console after attaching. */
private fun attachUpdateConsole() {
    if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
    runCatching {
        val console = Native.load("kernel32", UpdateConsoleApi::class.java)
        console.AttachConsole(-1)
        if (console.GetConsoleCP() != 0) {
            System.setIn(FileInputStream("CONIN$"))
            // Keep the host console's code page. ASCII confirmation works on every supported code page.
            val page = console.GetConsoleOutputCP()
            val encoding = if (page == 65001) Charsets.UTF_8 else runCatching { Charset.forName("cp$page") }.getOrDefault(Charsets.UTF_8)
            System.setOut(PrintStream(FileOutputStream("CONOUT$"), true, encoding))
            System.setErr(System.out)
        }
    }
}
