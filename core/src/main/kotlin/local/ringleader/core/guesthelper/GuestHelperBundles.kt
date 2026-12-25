package local.ringleader.core.guesthelper

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/*
 * Where the Engine's files come from. The release workflow builds one bundle per architecture and the app's build packs
 * them into the app's resources with the SHA256SUMS the workflow wrote. A build without them (a developer's) carries none:
 * then a developer may point at a bundle file, which is always shown as not a release file. Nothing is ever downloaded.
 */

/** What a bundle's program runs on. A bundle is only ever offered to a system of its own kind. */
enum class GuestHelperOs(val label: String) { Linux("Linux"), Windows("Windows") }

/**
 * One Engine bundle: `ringmaster-engine-<version>-linux-<arch>.tar.gz` or `ringmaster-engine-<version>-windows-x86_64.zip`,
 * its SHA-256, and whether it came with this app.
 */
data class GuestHelperBundle(
    val arch: String,
    val version: String,
    val file: Path,
    val sha256: String,
    /** True for a bundle packed into this app by its build; false for a file a developer chose. */
    val packaged: Boolean,
    val os: GuestHelperOs = GuestHelperOs.Linux,
) {
    val size: Long get() = Files.size(file)
}

private val BUNDLE_NAMES = mapOf(
    GuestHelperOs.Linux to Regex("ringmaster-engine-([0-9]+(?:\\.[0-9]+){1,3})-linux-(x86_64|aarch64)\\.tar\\.gz"),
    GuestHelperOs.Windows to Regex("ringmaster-engine-([0-9]+(?:\\.[0-9]+){1,3})-windows-(x86_64)\\.zip"),
)

private class BundleName(val os: GuestHelperOs, val version: String, val arch: String)

/** What a bundle's file name says, or null when it is not a bundle's name. */
private fun bundleName(file: Path): BundleName? = BUNDLE_NAMES.firstNotNullOfOrNull { (os, name) ->
    name.matchEntire(file.fileName.toString())?.let { BundleName(os, it.groupValues[1], it.groupValues[2]) }
}

const val GUEST_HELPER_NO_BUNDLE =
    "This build of RingMASTER does not carry the $GUEST_HELPER_NAME. Release builds do. A developer can choose a bundle file."

internal const val GUEST_HELPER_BUNDLE_NAMES = "Choose a file named ringmaster-engine-<version>-linux-<arch>.tar.gz or " +
    "ringmaster-engine-<version>-windows-x86_64.zip."

fun sha256Of(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * The bundles in [dir] (the app's resources folder `ringmaster-engine`), each checked against the SHA256SUMS beside it.
 * A bundle that is not listed there, or whose hash differs, is left out, so a damaged package offers nothing rather
 * than a wrong file. The Linux and the Windows bundles each bring their own list; a name with two different hashes is in doubt
 * and left out too.
 */
fun packagedGuestHelperBundles(dir: Path?): List<GuestHelperBundle> {
    if (dir == null || !Files.isDirectory(dir)) return emptyList()
    val sums = Files.list(dir).use { files -> files.filter { it.fileName.toString().endsWith("SHA256SUMS") }.toList() }
        .flatMap { readSums(it).entries }
        .groupBy({ it.key }, { it.value }).mapValues { (_, hashes) -> hashes.distinct().singleOrNull() }
    return Files.list(dir).use { files -> files.toList() }.mapNotNull { file ->
        val name = bundleName(file) ?: return@mapNotNull null
        val expected = sums[file.fileName.toString()] ?: return@mapNotNull null
        val actual = sha256Of(file)
        if (actual != expected) return@mapNotNull null
        GuestHelperBundle(name.arch, name.version, file, actual, packaged = true, os = name.os)
    }.sortedWith(compareBy({ it.os }, { it.arch }))
}

/** `<hash>  <name>` lines, as sha256sum writes them. */
internal fun readSums(file: Path): Map<String, String> = Files.readAllLines(file).mapNotNull { line ->
    val parts = line.trim().split(Regex("\\s+"), limit = 2)
    val hash = parts.getOrNull(0)?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    val name = parts.getOrNull(1)?.removePrefix("*")
    if (hash != null && name != null) name to hash else null
}.toMap()

/** A bundle file a developer chose. Its name must be a bundle's; its hash is computed here and shown, never trusted from a list. */
fun chosenGuestHelperBundle(file: Path): Result<GuestHelperBundle> {
    val name = bundleName(file) ?: return Result.failure(IllegalArgumentException(GUEST_HELPER_BUNDLE_NAMES))
    return try {
        Result.success(GuestHelperBundle(name.arch, name.version, file, sha256Of(file), packaged = false, os = name.os))
    } catch (e: IOException) {
        Result.failure(IllegalArgumentException("The bundle file could not be read.", e))
    }
}

/**
 * The bundle for a system of the kind [os] whose processor is [machine] (as `uname -m` or the VM's configuration says it), or
 * null when none fits. An unknown processor is taken for x86_64, on Windows only for that.
 */
fun bundleFor(bundles: List<GuestHelperBundle>, machine: String?, os: GuestHelperOs = GuestHelperOs.Linux): GuestHelperBundle? {
    val fitting = bundles.filter { it.os == os }
    val arch = when (machine?.trim()) {
        "x86_64", "amd64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        null, "" -> return fitting.firstOrNull { it.arch == "x86_64" }
            ?: fitting.firstOrNull().takeIf { os == GuestHelperOs.Linux }
        else -> return null
    }
    return fitting.firstOrNull { it.arch == arch }
}
