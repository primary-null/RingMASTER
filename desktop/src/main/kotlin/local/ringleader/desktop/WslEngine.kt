package local.ringleader.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.BtSource
import local.ringleader.core.GUEST_RADIO_NONE
import local.ringleader.core.GUEST_RADIO_TRUNCATED
import local.ringleader.core.GuestRadio
import local.ringleader.core.GuestRadioKind
import local.ringleader.core.GuestRadioProbe
import local.ringleader.core.RadioBlock
import local.ringleader.core.guesthelper.ConfirmedPin
import local.ringleader.core.guesthelper.GUEST_HELPER_NAME
import local.ringleader.core.guesthelper.GUEST_HELPER_PORT
import local.ringleader.core.guesthelper.GuestHelperBundle
import local.ringleader.core.guesthelper.GuestHelperCertificate
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperIdentity
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperRun
import local.ringleader.core.guesthelper.wslCommand
import local.ringleader.core.parseGuestRadioProbe
import local.ringleader.core.readableError

/*
 * Local WSL 2 Engine support on Windows desktop: bounded read-only distribution discovery (`wsl.exe --list --verbose`),
 * manual pairing at fixed 127.0.0.1 with a configurable port, and WSL radio inventory formatting with no VM assumptions.
 */

internal const val WSL_ENGINE_HOST = "127.0.0.1"
internal const val WSL_MAX_OUTPUT_BYTES = 64 * 1024
private const val WSL_DETECT_TIMEOUT_SECONDS = 3L

internal const val WSL_NO_RADIOS =
    "This WSL distribution sees no Bluetooth controller and no Wi-Fi interface. " +
        "Windows keeps its own radios unless a USB adapter is attached to WSL."

/** Measured with WSL 2.7: a distribution with a running systemd service still stopped within 20 seconds. */
internal const val WSL_KEEP_OPEN =
    "Windows stops a distribution seconds after its last terminal closes, and the Engine stops with it. Keep one open while you use it."

internal fun isWindowsDesktop(host: AppHost, osName: String = System.getProperty("os.name").orEmpty()): Boolean =
    !host.web && osName.startsWith("Windows", ignoreCase = true)

internal fun defaultWslDiscovery(host: AppHost, osName: String = System.getProperty("os.name").orEmpty()): WslDiscovery? =
    if (isWindowsDesktop(host, osName)) WindowsWslDiscovery else null

internal fun wslHostArch(osArch: String = System.getProperty("os.arch").orEmpty()): String? = when (osArch.trim().lowercase()) {
    "amd64", "x86_64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    else -> null
}

/** Manual installer command for WSL: always configures `listen=loopback` in `/etc/ringmaster-engine/engine.conf`. */
internal fun wslInstallCommand(portText: String, bundle: GuestHelperBundle? = null): String {
    val customPort = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 && it != GUEST_HELPER_PORT }
    if (bundle != null) return wslCommand(bundle, customPort ?: GUEST_HELPER_PORT)
    return if (customPort == null) "sh install.sh --listen loopback" else "sh install.sh --listen loopback --port $customPort"
}

/** Opens a root shell in [distribution] without a password, or null for a name that cannot be quoted safely for every Windows shell. */
internal fun wslRootShellCommand(distribution: String): String? =
    distribution.trim().takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._ -]*")) }?.let { "wsl -d \"$it\" -u root" }

/** One registered WSL distribution from `wsl.exe --list --verbose`. Read-only host metadata; never starts WSL. */
internal data class WslDistro(
    val name: String,
    val state: String,
    val version: Int,
    val isDefault: Boolean = false,
) {
    val isWsl2: Boolean get() = version == 2
    val isRunning: Boolean get() = state.equals("Running", ignoreCase = true)
    val isStopped: Boolean get() = state.equals("Stopped", ignoreCase = true)
    val choiceLabel: String get() = buildString {
        append(name)
        append(" · ")
        append(state)
        if (isDefault) append(" · default")
    }
}

internal sealed interface WslDetection {
    data class Ready(val distros: List<WslDistro>) : WslDetection {
        val wsl2: List<WslDistro> get() = distros.filter { it.isWsl2 }
    }
    data class Unavailable(val reason: String) : WslDetection
}

internal fun interface WslDiscovery {
    fun detect(): WslDetection
}

internal object WindowsWslDiscovery : WslDiscovery {
    private fun wslExecutable(): String = (System.getenv("SystemRoot") ?: System.getenv("WINDIR"))
        ?.let { File(it, "System32\\wsl.exe") }?.takeIf { it.isFile }?.path ?: "wsl.exe"

    override fun detect(): WslDetection {
        val process = try {
            ProcessBuilder(wslExecutable(), "--list", "--verbose")
                .redirectInput(File("NUL"))
                .redirectErrorStream(true)
                .apply { environment()["WSL_UTF8"] = "1" }
                .start()
        } catch (_: IOException) {
            return WslDetection.Unavailable("WSL was not found on this computer. Enter a WSL 2 distribution name if WSL is installed.")
        } catch (_: SecurityException) {
            return WslDetection.Unavailable("WSL distributions could not be read. Enter a WSL 2 distribution name by hand.")
        }
        val output = AtomicReference(ByteArray(0))
        val reader = Thread({
            try {
                output.set(process.inputStream.use { it.readNBytes(WSL_MAX_OUTPUT_BYTES + 1) })
            } catch (_: IOException) {
            }
        }, "wsl-list-reader").apply { isDaemon = true; start() }
        fun killTree() {
            process.descendants().forEach { child -> runCatching { child.destroyForcibly() } }
            if (process.isAlive) process.destroyForcibly()
        }
        return try {
            if (!process.waitFor(WSL_DETECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                killTree()
                reader.join(500)
                WslDetection.Unavailable("Reading WSL distributions timed out. Enter a WSL 2 distribution name by hand.")
            } else {
                reader.join(1_000)
                parseWslListVerbose(output.get(), process.exitValue())
            }
        } catch (_: InterruptedException) {
            killTree()
            Thread.currentThread().interrupt()
            WslDetection.Unavailable("Reading WSL distributions was interrupted. Enter a WSL 2 distribution name by hand.")
        } finally {
            killTree()
        }
    }
}

private val wslColumnRow = Regex("""^\s*(\*?)\s*(.+?)\s{2,}(\S.*?)\s+(\d+)\s*$""")
private val wslCompactRow = Regex("""^\s*(\*?)\s*(\S+)\s+(\S+)\s+(\d+)\s*$""")

internal fun decodeWslText(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val raw = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
            String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
            String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
            String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        looksLikeUtf16Le(bytes) -> String(bytes, Charsets.UTF_16LE)
        else -> String(bytes, Charsets.UTF_8)
    }
    return raw.replace("\u0000", "").replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
}

private fun looksLikeUtf16Le(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    val sample = minOf(bytes.size, 64)
    val oddNulls = (1 until sample step 2).count { bytes[it] == 0.toByte() }
    return oddNulls >= sample / 4
}

internal fun parseWslListVerbose(bytes: ByteArray, exitCode: Int = 0): WslDetection {
    if (bytes.size > WSL_MAX_OUTPUT_BYTES) {
        return WslDetection.Unavailable("WSL returned too much output. Enter a WSL 2 distribution name by hand.")
    }
    val text = decodeWslText(bytes)
    val distros = text.lineSequence().mapNotNull { line ->
        val trimmed = line.trimEnd()
        if (trimmed.isBlank()) return@mapNotNull null
        val match = wslColumnRow.matchEntire(trimmed) ?: wslCompactRow.matchEntire(trimmed) ?: return@mapNotNull null
        val isDefault = match.groupValues[1] == "*"
        val name = match.groupValues[2].trim()
        val state = match.groupValues[3].trim()
        val version = match.groupValues[4].toIntOrNull() ?: return@mapNotNull null
        if (name.isBlank() || name.length > 255 || name.any(Char::isISOControl)) return@mapNotNull null
        if (name.equals("docker-desktop-data", ignoreCase = true)) return@mapNotNull null
        WslDistro(name, state, version, isDefault)
    }.sortedWith(
        compareByDescending<WslDistro> { it.isWsl2 }
            .thenBy { it.name.startsWith("docker-desktop", ignoreCase = true) }
            .thenByDescending { it.isDefault }
            .thenByDescending { it.isRunning }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    ).toList()
    if (distros.isNotEmpty()) return WslDetection.Ready(distros)
    val lower = text.lowercase()
    if ("no installed distributions" in lower || "wsl --install" in lower || "wsl.exe --install" in lower) {
        return WslDetection.Ready(emptyList())
    }
    if (exitCode != 0) {
        return WslDetection.Unavailable("WSL distributions could not be listed. Enter a WSL 2 distribution name by hand.")
    }
    return WslDetection.Ready(emptyList())
}

/** Actionable WSL-specific sentence for pairing, status check, and radio inventory failures. */
internal fun wslFailureSentence(error: Exception, distribution: String, detected: WslDistro?, port: Int): String {
    val label = distribution.ifBlank { "the WSL distribution" }
    return when (error) {
        is GuestHelperException -> when (error.failure) {
            GuestHelperFailure.NotTls -> if (detected?.isStopped == true) {
                "No Engine TLS certificate answered on $WSL_ENGINE_HOST:$port, and WSL reports $label is stopped. " +
                    "Start $label and run ringmaster-engine with listen=loopback."
            } else {
                "No Engine TLS certificate answered on $WSL_ENGINE_HOST:$port. Check that $label is running, " +
                    "ringmaster-engine is listening with listen=loopback, and no plain-HTTP program holds port $port."
            }
            GuestHelperFailure.Unreachable -> if (detected?.isStopped == true) {
                "Nothing answered on $WSL_ENGINE_HOST:$port because $label is stopped. " +
                    "Start $label and check that ringmaster-engine is running."
            } else {
                "Nothing answered on $WSL_ENGINE_HOST:$port. Check that $label is running and " +
                    "ringmaster-engine is started on port $port with listen=loopback."
            }
            GuestHelperFailure.NotAnEngine ->
                "Port $port on $WSL_ENGINE_HOST is occupied by another service that is not a $GUEST_HELPER_NAME. " +
                    "Choose the Engine's port or stop the other program."
            GuestHelperFailure.CertificateChanged ->
                "The certificate on $WSL_ENGINE_HOST:$port does not match the paired $GUEST_HELPER_NAME. " +
                    "If the Engine was reinstalled or another service is on port $port, re-pair to confirm its certificate."
            GuestHelperFailure.TooSlow ->
                "$WSL_ENGINE_HOST:$port timed out. Check that $label is running and /etc/ringmaster-engine/engine.conf has listen=loopback."
            else -> error.message ?: "The $GUEST_HELPER_NAME did not answer as expected."
        }
        is IOException -> readableError(error)
        else -> error.message ?: "The WSL Engine step failed."
    }
}

private fun wslBlocked(block: RadioBlock): Boolean? = when (block) {
    RadioBlock.None -> false
    RadioBlock.Unknown -> null
    RadioBlock.Software, RadioBlock.Hardware, RadioBlock.Both -> true
}

private fun wslRadioLabel(radio: GuestRadio): String =
    if (radio.name.isBlank() || radio.name == radio.id) radio.id else "${radio.id} · ${radio.name}"

internal fun wslRadioNow(radio: GuestRadio): Pair<RadioState, String> {
    val kind = if (radio.kind == GuestRadioKind.Bluetooth) RadioKind.Bluetooth else RadioKind.WiFi
    return radioOnNow(kind, radio.block, radio.powered, radio.hasInterface, radio.connected, null, "in WSL")
}

/** Formats a radio probe from WSL without any VM or Proxmox guest wording. */
internal fun wslProbeView(probe: GuestRadioProbe, run: GuestHelperRun? = null): GuestProbeView {
    val bluetooth = probe.bluetooth.map { radio ->
        val (state, why) = wslRadioNow(radio)
        GuestBtController(wslRadioLabel(radio), radio.address, radio.hardware.driver, radio.powered, wslBlocked(radio.block), state, why)
    }
    val wifi = probe.wifi.map { radio ->
        val (state, why) = wslRadioNow(radio)
        GuestWifiInterface(wslRadioLabel(radio), radio.address, radio.hardware.driver, radio.powered, wslBlocked(radio.block), radio.connected, state, why)
    }
    val baseNote = when (probe.note) {
        GUEST_RADIO_NONE -> null
        GUEST_RADIO_TRUNCATED -> "The output from WSL was truncated."
        else -> probe.note
    }
    val runNote = when {
        baseNote != null || run == null -> null
        run.truncated -> "The output from WSL was truncated."
        run.timedOut -> "Reading radios in WSL timed out before the probe finished."
        run.exit != null && run.exit != 0 -> "The radio probe in WSL exited with status ${run.exit}."
        else -> null
    }
    return GuestProbeView(bluetooth, wifi, probe.at, (baseNote ?: runNote)?.let { RadioNote(it) })
}

internal fun readWslRadioInventory(hub: EngineHub, link: GuestHelperLink, distribution: String, now: Instant = Instant.now()): GuestProbeView {
    val run = hub.wslPairings.client(link).radios()
    val probe = parseGuestRadioProbe(run.output, BtSource("wsl:$distribution", "WSL $distribution"), now)
    return wslProbeView(probe, run)
}

internal sealed interface WslEngineStep {
    data object Configure : WslEngineStep
    data class Fingerprint(val distribution: String, val seen: GuestHelperCertificate) : WslEngineStep
    data class Token(val distribution: String, val pin: ConfirmedPin) : WslEngineStep
    data class Done(val link: GuestHelperLink, val identity: GuestHelperIdentity) : WslEngineStep
}

/**
 * Manual WSL 2 Engine pairing flow on Windows: select one WSL 2 distribution, connect only to 127.0.0.1 at the
 * configured port, confirm the certificate SHA-256, verify the pairing token with `whoami`, and save in `wslPairings`.
 */
internal class WslEngineSetup(
    private val hub: EngineHub,
    private val discovery: WslDiscovery,
    private val scope: CoroutineScope,
    initialDistribution: String = "",
    initialPort: Int = GUEST_HELPER_PORT,
    private val onClose: () -> Unit = {},
) {
    var step by mutableStateOf<WslEngineStep>(WslEngineStep.Configure)
        private set
    var busy by mutableStateOf(false)
        private set
    var detecting by mutableStateOf(false)
        private set
    var detection by mutableStateOf<WslDetection?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var distribution by mutableStateOf(initialDistribution)
    var port by mutableStateOf(initialPort.toString())

    private var closed = false

    val detectedDistro: WslDistro?
        get() = (detection as? WslDetection.Ready)?.distros?.firstOrNull {
            it.name.equals(distribution.trim(), ignoreCase = true)
        }

    fun refreshDistributions() {
        if (detecting || closed) return
        detecting = true
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { discovery.detect() }
                if (!closed) {
                    detection = found
                    if (distribution.isBlank() && found is WslDetection.Ready) {
                        found.wsl2.firstOrNull()?.let { selectDistribution(it.name) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                detecting = false
            }
        }
    }

    fun selectDistribution(name: String) {
        distribution = name
        error = null
        val saved = runCatching { GuestHelperPlace.Wsl(name.trim()) }.getOrNull()?.let { hub.wslPairings.forPlace(it) }
        if (saved != null) port = saved.port.toString()
    }

    private fun runStep(portForError: Int, block: suspend () -> WslEngineStep?) {
        if (busy || closed) return
        busy = true
        error = null
        scope.launch {
            try {
                block()?.let { if (!closed) step = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!closed) error = wslFailureSentence(e, distribution.trim(), detectedDistro, portForError)
            } finally {
                busy = false
            }
        }
    }

    fun readCertificate() {
        val rawDistro = distribution.trim()
        if (rawDistro.isEmpty()) {
            error = "Choose or enter a WSL 2 distribution first."
            return
        }
        val matched = detectedDistro
        if (matched != null && !matched.isWsl2) {
            error = "${matched.name} uses WSL ${matched.version}. $GUEST_HELPER_NAME requires a WSL 2 distribution."
            return
        }
        val canonicalName = matched?.name ?: rawDistro
        if (runCatching { GuestHelperPlace.Wsl(canonicalName) }.isFailure) {
            error = "The WSL distribution name must be 1 to 255 printable characters."
            return
        }
        val portNumber = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: run {
            error = "The port is a number from 1 to 65535."
            return
        }
        distribution = canonicalName
        runStep(portNumber) {
            val seen = withContext(Dispatchers.IO) { hub.pairing.readCertificate(WSL_ENGINE_HOST, portNumber) }
            WslEngineStep.Fingerprint(canonicalName, seen)
        }
    }

    fun answer(current: WslEngineStep.Fingerprint, matches: Boolean) {
        error = null
        if (!matches) {
            error = "Pairing stopped. Nothing was trusted. Check which service is listening on $WSL_ENGINE_HOST:${current.seen.port}, then try again."
            step = WslEngineStep.Configure
            return
        }
        step = WslEngineStep.Token(current.distribution, hub.pairing.confirm(current.seen, userConfirmed = true))
    }

    fun pair(current: WslEngineStep.Token, token: CharArray) {
        if (busy || closed) {
            token.fill(Char(0))
            return
        }
        runStep(current.pin.port) {
            val (saved, identity) = withContext(Dispatchers.IO) {
                try {
                    val who = hub.pairing.checkToken(current.pin, token.copyOf())
                    val record = hub.pairing.link(GuestHelperPlace.Wsl(current.distribution), current.pin, who)
                    hub.wslPairings.save(record, token).getOrThrow() to who
                } finally {
                    token.fill(Char(0))
                }
            }
            hub.changed()
            WslEngineStep.Done(saved, identity)
        }
    }

    fun back() {
        if (busy) return
        error = null
        step = WslEngineStep.Configure
    }

    fun close() {
        if (closed) return
        closed = true
        onClose()
    }
}
