package local.ringleader.core.guesthelper

import java.security.SecureRandom
import java.util.Base64
import local.ringleader.core.RELEASE_PAGE
import local.ringleader.core.integrations.ServiceOrigin

/*
 * What installing the Engine means, in the words the setup dialog shows before anything is sent, and the shell lines each
 * way in runs. The installer itself (native/ringmaster-engine/install/install.sh) prints the same plan in the guest.
 */

/** What the Engine is and is not, in a few plain sentences. */
val GUEST_HELPER_ABOUT = listOf(
    "The $GUEST_HELPER_NAME is a small program that runs inside a guest or on a node and answers RingMASTER over an encrypted connection.",
    "It only reads: hardware and performance numbers, and on Linux which Bluetooth and Wi-Fi radios there are, with a scan when you ask for one.",
    "It keeps the numbers in memory only, for up to 24 hours.",
    "It has no shell and runs nothing it is sent. It never reads a saved Wi-Fi password.",
    "It runs as its own account, without root or administrator rights.",
)

/** Exactly what the installer puts where on Linux. */
val GUEST_HELPER_PLAN = listOf(
    "A system account ringmaster-engine, with no home and no login shell.",
    "The program in /usr/local/lib/ringmaster-engine/.",
    "Settings, its own certificate, key and pairing token in /etc/ringmaster-engine/.",
    "A service (systemd or OpenRC) that answers on TCP port $GUEST_HELPER_PORT, only from local networks and tailnets.",
)

/** The same for Windows. */
val GUEST_HELPER_WINDOWS_PLAN = listOf(
    "The program in C:\\Program Files\\RingMASTER Engine\\.",
    "Settings, its own certificate, key and pairing token in the data folder there, for administrators and the service only.",
    "A Windows service ringmaster-engine with its own account, which is not an administrator.",
    "One Windows Firewall rule: the service answers on TCP port $GUEST_HELPER_PORT, only from local networks and tailnets.",
)

fun guestHelperPlan(os: GuestHelperOs): List<String> = if (os == GuestHelperOs.Windows) GUEST_HELPER_WINDOWS_PLAN else GUEST_HELPER_PLAN

const val GUEST_HELPER_UNINSTALL = "sh /usr/local/lib/ringmaster-engine/uninstall.sh"
const val GUEST_HELPER_NEW_TOKEN = "sh /usr/local/lib/ringmaster-engine/install.sh --new-token"
private const val WINDOWS_SCRIPT = "powershell -NoProfile -ExecutionPolicy Bypass -File \"\$env:ProgramFiles\\RingMASTER Engine\\"
const val GUEST_HELPER_WINDOWS_UNINSTALL = WINDOWS_SCRIPT + "uninstall.ps1\""
const val GUEST_HELPER_WINDOWS_NEW_TOKEN = WINDOWS_SCRIPT + "install.ps1\" -NewToken"

/** The command a person types there to remove the Engine. */
fun guestHelperUninstall(os: GuestHelperOs) = if (os == GuestHelperOs.Windows) GUEST_HELPER_WINDOWS_UNINSTALL else GUEST_HELPER_UNINSTALL

/** The command a person types there for a new pairing token. */
fun guestHelperNewToken(os: GuestHelperOs) = if (os == GuestHelperOs.Windows) GUEST_HELPER_WINDOWS_NEW_TOKEN else GUEST_HELPER_NEW_TOKEN

/** Who the commands need to be run as, as the end of a sentence: "Run this in the guest, as root". */
fun guestHelperRights(os: GuestHelperOs) = if (os == GuestHelperOs.Windows) "in PowerShell opened as Administrator" else "as root"

/** What the installer printed at its end. [token] is set only when it made a new one; the caller wipes it. */
class GuestHelperInstalled(
    val version: String,
    val port: Int,
    val fingerprint: String,
    val token: CharArray?,
    /** The guest's own addresses, printed by the install script, best first. */
    val addresses: List<String>,
) {
    override fun toString() = "GuestHelperInstalled($version, $port, ${fingerprint.take(8)}..., token hidden)"
}

private val FIELD = Regex("([a-z0-9]+)=(\\S+)")
private const val PAIRING = "RINGMASTER-ENGINE-PAIRING "
private const val READY = "RINGMASTER-ENGINE-READY "
internal const val GUEST_HELPER_ADDRESSES = "RINGMASTER-ENGINE-ADDRESSES"
const val GUEST_HELPER_REMOVED = "RINGMASTER-ENGINE-REMOVED"

/** The installer's machine-readable last lines, or null when they are not there (it stopped, or something else answered). */
fun parseInstallerOutput(text: String): GuestHelperInstalled? {
    val lines = text.lineSequence().map { it.trim() }.toList()
    val result = lines.lastOrNull { it.startsWith(PAIRING) || it.startsWith(READY) } ?: return null
    val fields = FIELD.findAll(result).associate { it.groupValues[1] to it.groupValues[2] }
    val version = fields["version"]?.takeIf { it.matches(Regex("[0-9.]{1,32}")) } ?: return null
    val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val fingerprint = fields["sha256"]?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
    val token = fields["token"]?.toCharArray()
    val addresses = lines.lastOrNull { it.startsWith(GUEST_HELPER_ADDRESSES) }?.removePrefix(GUEST_HELPER_ADDRESSES).orEmpty()
        .split(' ').map { it.trim() }
    return GuestHelperInstalled(version, port, fingerprint, token, preferredAddresses(addresses))
}

/** IPv4 before IPv6, and only addresses RingMASTER can reach: the best first. */
internal fun preferredAddresses(addresses: List<String>): List<String> =
    addresses.filter(::isReachableAddress).sortedBy { if (':' in it) 1 else 0 }

private fun quote(text: String) = "'" + text.replace("'", "'\\''") + "'"

/**
 * The shell that unpacks a bundle at [bundlePath] and runs its installer, after checking the bundle's [sha256]. It then
 * prints the guest's addresses, so the app knows where to pair. [assumeYes] is for the guest agent way, where the user
 * already confirmed in the app; a person pasting into a console answers the installer's own question.
 */
fun installScript(bundlePath: String, sha256: String, assumeYes: Boolean): String {
    require(sha256.matches(Regex("[0-9a-f]{64}"))) { "The bundle hash is 64 hex digits." }
    val yes = if (assumeYes) " --yes" else ""
    return listOf(
        "set -e",
        privateInstallDirectory(),
        "cp -- ${quote(bundlePath)} \"\$work/bundle.tgz\"",
        stagedInstallScript(sha256, yes),
    ).joinToString("\n")
}

/** Create the private directory before any bundle bytes are staged. */
internal fun privateInstallDirectory() = listOf(
    "umask 077",
    "work=$(mktemp -d /var/tmp/ringmaster-engine.XXXXXXXXXXXX)",
    "trap 'rm -rf -- \"\$work\"' EXIT",
).joinToString("\n")

/** Runs only inside the directory created and owned by this install. */
internal fun stagedInstallScript(sha256: String, yes: String): String {
    require(sha256.matches(Regex("[0-9a-f]{64}"))) { "The bundle hash is 64 hex digits." }
    return listOf(
        "printf '%s  %s\\n' '$sha256' \"\$work/bundle.tgz\" | sha256sum -c -",
        "tar -xzf \"\$work/bundle.tgz\" -C \"\$work\"",
        "rm -f -- \"\$work/bundle.tgz\"",
        "sh \"\$work\"/ringmaster-engine-*/install.sh$yes",
        "printf '%s %s\\n' $GUEST_HELPER_ADDRESSES \"$(hostname -I 2>/dev/null || true)\"",
    ).joinToString("\n")
}

/**
 * The command for a root shell in a WSL distribution on this computer. The bundle is read from the Windows file itself, so
 * nothing is served or downloaded, and the Engine listens on loopback only.
 */
fun wslCommand(bundle: GuestHelperBundle, port: Int = GUEST_HELPER_PORT): String {
    require(bundle.os == GuestHelperOs.Linux) { "WSL runs the Engine for Linux." }
    val options = " --listen loopback" + if (port == GUEST_HELPER_PORT) "" else " --port $port"
    val copy = "cp -- \"\$(wslpath -u ${quote(bundle.file.toAbsolutePath().toString())})\" \"\$work/bundle.tgz\""
    val script = listOf("set -e", privateInstallDirectory(), copy, stagedInstallScript(bundle.sha256, options))
        .joinToString("\n").replace("\n", "; ")
    return "( $script )"
}

private fun fetchCommand(url: String, sha256: String, curlFlags: String): String {
    val fetch = "(wget -qO \"\$work/bundle.tgz\" ${quote(url)} || curl $curlFlags \"\$work/bundle.tgz\" ${quote(url)})"
    val script = listOf("set -e", privateInstallDirectory(), fetch, stagedInstallScript(sha256, ""))
        .joinToString("\n").replace("\n", "; ")
    return "( $script )"
}

/** The one line a person pastes on a Linux system for the one-time link. It downloads, checks the hash, and installs. */
fun linkCommand(url: String, sha256: String): String = fetchCommand(url, sha256, "-fsSo")

/** The same line for the system [bundle] is made for. */
fun linkCommand(url: String, bundle: GuestHelperBundle): String =
    if (bundle.os == GuestHelperOs.Windows) windowsLinkCommand(url, bundle.sha256, bundle.file.fileName.toString()) else linkCommand(url, bundle.sha256)

/** The command for a system with internet: the bundle from the public release of this app's version, checked by its hash. */
fun releaseCommand(appVersion: String, bundle: GuestHelperBundle): String {
    val name = bundle.file.fileName.toString()
    val url = RELEASE_PAGE.removeSuffix("/latest") + "/download/v$appVersion/$name"
    require(url.startsWith("https://")) { "The release download must use HTTPS." }
    if (bundle.os == GuestHelperOs.Windows) return windowsReleaseCommand(url, bundle.sha256, name)
    return fetchCommand(url, bundle.sha256, "-fsSL --proto '=https' --proto-redir '=https' -o")
}

private val SSH_USER = Regex("[a-z_][a-z0-9_-]{0,31}")

/**
 * One line for a terminal on this computer: it copies the bundle over SSH and runs the installer there, which asks before it
 * changes anything. Nothing is opened on this computer and the other side needs no internet. SSH itself checks the host's key
 * and asks for the password. The bundle goes to the account's own folder under a random name, where nobody else can prepare a
 * file, and its hash is checked on arrival. [windows]: this computer's terminal is PowerShell, which quotes differently.
 *
 * The script travels as base64: no quote in it has to survive two shells.
 */
fun sshInstallCommand(
    bundle: GuestHelperBundle, host: String, user: String = "root",
    windows: Boolean = System.getProperty("os.name").startsWith("Windows"), random: SecureRandom = SecureRandom(),
): String {
    require(bundle.os == GuestHelperOs.Linux) { "Only the Engine for Linux is installed over SSH." }
    require(SSH_USER.matches(user)) { "That is not a user name." }
    val address = requireNotNull(ServiceOrigin.canonicalHost(host)) { ServiceOrigin.BAD_ADDRESS }.removeSurrounding("[", "]")
    val name = "ringmaster-engine-" + ByteArray(12).also(random::nextBytes).joinToString("") { "%02x".format(it) } + ".tgz"
    val script = listOf(
        "set -e",
        "trap 'rm -f -- \"$1\"' EXIT",
        "[ -f \"$1\" ] || { echo 'The Engine was not copied. Nothing was changed.'; exit 1; }",
        privateInstallDirectory().replace("trap 'rm -rf -- \"\$work\"' EXIT", "trap 'rm -rf -- \"\$work\"; rm -f -- \"$1\"' EXIT"),
        "cp -- \"$1\" \"\$work/bundle.tgz\"",
        stagedInstallScript(bundle.sha256, ""),
    ).joinToString("\n")
    val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
    val shell = if (user == "root") "sh" else "sudo sh"
    val file = bundle.file.toAbsolutePath().toString().let { if (windows) quotePowerShell(it) else quote(it) }
    val copyTo = if (':' in address) "[$address]" else address
    return "scp $file '$user@$copyTo:$name'; ssh -t $user@$address 'f=$(mktemp) && echo $encoded|base64 -d>\$f && $shell \$f \$HOME/$name; rm -f \$f'"
}
