package local.ringleader.core.guesthelper

import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import local.ringleader.core.AgentExecStatus
import local.ringleader.core.AmbiguousPowerResultException
import local.ringleader.core.Connection
import local.ringleader.core.Guest
import local.ringleader.core.GuestAgentFailure
import local.ringleader.core.GuestPermissionException
import local.ringleader.core.GuestRefusal
import local.ringleader.core.PveClient
import local.ringleader.core.ProxmoxTransport
import local.ringleader.core.boundGuestPath

/*
 * Installing and removing the Engine through the QEMU guest agent: the bundle goes in as parts (`file-write` takes at most
 * 60 KiB of base64 per call and replaces the file each time), then one `exec` joins them, checks the bundle's hash and
 * runs the installer, whose last lines name the certificate and the token. A Windows guest gets the same steps in PowerShell
 * (GuestHelperWindows.kt). Each request is sent once and never retried;
 * the user confirmed the whole install in one click before the first one.
 */

/** The two guest-agent calls an install needs. The live one talks to Proxmox; tests record. */
interface GuestAgentChannel {
    /** One `agent/file-write` of ready base64 ([base64] decodes to the file's bytes). */
    fun writeFile(connection: Connection, guest: Guest, path: String, base64: String)

    fun run(connection: Connection, guest: Guest, command: List<String>, firstPollSeconds: Int, budgetSeconds: Int): AgentExecStatus
}

class LiveGuestAgentChannel(private val client: PveClient = PveClient()) : GuestAgentChannel {
    private val transport = ProxmoxTransport()

    override fun writeFile(connection: Connection, guest: Guest, path: String, base64: String) {
        val base = boundGuestPath(connection, guest).removeSuffix("/status/current")
        val body = buildJsonObject {
            put("file", path)
            put("content", base64)
            put("encode", 0)
        }.toString().toByteArray(Charsets.UTF_8)
        try {
            transport.direct(connection, "$base/agent/file-write", body)
        } catch (_: GuestPermissionException) {
            throw GuestAgentFailure(GuestRefusal.NoPermission)
        }
    }

    override fun run(connection: Connection, guest: Guest, command: List<String>, firstPollSeconds: Int, budgetSeconds: Int) =
        client.guestAgentRun(connection, guest, command, firstPollSeconds, budgetSeconds)
}

/** Base64 characters per `file-write`: the API's 60 KiB, a multiple of four so every part decodes on its own. */
const val GUEST_AGENT_PART_CHARS = 60 * 1024

const val GUEST_HELPER_DELIVERY_LOST =
    "The guest agent did not confirm one part of the upload, so the install was stopped. " +
        "Cleanup was attempted for this install only; its private directory may remain in /var/tmp."

const val GUEST_HELPER_WINDOWS_DELIVERY_LOST =
    "The guest agent did not confirm one part of the upload, so the install was stopped. " +
        "Cleanup was attempted for this install only; its folder ringmaster-engine-… may remain in C:\\Program Files."

/** Install progress: parts written of all parts, then the installer running. */
data class GuestHelperProgress(val partsSent: Int, val parts: Int, val installing: Boolean = false)

/** What the agent runs for one install: a private folder of [work], the parts put in it, then one command that does the rest. */
private class AgentSteps(
    val work: String,
    val prepare: List<String>,
    val clean: List<String>,
    val part: (Int) -> String,
    val install: (parts: Int) -> List<String>,
    /** Seconds the installer may take. Windows checks a new program first, and a service there starts slowly. */
    val budget: Int,
    val lost: String,
)

class GuestAgentInstaller(private val channel: GuestAgentChannel = LiveGuestAgentChannel(), private val random: SecureRandom = SecureRandom()) {
    private val windows = WindowsAgentScripts()

    /**
     * Sends [bundle] and runs its installer. Returns what the installer printed; throws [GuestAgentFailure] when the agent
     * refuses (no permission, not answering) and [IllegalStateException] with a sentence for anything else.
     * [os] is what the guest runs; a bundle for anything else is refused before the first request.
     */
    fun install(
        connection: Connection, guest: Guest, bundle: GuestHelperBundle, os: GuestHelperOs = GuestHelperOs.Linux,
        progress: (GuestHelperProgress) -> Unit = {},
    ): GuestHelperInstalled {
        check(bundle.os == os) { "This Engine is for ${bundle.os.label}, and the guest runs ${os.label}. Nothing was sent." }
        val base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(bundle.file))
        val parts = base64.chunked(GUEST_AGENT_PART_CHARS)
        val run = ByteArray(18).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val steps = if (os == GuestHelperOs.Windows) windowsSteps(run, bundle) else linuxSteps(run, bundle)
        // Creating it is atomic and refuses any pre-existing path, including a link. Nothing is uploaded until it succeeds.
        val prepare = channel.run(connection, guest, steps.prepare, 1, if (os == GuestHelperOs.Windows) 60 else 15)
        check(prepare.exited && prepare.exitCode == 0) {
            val why = if (os == GuestHelperOs.Windows) " Its last line: " + lastLine(prepare.out + "\n" + prepare.err) else ""
            "The Engine's private staging directory could not be created.$why"
        }
        try {
            progress(GuestHelperProgress(0, parts.size))
            parts.forEachIndexed { index, part ->
                try {
                    channel.writeFile(connection, guest, steps.part(index), part)
                } catch (_: AmbiguousPowerResultException) {
                    throw IllegalStateException(steps.lost)
                }
                progress(GuestHelperProgress(index + 1, parts.size))
            }
            progress(GuestHelperProgress(parts.size, parts.size, installing = true))
        } catch (failure: RuntimeException) {
            try {
                channel.run(connection, guest, steps.clean, 1, 15)
            } catch (cleanup: RuntimeException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
        // If exec delivery is ambiguous the process may still be using this directory; the script itself removes it at its end.
        val status = channel.run(connection, guest, steps.install(parts.size), 2, steps.budget)
        val output = status.out + "\n" + status.err
        if (!status.exited || status.exitCode != 0 || status.truncated) {
            throw IllegalStateException("The installer did not finish. Its last line: " + lastLine(output))
        }
        return parseInstallerOutput(output)
            ?: throw IllegalStateException("The installer did not finish. Its last line: " + lastLine(output))
    }

    private fun linuxSteps(run: String, bundle: GuestHelperBundle): AgentSteps {
        val work = "/var/tmp/ringmaster-engine-$run"
        fun shell(script: String) = listOf("sh", "-c", script)
        val script = listOf(
            "set -e",
            "umask 077",
            "work='$work'",
            "trap 'rm -rf -- \"\$work\"' EXIT",
            "cat \"\$work\"/part-* > \"\$work/bundle.tgz\"",
            "rm -f -- \"\$work\"/part-*",
            stagedInstallScript(bundle.sha256, " --yes"),
        ).joinToString("\n")
        return AgentSteps(work, shell("umask 077; mkdir -m 700 -- '$work'"), shell("rm -rf -- '$work'"),
            { "$work/part-" + "%08d".format(it) }, { shell(script) }, budget = 120, lost = GUEST_HELPER_DELIVERY_LOST)
    }

    private fun windowsSteps(run: String, bundle: GuestHelperBundle): AgentSteps {
        val work = windows.work(run)
        return AgentSteps(work, windows.prepare(work), windows.clean(work), { windows.part(work, it) },
            { windows.install(work, bundle, it) }, budget = 240, lost = GUEST_HELPER_WINDOWS_DELIVERY_LOST)
    }

    /** Runs the uninstaller in the guest. Throws with the uninstaller's last line when it did not remove everything. */
    fun remove(connection: Connection, guest: Guest, os: GuestHelperOs = GuestHelperOs.Linux) {
        val command = if (os == GuestHelperOs.Windows) windows.remove() else listOf("sh", "-c", "$GUEST_HELPER_UNINSTALL --yes")
        val status = channel.run(connection, guest, command, 1, if (os == GuestHelperOs.Windows) 120 else 60)
        val output = status.out + "\n" + status.err
        if (status.exitCode != 0 || GUEST_HELPER_REMOVED !in output) {
            throw IllegalStateException("The Engine was not removed. The uninstaller's last line: " + lastLine(output))
        }
    }

    private fun lastLine(output: String) = output.lineSequence().map { it.trim() }
        .lastOrNull { line -> line.isNotEmpty() && hidden.none { line.startsWith(it) } && !pairingToken.containsMatchIn(line) }
        ?.take(200) ?: "(none)"

    private companion object {
        /** The line with the token, and what Windows PowerShell writes about itself among the errors. */
        val hidden = listOf("RINGMASTER-ENGINE-PAIRING ", "#< CLIXML", "<Objs ")
        val pairingToken = Regex("""(?i)\btoken\s*=|\b[A-Z0-9]{5}(?:-[A-Z0-9]{5}){4}\b""")
    }
}
