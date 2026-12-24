package local.ringleader.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclFileAttributeView
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/** The original signed bytes travel with the package and are verified again by the finishing process. */
class UpdateProof(manifest: ByteArray, signature: ByteArray) {
    private val bytes = manifest.copyOf()
    private val signature = signature.copyOf()

    fun verified(keys: List<String>): UpdateManifest {
        if (!verifyUpdateSignature(bytes, signature, keys)) throw UpdateProblem("The release signature could not be verified.")
        return parseUpdateManifest(bytes)
    }

    internal fun write(out: DataOutputStream) {
        out.writeInt(bytes.size)
        out.write(bytes)
        out.writeInt(signature.size)
        out.write(signature)
    }

    companion object {
        internal fun read(input: DataInputStream): UpdateProof {
            fun field(max: Int): ByteArray {
                val size = input.readInt()
                require(size in 1..max)
                return ByteArray(size).also { input.readFully(it) }
            }
            return UpdateProof(field(MANIFEST_LIMIT), field(SIGNATURE_LIMIT)).also { require(input.read() == -1) }
        }
    }
}

class UpdateProblem(
    message: String,
    val next: String = "Try again or open the download page.",
    val command: String? = null,
) : IOException(message)

fun updateAssetName(asset: UpdateAsset): String = URI(asset.url).path.orEmpty().substringAfterLast('/')
    .takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: "RingMASTER package"

private val updateJobName = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private fun UpdateAsset.extension(): String = when {
    platform.endsWith("-msi") -> ".msi"
    platform.endsWith("-deb") -> ".deb"
    platform.endsWith("-rpm") -> ".rpm"
    platform == "arch-x86_64-pkg" -> ".pkg.tar.zst"
    else -> error("Unsupported update platform.")
}

data class PreparedUpdate(val offer: OfferedUpdate, val record: Path, val file: Path)

/** An update job contains only fixed names. Paths, package metadata and versions are never taken from the record. */
class UpdatePackages(
    private val cache: Path,
    private val installed: String,
    private val platform: String,
    private val keys: List<String> = ReleaseKeys.publicKeys,
) {
    val directory: Path = cache.toAbsolutePath().normalize().resolve("updates")

    internal fun newJob(): Path {
        createOwnerOnlyDirectories(cache)
        require(Files.isDirectory(cache, NOFOLLOW_LINKS))
        createOwnerOnlyDirectories(directory)
        requirePrivate(directory, true)
        return directory.resolve(UUID.randomUUID().toString()).also {
            Files.createDirectory(it)
            grantOwnerOnly(it)
        }
    }

    internal fun verifyOffer(proof: UpdateProof): OfferedUpdate {
        val manifest = proof.verified(keys)
        if (compareUpdateVersions(manifest.version, installed) <= 0) throw UpdateProblem("The update is no longer newer than this installation.")
        if (manifest.minVersion?.let { compareUpdateVersions(installed, it) < 0 } == true) {
            throw UpdateProblem("Install the required intermediate release first.")
        }
        val asset = manifest.assets.singleOrNull { it.platform == platform } ?: throw UpdateProblem("This release has no package for this system.")
        trustedAssetUri(asset.url)
        return OfferedUpdate(manifest, asset, proof)
    }

    internal fun save(job: Path, offer: OfferedUpdate, part: Path): PreparedUpdate {
        val file = Files.move(part, job.resolve("ringmaster" + offer.asset.extension()), ATOMIC_MOVE)
        val record = job.resolve(RECORD)
        writeProof(record, requireNotNull(offer.proof))
        return PreparedUpdate(offer, record, file)
    }

    fun reopen(record: Path): PreparedUpdate {
        val normalized = record.toAbsolutePath().normalize()
        val job = normalized.parent ?: throw UpdateProblem("The update record is missing.")
        if (job.parent != directory || !updateJobName.matches(job.fileName.toString()) || normalized.fileName.toString() != RECORD) {
            throw UpdateProblem("The update record is outside the RingMASTER update cache.")
        }
        require(Files.isDirectory(directory.parent, NOFOLLOW_LINKS))
        requirePrivate(directory, true)
        requirePrivate(job, true)
        requirePrivate(normalized, false)
        val offer = verifyOffer(readProof(normalized))
        val file = job.resolve("ringmaster" + offer.asset.extension())
        requirePrivate(file, false)
        return PreparedUpdate(offer, normalized, file)
    }

    /** Read from disk again immediately before the installer gets the fixed path. */
    fun recheckPackage(prepared: PreparedUpdate) {
        requirePrivate(prepared.file, false)
        val digest = MessageDigest.getInstance("SHA-256")
        val expected = prepared.offer.asset
        var count = 0L
        Files.newInputStream(prepared.file, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > expected.size) break
                digest.update(buffer, 0, n)
            }
        }
        if (count != expected.size || !matchesUpdateHash(digest, expected)) {
            Files.deleteIfExists(prepared.file)
            throw UpdateProblem("The saved package changed or is incomplete.", "Open RingMASTER and download the update again.")
        }
    }

    fun markInstalled(prepared: PreparedUpdate) {
        val temp = prepared.record.parent.resolve("installed.tmp")
        try {
            writeProof(temp, requireNotNull(prepared.offer.proof))
            Files.move(temp, directory.resolve(RECEIPT), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Files.createFile(prepared.record.parent.resolve(COMPLETED))
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** A receipt is only shown by the exact version whose signed release notes it contains. */
    fun takeReceipt(): UpdateManifest? {
        val path = directory.resolve(RECEIPT)
        if (!Files.exists(path, NOFOLLOW_LINKS)) return null
        require(Files.isDirectory(directory.parent, NOFOLLOW_LINKS))
        requirePrivate(directory, true)
        requirePrivate(path, false)
        val manifest = readProof(path).verified(keys)
        // Windows may still be running the old files after an installer returns "reboot required."
        if (compareUpdateVersions(manifest.version, installed) > 0) return null
        Files.delete(path)
        return manifest.takeIf { it.version == installed && it.assets.any { asset -> asset.platform == platform } }
    }

    fun prune(now: Instant = Instant.now()) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        require(Files.isDirectory(directory.parent, NOFOLLOW_LINKS))
        requirePrivate(directory, true)
        Files.newDirectoryStream(directory).use { children ->
            children.filter { updateJobName.matches(it.fileName.toString()) }.forEach { job ->
                val old = Files.getLastModifiedTime(job, NOFOLLOW_LINKS).toInstant() < now.minus(Duration.ofDays(2))
                val completed = job.resolve(COMPLETED)
                val finished = Files.isRegularFile(completed, NOFOLLOW_LINKS) &&
                    Files.getLastModifiedTime(completed, NOFOLLOW_LINKS).toInstant() < now.minusSeconds(2)
                if (old || finished) runCatching { removeUpdateJob(job) }
            }
        }
    }

    private fun readProof(path: Path): UpdateProof = DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use { UpdateProof.read(it) }

    private fun writeProof(path: Path, proof: UpdateProof) {
        DataOutputStream(Files.newOutputStream(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS)).use {
            grantOwnerOnly(path)
            proof.write(it)
        }
    }

    companion object {
        private const val RECORD = "pending.update"
        private const val RECEIPT = "installed.update"
        private const val COMPLETED = "completed"
    }
}

private fun requirePrivate(path: Path, directory: Boolean) {
    val exists = if (directory) Files.isDirectory(path, NOFOLLOW_LINKS) else Files.isRegularFile(path, NOFOLLOW_LINKS)
    if (!exists) throw UpdateProblem("The update cache contains a missing file or a link.")
    val views = path.fileSystem.supportedFileAttributeViews()
    val private = if ("posix" in views) {
        Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).all { it in ownerDirectoryPermissions() }
    } else {
        val owner = Files.getOwner(path, NOFOLLOW_LINKS)
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, NOFOLLOW_LINKS)?.acl
        acl != null && acl.isNotEmpty() && acl.all { it.principal() == owner }
    }
    if (!private) throw UpdateProblem("The update cache is accessible to other accounts.")
}

internal fun removeUpdateJob(job: Path) {
    Files.walk(job).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
}

internal fun matchesUpdateHash(digest: MessageDigest, asset: UpdateAsset): Boolean =
    HexFormat.of().formatHex(digest.digest()).equals(asset.sha256, ignoreCase = true)

internal fun trustedAssetUri(url: String): URI {
    val uri = runCatching { updateHttps(url) }.getOrNull()
    if (uri == null || !updateHostAllowed(uri)) throw UpdateProblem("The package server is outside the allowed HTTPS update hosts.")
    return uri
}
