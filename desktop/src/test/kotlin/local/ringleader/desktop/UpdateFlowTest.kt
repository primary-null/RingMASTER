package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlinx.coroutines.runBlocking
import local.ringleader.core.*
import kotlin.test.*

class UpdateFlowTest {
    private val asset = UpdateAsset(
        "windows-x64-msi", "https://github.com/ringmaster/2.0/RingMASTER-2.0.msi", "1a".repeat(32), 220_200_960,
    )
    private val offer = OfferedUpdate(UpdateManifest("2.0", Instant.EPOCH, "New release notes.", null, null, listOf(asset)), asset)

    @Test fun aFailedWindowsUpdatePutsThePreviousVersionBack() {
        val ran = mutableListOf<String>()
        fun run(code: Int, afterInstall: Boolean, afterPutBack: Boolean = true, back: Int = 0): WindowsInstall {
            ran.clear()
            return installOrPutBack(
                { ran += "keep" }, { ran += "install"; code }, { if ("back" in ran) afterPutBack else afterInstall }, { ran += "back"; back },
            )
        }
        assertEquals(WindowsInstall(0, false), run(0, afterInstall = false))
        assertEquals(listOf("keep", "install"), ran)
        assertEquals(WindowsInstall(1618, false), run(1618, afterInstall = true), "busy: the old version was never removed")
        assertEquals(listOf("keep", "install"), ran)
        assertEquals(WindowsInstall(1603, true), run(1603, afterInstall = false))
        assertEquals(listOf("keep", "install", "back"), ran)
        assertFailsWith<UpdateProblem> { run(1603, afterInstall = false, back = 1603) }
        assertFailsWith<UpdateProblem> { run(1603, afterInstall = false, afterPutBack = false) }
        ran.clear()
        assertFailsWith<UpdateProblem> {
            installOrPutBack({ throw java.nio.file.NoSuchFileException("gone") }, { ran += "install"; 0 }, { true }, { 0 })
        }
        assertEquals(emptyList(), ran, "nothing is installed without a way back")
    }

    @Test fun commandLineParsingAndExitCodes() = runBlocking {
        assertEquals(UpdateCliMode.Ask, parseUpdateCli(listOf("--update")))
        assertEquals(UpdateCliMode.Yes, parseUpdateCli(listOf("--update", "--yes")))
        assertEquals(UpdateCliMode.Check, parseUpdateCli(listOf("--update", "--check")))
        assertEquals(UpdateCliMode.Help, parseUpdateCli(listOf("--update", "--help")))
        assertNull(parseUpdateCli(listOf("--update", "--check", "--yes")))
        assertNull(parseUpdateCli(listOf("--update", "--extra")))
        val output = mutableListOf<String>()
        suspend fun checkMode(mode: UpdateCliMode, state: UpdateState, answer: String? = null) =
            runUpdateCli(mode, { state }, { output += it }, { answer }) { UpdateCliExit.Success }.code
        assertEquals(3, checkMode(UpdateCliMode.Check, UpdateState.Available(offer)))
        assertTrue(output.any { "220200960 bytes" in it })
        assertContains(output, "New release notes.")
        assertEquals(4, checkMode(UpdateCliMode.Ask, UpdateState.Available(offer), "no"))
        assertEquals(0, checkMode(UpdateCliMode.Ask, UpdateState.Available(offer), "Y"))
        assertEquals(0, checkMode(UpdateCliMode.Yes, UpdateState.Available(offer)))
        assertEquals(0, checkMode(UpdateCliMode.Ask, UpdateState.UpToDate()))
        assertEquals(1, checkMode(UpdateCliMode.Ask, UpdateState.Disabled))
        assertEquals(2, UpdateCliExit.Usage.code)
        assertEquals(5, UpdateCliExit.HandedOff.code)
    }

    @Test fun exactArgumentsKeepThePathOneArgument() {
        val file = Path.of("App cache", "a b's & [file];.zip").toAbsolutePath()
        val path = file.toString()
        val apt = listOf("/usr/bin/apt-get", "install", "-y", "--", path)
        for (p in listOf("debian-13-amd64-deb", "ubuntu-26.04-amd64-deb")) {
            assertEquals(listOf("/usr/bin/pkexec", "--disable-internal-agent") + apt, elevatedPackageArgs(p, file, terminal = false))
            assertEquals(listOf("/usr/bin/pkexec") + apt, elevatedPackageArgs(p, file, terminal = true))
        }
        assertEquals(listOf("/usr/bin/dnf", "install", "-y", "--", path), packageManagerArgs("fedora-45-x86_64-rpm", file))
        assertEquals(listOf("/usr/bin/pacman", "-U", "--noconfirm", "--", path), packageManagerArgs("arch-x86_64-pkg", file))
        val exe = Path.of("Windows", "msiexec.exe")
        assertEquals(listOf(exe.toString(), "/i", path, "/qn", "/norestart", "MSIRESTARTMANAGERCONTROL=Disable"), msiArgs(exe, file))
        assertEquals("'app'" + "\"'\"'" + "s file'", shellQuote("app's file"))
    }

    @Test fun helperFindsTheInstalledAppThroughDoubledWindowsLaunchers() {
        val helper = Path.of("cache", "finisher", "ringmaster.exe")
        val app = Path.of("installed", "ringmaster.exe")
        val shell = Path.of("explorer.exe")
        fun found(vararg above: Path?) = installedUpdateProcesses(above.toList().withIndex().asSequence(), helper, app) { it.value }.map { it.index }
        assertEquals(listOf(1, 2), found(helper, app, app, shell), "Windows: both are two processes")
        assertEquals(listOf(0), found(app, shell), "Linux: one process each")
        assertEquals(emptyList(), found(helper, shell, app), "started by something else")
        assertEquals(emptyList(), found(helper, null, app), "an unreadable parent is not trusted")
        assertEquals(emptyList(), found())
    }

    @Test fun startedLaunchersDoNotInheritTheLauncherMark() {
        fun marked() = ProcessBuilder("app").apply { environment()[LAUNCHER_MARK] = "/opt/ringmaster/bin/ringmaster" }
        assertEquals(marked().environment() - LAUNCHER_MARK, marked().withoutLauncherMark("Linux").environment().toMap())
        assertEquals(marked().environment().toMap(), marked().withoutLauncherMark("Windows 11").environment().toMap())
    }

    @Test fun installerExitsHavePlainRecoveryGuidance() {
        assertEquals(UpdateInstallerResult.Installed, resolveInstallerExit(true, 0) { "" })
        assertEquals(UpdateInstallerResult.RebootRequired, resolveInstallerExit(true, 3010) { "" })
        for ((code, word) in mapOf(1602 to "cancelled", 1618 to "busy", 1603 to "1603", 32 to "process")) {
            assertContains(assertFailsWith<UpdateProblem> { resolveInstallerExit(true, code) { "" } }.message.orEmpty(), word)
        }
        for (code in listOf(126, 127)) {
            assertEquals("sudo command", assertFailsWith<UpdateProblem> { resolveInstallerExit(false, code) { "sudo command" } }.command)
        }
    }

    @Test fun rendersEveryStageOfflineAndOptionallyExportsAllThemes() {
        val out = System.getenv("RINGMASTER_UPDATE_SHOTS")?.let(::File)?.apply { mkdirs() }
        val themes = if (out == null) listOf(ThemeMode.HighContrast)
        else listOf(ThemeMode.Dark, ThemeMode.Light, ThemeMode.PitchBlack, ThemeMode.HighContrast)
        val states = mapOf(
            "preparing" to UpdateInstallState.Preparing,
            "downloading" to UpdateInstallState.Downloading(asset.size / 3, asset.size, 13_000_000, 12),
            "verifying" to UpdateInstallState.Verifying(),
            "ready" to UpdateInstallState.ReadyToRestart,
            "installing" to UpdateInstallState.Installing,
            "restarting" to UpdateInstallState.Restarting,
            "done" to UpdateInstallState.Done("2.0"),
            "reboot-required" to UpdateInstallState.Done("2.0", rebootRequired = true),
            "failed" to UpdateInstallState.Failed(UpdateStep.Install, "Windows Installer is busy.", "Wait for the other install, then retry."),
            "cancelled" to UpdateInstallState.Cancelled,
        )
        try {
            for (theme in themes) for (wide in listOf(false, true)) for ((name, status) in states) {
                val text = if (wide) 1f else 1.5f
                Appearance.preview(theme, textScale = text)
                val scene = ImageComposeScene(if (wide) 620 else 390, if (wide) 460 else 860, Density(1f, text)) {
                    MaterialTheme(colorScheme = ringColors) {
                        Box(Modifier.fillMaxSize().background(Tech.Canvas).verticalScroll(rememberScrollState()).padding(12.dp)) {
                            UpdateProgressView("1.9", offer, status, interruption = listOf("Open consoles will close.")) {
                                if (status == UpdateInstallState.ReadyToRestart) {
                                    MiniAction("Restart and update", primary = true) {}
                                    MiniAction("Later") {}
                                }
                                if (status is UpdateInstallState.Downloading) MiniAction("Cancel download") {}
                                if (status is UpdateInstallState.Failed) MiniAction("Retry") {}
                            }
                        }
                    }
                }
                try {
                    scene.render(0).close()
                    scene.render(160_000_000).use {
                        val png = it.encodeToData()!!.bytes
                        assertTrue(png.size > 4096, "$theme / $name")
                        out?.resolve("${theme.name.lowercase()}-${if (wide) "wide" else "narrow"}-$name.png")?.writeBytes(png)
                    }
                } finally { scene.close() }
            }
        } finally { Appearance.preview(false) }
    }
}
