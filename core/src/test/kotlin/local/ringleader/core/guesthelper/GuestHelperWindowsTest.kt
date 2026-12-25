package local.ringleader.core.guesthelper

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import local.ringleader.core.AgentExecStatus
import local.ringleader.core.AmbiguousPowerResultException
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestAgentAvailability
import local.ringleader.core.GuestRefusal
import local.ringleader.core.WorkspaceState
import local.ringleader.core.parseHardware

/** The Engine for Windows guests: its bundle, the install through the guest agent and the commands to paste. */
class GuestHelperWindowsTest {
    private val dir: Path = Files.createTempDirectory("ring-engine-windows")
    private val connection = Connection("https://192.0.2.1:8006", "fixture@pam!fixture", "fixture-secret", "")
    private val vm = Guest(connection.address, 990, "lab-win", "node-a", "VM", "running")
    private val fingerprint = "ab".repeat(32)
    private val pairingLine = "RINGMASTER-ENGINE-PAIRING version=0.3.0 port=8696 sha256=$fingerprint token=AAAAA-BBBBB-CCCCC-DDDDD-EEEEE"
    private val windowsName = "ringmaster-engine-0.3.0-windows-x86_64.zip"
    private val linuxName = "ringmaster-engine-0.3.0-linux-x86_64.tar.gz"

    @AfterTest fun clean() { dir.toFile().deleteRecursively() }

    private fun file(name: String, bytes: ByteArray = ByteArray(150_000) { (it * 7 % 251).toByte() }): Path = Files.write(dir.resolve(name), bytes)
    private fun bundle(name: String = windowsName) = chosenGuestHelperBundle(file(name)).getOrThrow()
    private fun sums(name: String, vararg files: Path) =
        Files.writeString(dir.resolve(name), files.joinToString("") { "${sha256Of(it)}  ${it.fileName}\n" })

    // Bundles.

    @Test fun eachSystemHasItsOwnBundleAndList() {
        val linux = file(linuxName, byteArrayOf(1))
        val windows = file(windowsName, byteArrayOf(2))
        sums("ringmaster-engine-0.3.0-SHA256SUMS", linux)
        sums("ringmaster-engine-0.3.0-windows-SHA256SUMS", windows)
        val found = packagedGuestHelperBundles(dir)
        assertEquals(listOf(GuestHelperOs.Linux to "x86_64", GuestHelperOs.Windows to "x86_64"), found.map { it.os to it.arch })
        assertEquals(found[0], bundleFor(found, "x86_64"))
        assertEquals(found[1], bundleFor(found, "x86_64", GuestHelperOs.Windows))
        assertEquals(found[1], bundleFor(found, null, GuestHelperOs.Windows))
        assertNull(bundleFor(found, "aarch64", GuestHelperOs.Windows))
        for (machine in listOf(null, "", "x86_64", "aarch64")) {
            assertNull(bundleFor(found.take(1), machine, GuestHelperOs.Windows), "never the Linux one for Windows")
            assertNull(bundleFor(found.drop(1), machine, GuestHelperOs.Linux), "never the Windows one for Linux")
        }
    }

    @Test fun aNameWithTwoHashesIsLeftOut() {
        val windows = file(windowsName, byteArrayOf(2))
        sums("a-SHA256SUMS", windows)
        Files.writeString(dir.resolve("b-SHA256SUMS"), "${"0".repeat(64)}  $windowsName\n")
        assertEquals(emptyList(), packagedGuestHelperBundles(dir))
        sums("b-SHA256SUMS", windows)
        assertEquals(1, packagedGuestHelperBundles(dir).size, "the same hash twice is no doubt")
    }

    @Test fun onlyTheTwoKindsOfNameAreBundles() {
        assertEquals(GuestHelperOs.Windows, bundle().os)
        for (name in listOf("ringmaster-engine-0.3.0-windows-x86_64.tar.gz", "ringmaster-engine-0.3.0-linux-x86_64.zip",
            "ringmaster-engine-0.3.0-windows-aarch64.zip", "ringmaster-engine-0.3.0-windows-x86_64.zip.exe")) {
            val refused = chosenGuestHelperBundle(file(name, byteArrayOf(1))).exceptionOrNull()
            assertEquals(GUEST_HELPER_BUNDLE_NAMES, refused?.message, name)
        }
    }

    // What a guest runs, and the ways in.

    private fun hardware(ostype: String, agent: String = "1") = parseHardware("""{"data":{"agent":"$agent","ostype":"$ostype","meta":"ctime=1"}}""")

    @Test fun theVmsConfigurationSaysWhatItRuns() {
        for (type in listOf("win11", "win10", "Win10", "w2k8")) assertEquals(GuestHelperOs.Windows, guestHelperOs(hardware(type)), type)
        for (type in listOf("l26", "other", "solaris")) assertEquals(GuestHelperOs.Linux, guestHelperOs(hardware(type)), type)
        assertEquals(GuestHelperOs.Linux, guestHelperOs(null))
    }

    @Test fun aWindowsGuestTakesTheEngineButStillNoRadioScan() {
        val access = GuestAgentAvailability({ WorkspaceState(connected = true) }, { 0L })
        assertEquals(GuestRefusal.WindowsGuest, access.refusal(vm, hardware("win11")))
        assertNull(access.engineRefusal(vm, hardware("win11")))
        assertEquals(GuestRefusal.AgentOff, access.engineRefusal(vm, hardware("win11", agent = "0")))
        assertEquals(GuestRefusal.AgentOff, access.engineRefusal(vm, hardware("l26", agent = "0")))
        assertEquals(GuestRefusal.NotRunning, access.engineRefusal(vm.copy(status = "stopped"), hardware("win11")))
        assertEquals(GuestRefusal.PdmSession, guestHelperAgentRefusal(vm, directPve = false, hardware("win11")))
        assertEquals(GuestRefusal.ConfigLoading, access.engineRefusal(vm, null))
    }

    @Test fun aBundleForAnotherSystemOpensNoWay() {
        val windows = GuestHelperBundle("x86_64", "0.3.0", dir, "0".repeat(64), packaged = true, os = GuestHelperOs.Windows)
        val linux = windows.copy(os = GuestHelperOs.Linux)
        assertEquals(listOf(GuestHelperWay.GuestAgent, GuestHelperWay.OneTimeLink, GuestHelperWay.ReleaseCommand),
            guestHelperWays(vm, null, windows, GuestHelperOs.Windows))
        assertEquals(emptyList(), guestHelperWays(vm, null, linux, GuestHelperOs.Windows))
        assertEquals(emptyList(), guestHelperWays(vm, null, windows))
        val node = GuestHelperPlace.Node("node-a", remote = connection.address)
        val all = listOf(GuestHelperWay.Console, GuestHelperWay.SshCopy, GuestHelperWay.OneTimeLink, GuestHelperWay.ReleaseCommand)
        assertEquals(all, guestHelperWays(node, linux))
        assertEquals(all.dropLast(1), guestHelperWays(node, linux.copy(packaged = false)))
        assertEquals(emptyList(), guestHelperWays(node, windows))
        assertEquals(emptyList(), guestHelperWays(node, null))
        assertFailsWith<IllegalArgumentException> { wslCommand(bundle()) }
        assertFailsWith<IllegalArgumentException> { sshInstallCommand(bundle(), "192.0.2.5") }
    }

    // Through the guest agent.

    private class Agent(val ran: AgentExecStatus = OK, val prepared: AgentExecStatus = OK, val lostAt: Int = -1) : GuestAgentChannel {
        val files = mutableListOf<Pair<String, String>>()
        val commands = mutableListOf<List<String>>()
        override fun writeFile(connection: Connection, guest: Guest, path: String, base64: String) {
            if (files.size == lostAt) throw AmbiguousPowerResultException()
            files += path to base64
        }
        override fun run(connection: Connection, guest: Guest, command: List<String>, firstPollSeconds: Int, budgetSeconds: Int): AgentExecStatus {
            commands += command
            return if (commands.size == 1) prepared else ran
        }
        fun script(at: Int) = Base64.getDecoder().decode(commands[at].last()).toString(Charsets.UTF_16LE)
        private companion object { val OK = AgentExecStatus(true, 0, "", "", false) }
    }

    private fun install(agent: Agent, bundle: GuestHelperBundle = bundle(), os: GuestHelperOs = GuestHelperOs.Windows) =
        GuestAgentInstaller(agent).install(connection, vm, bundle, os)

    @Test fun theBundleIsStagedCheckedInstalledAndRemovedInThreeSteps() {
        val agent = Agent(AgentExecStatus(true, 0, "plan\r\n$pairingLine\r\nRINGMASTER-ENGINE-ADDRESSES 192.0.2.7 fd00::5\r\n", "", false))
        val bundle = bundle()
        val done = install(agent, bundle)
        assertEquals(listOf("192.0.2.7", "fd00::5"), done.addresses)
        assertEquals("AAAAA-BBBBB-CCCCC-DDDDD-EEEEE", done.token?.concatToString())
        assertEquals(2, agent.commands.size, "make the folder, install")
        val work = agent.files.first().first.substringBeforeLast('\\')
        assertTrue(Regex("""C:\\Program Files\\ringmaster-engine-[0-9a-f]{36}""").matches(work), work)
        assertEquals((0..3).map { "$work\\part-0000000$it" }, agent.files.map { it.first })
        assertContentEquals(Files.readAllBytes(bundle.file), agent.files.flatMap { Base64.getDecoder().decode(it.second).toList() }.toByteArray())

        assertTrue("New-Item -ItemType Directory -Path '$work'" in agent.script(0))
        assertFalse("-Force" in agent.script(0), "a folder that exists is refused")
        val script = agent.script(1)
        val order = listOf("part-", "Get-FileHash", bundle.sha256, "throw", "ExtractToDirectory", "install.ps1') -Yes",
            "RINGMASTER-ENGINE-ADDRESSES", "finally{Remove-Item")
        assertEquals(order.map { script.indexOf(it) }.sorted(), order.map { script.indexOf(it) }, script)
        assertTrue(order.all { it in script }, script)
        assertTrue("\$i -lt 4;" in script)
        assertTrue("\\bundle\\ringmaster-engine-0.3.0-windows-x86_64\\install.ps1" in script)
    }

    @Test fun everyCommandNamesTheSystemsOwnPowerShellAndStaysShort() {
        val agent = Agent(AgentExecStatus(true, 0, pairingLine, "", false))
        install(agent)
        agent.commands += WindowsAgentScripts().remove()
        val start = listOf("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass")
        assertTrue(agent.commands.all { it.take(5) == start })
        assertTrue(agent.commands.all { c -> c.sumOf { it.length + 3 } <= 8000 })
        assertTrue(agent.commands.take(2).all { it.dropLast(1).last() == "-EncodedCommand" })
    }

    @Test fun aBundleForAnotherSystemIsNotSent() {
        for ((name, os) in listOf(linuxName to GuestHelperOs.Windows, windowsName to GuestHelperOs.Linux)) {
            val agent = Agent()
            val said = assertFailsWith<IllegalStateException> { install(agent, bundle(name), os) }.message!!
            assertTrue(said.endsWith("Nothing was sent."), said)
            assertTrue(agent.commands.isEmpty() && agent.files.isEmpty())
        }
    }

    @Test fun aLostPartStopsAndCleansOnlyItsOwnFolder() {
        val agent = Agent(lostAt = 1)
        assertEquals(GUEST_HELPER_WINDOWS_DELIVERY_LOST, assertFailsWith<IllegalStateException> { install(agent) }.message)
        assertEquals(1, agent.files.size, "not sent again")
        assertEquals(2, agent.commands.size, "no installer ran")
        val work = agent.files.single().first.substringBeforeLast('\\')
        assertTrue("Remove-Item -LiteralPath '$work' -Recurse" in agent.script(1), agent.script(1))
        assertFalse("install.ps1" in agent.script(1))
    }

    @Test fun aRefusedFolderSendsNothingAndSaysWhy() {
        val why = "RingMASTER Engine was not installed: it needs Windows 10 version 1809, Windows Server 2019 or later."
        val agent = Agent(prepared = AgentExecStatus(true, 1, "", "#< CLIXML\r\n$why\r\n<Objs Version=\"1.1.0.1\"></Objs>", false))
        val said = assertFailsWith<IllegalStateException> { install(agent) }.message!!
        assertTrue(said.endsWith(why), said)
        assertEquals(1, agent.commands.size)
        assertTrue(agent.files.isEmpty())
    }

    @Test fun anInstallThatStoppedNeverShowsTheToken() {
        for (status in listOf(AgentExecStatus(true, 1, "a line\n  AAAAA-BBBBB-CCCCC-DDDDD-EEEEE\n$pairingLine\n", "", false),
            AgentExecStatus(true, 0, "a line\n$pairingLine\n", "", true), AgentExecStatus(true, 1, "a line\n", "TOKEN=AAAAABBBBB\n", false))) {
            val said = assertFailsWith<IllegalStateException> { install(Agent(status)) }.message!!
            assertEquals("The installer did not finish. Its last line: a line", said)
        }
    }

    @Test fun removalRunsTheInstalledUninstaller() {
        val good = Agent(prepared = AgentExecStatus(true, 0, "RingMASTER Engine was removed.\r\n$GUEST_HELPER_REMOVED\r\n", "", false))
        GuestAgentInstaller(good).remove(connection, vm, GuestHelperOs.Windows)
        assertEquals(listOf("-File", "C:\\Program Files\\RingMASTER Engine\\uninstall.ps1", "-Yes"), good.commands.single().takeLast(3))
        val bad = Agent(prepared = AgentExecStatus(true, 1, "", "RingMASTER Engine was not removed: a reason.\r\n", false))
        val said = assertFailsWith<IllegalStateException> { GuestAgentInstaller(bad).remove(connection, vm, GuestHelperOs.Windows) }.message!!
        assertTrue(said.endsWith("RingMASTER Engine was not removed: a reason."), said)
    }

    // Commands to paste.

    @Test fun thePastedCommandsCheckBeforeTheyTakeAnythingOut() {
        val bundle = bundle().copy(packaged = true)
        val link = linkCommand("http://192.0.2.9:41234/abc/$windowsName", bundle)
        val release = releaseCommand("0.42.0", bundle)
        for (command in listOf(link, release)) {
            assertFalse('\n' in command)
            val order = listOf("IsInRole", "New-Item", "curl.exe", "Get-FileHash", "ExtractToDirectory", "install.ps1", "finally{Remove-Item")
            assertEquals(order.map { command.indexOf(it) }.sorted(), order.map { command.indexOf(it) }, command)
            assertTrue(order.all { it in command } && bundle.sha256 in command)
            assertFalse("-Yes" in command, "the installer asks the person")
        }
        assertTrue("'https://github.com/primary-null/RingMASTER/releases/download/v0.42.0/$windowsName'" in release)
        assertTrue("-fsSL --proto '=https' --proto-redir '=https'" in release)
        assertTrue(" -q -fsS -o " in link, "a one-time link never sends the guest elsewhere")
        assertTrue(linkCommand("http://192.0.2.9/x", bundle(linuxName)).startsWith("( set -e; "))
    }

    @Test fun aQuoteInPowerShellStaysOneText() {
        assertEquals("'it''s'", quotePowerShell("it's"))
        assertEquals("'a\u2019\u2019; b'", quotePowerShell("a\u2019; b"), "PowerShell takes a curly quote for a quote")
        assertFailsWith<IllegalArgumentException> { quotePowerShell("a\nb") }
    }

    @Test fun theSshLineCopiesChecksAndCarriesNoQuoteToTheOtherSide() {
        val bundle = bundle(linuxName)
        val line = sshInstallCommand(bundle, "192.0.2.5", windows = false)
        assertTrue(line.startsWith("scp '${bundle.file.toAbsolutePath()}' 'root@192.0.2.5:ringmaster-engine-"), line)
        val remote = line.substringAfter("ssh -t root@192.0.2.5 '").removeSuffix("'")
        assertFalse(remote.any { it == '\'' || it == '"' }, remote)
        val script = Base64.getDecoder().decode(remote.substringAfter("echo ").substringBefore('|')).toString(Charsets.UTF_8)
        assertTrue(script.indexOf("mktemp -d") < script.indexOf("sha256sum -c -") && script.indexOf("sha256sum -c -") < script.indexOf("install.sh"), script)
        assertTrue(bundle.sha256 in script && "--yes" !in script)
        assertTrue("; rm -f -- \"$1\"' EXIT" in script, "the copy is removed however it ends")
        for (text in listOf(line, remote, script)) assertTrue(parses(text), text)
        assertTrue("sudo sh" in sshInstallCommand(bundle, "192.0.2.5", "admin", windows = false))
        assertTrue("'root@[fd00::5]:" in sshInstallCommand(bundle, "fd00::5", windows = true))
        val hostile = listOf("-oProxyCommand=x", "a b", "x;y", "x'y").map { it to "root" } + listOf("-l", "a b", "x';y", "").map { "192.0.2.5" to it }
        for ((host, user) in hostile) {
            assertFailsWith<IllegalArgumentException>("$user@$host") { sshInstallCommand(bundle, host, user) }
        }
    }

    /** Lets the system's own shell read [text] without running any of it. Windows has none. */
    private fun parses(text: String): Boolean {
        if (System.getProperty("os.name").startsWith("Windows")) return true
        val shell = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        shell.outputStream.use { it.write(text.toByteArray()) }
        return shell.waitFor() == 0
    }

    // Wording.

    @Test fun thePlansSayWhatIsPutWhere() {
        assertEquals(GUEST_HELPER_PLAN, guestHelperPlan(GuestHelperOs.Linux))
        val windows = guestHelperPlan(GuestHelperOs.Windows).joinToString(" ")
        for (part in listOf("C:\\Program Files\\RingMASTER Engine\\", "not an administrator", "Windows Firewall", "8696")) {
            assertTrue(part in windows, part)
        }
        val about = GUEST_HELPER_ABOUT.joinToString(" ")
        for (part in listOf("hardware and performance numbers", "in memory only, for up to 24 hours", "no shell", "without root")) {
            assertTrue(part in about, part)
        }
        val run = "powershell -NoProfile -ExecutionPolicy Bypass -File \"\$env:ProgramFiles\\RingMASTER Engine\\"
        assertEquals(run + "uninstall.ps1\"", guestHelperUninstall(GuestHelperOs.Windows))
        assertEquals(run + "install.ps1\" -NewToken", guestHelperNewToken(GuestHelperOs.Windows))
    }
}
