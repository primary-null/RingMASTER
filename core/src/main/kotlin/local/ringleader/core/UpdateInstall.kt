package local.ringleader.core

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UpdateStep { Download, Verify, Install, Restart }

sealed interface UpdateInstallState {
    data object Preparing : UpdateInstallState
    data class Downloading(val bytes: Long, val total: Long, val rate: Long, val eta: Long?) : UpdateInstallState
    data class Verifying(val beforeInstall: Boolean = false) : UpdateInstallState
    data object ReadyToRestart : UpdateInstallState
    data object Installing : UpdateInstallState
    data object Restarting : UpdateInstallState
    data class Done(val version: String, val rebootRequired: Boolean = false) : UpdateInstallState
    data class Failed(val stage: UpdateStep, val reason: String, val next: String, val command: String? = null) : UpdateInstallState
    data object Cancelled : UpdateInstallState
}

data class PackageResponse(val status: Int, val location: String?, val body: InputStream) : Closeable {
    override fun close() = body.close()
}

interface PackageTransport {
    fun open(uri: URI, userAgent: String): PackageResponse
    /** Ends both a wait for headers and an active read. A stopped transport is not reused. */
    fun abort()
}

/** The JDK HTTP body stream cancels its subscription and wakes a blocked reader when closed. */
class HttpsPackageTransport : PackageTransport {
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10)).build()
    private val gate = Any()
    private var stopped = false
    private var request: CompletableFuture<HttpResponse<InputStream>>? = null
    private var body: InputStream? = null

    override fun open(uri: URI, userAgent: String): PackageResponse {
        val pending = synchronized(gate) {
            check(!stopped)
            val get = HttpRequest.newBuilder(trustedAssetUri(uri.toString())).timeout(Duration.ofSeconds(20))
                .header("User-Agent", userAgent).header("Accept-Encoding", "identity").GET().build()
            client.sendAsync(get, HttpResponse.BodyHandlers.ofInputStream()).also { request = it }
        }
        val result = pending.get()
        synchronized(gate) {
            request = null
            if (stopped) {
                result.body().close()
                throw IOException("The package request stopped.")
            }
            body = result.body()
        }
        return PackageResponse(result.statusCode(), result.headers().firstValue("Location").orElse(null), result.body())
    }

    override fun abort() {
        synchronized(gate) {
            stopped = true
            request?.cancel(true)
            body?.close()
        }
    }
}

enum class UpdateInstallerResult { Installed, RebootRequired }

/**
 * One update attempt. The front end owns the worker thread and observes [state]. Only the download may be cancelled.
 * Finishing after a process restart reopens the same signed record and uses the same states.
 */
class UpdateInstallation(
    private val packages: UpdatePackages,
    private val version: String,
    private val transport: PackageTransport = HttpsPackageTransport(),
    private val usableSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace },
    private val stallMillis: Long = 20_000,
    private val maxMillis: Long = 2 * 60 * 60_000,
    readyToRestart: Boolean = false,
) {
    private val gate = Any()
    private val mutableState = MutableStateFlow<UpdateInstallState>(
        if (readyToRestart) UpdateInstallState.ReadyToRestart else UpdateInstallState.Preparing,
    )
    val state = mutableState.asStateFlow()
    @Volatile private var stop: UpdateStop? = null
    @Volatile private var activity = System.nanoTime()

    fun cancel() = stopDownload(UpdateStop.Cancelled)

    private fun stopDownload(reason: UpdateStop) {
        val abort = synchronized(gate) {
            if (state.value !is UpdateInstallState.Downloading || stop != null) false
            else {
                stop = reason
                true
            }
        }
        if (abort) runCatching(transport::abort)
    }

    fun download(offer: OfferedUpdate): PreparedUpdate? {
        var job: Path? = null
        var ready = false
        try {
            val signed = packages.verifyOffer(offer.proof ?: throw UpdateProblem("The update has no verified release signature."))
            job = packages.newJob()
            val size = signed.asset.size
            if (usableSpace(job) < size) throw UpdateProblem("There is not enough space for the update.", "Free up disk space, then retry.")
            val part = job.resolve("ringmaster.part")
            val digest = MessageDigest.getInstance("SHA-256")
            val count = downloadPart(part, signed.asset, digest)
            if (count != size) throw UpdateProblem("The package size did not match the signed release.")
            if (!matchesUpdateHash(digest, signed.asset)) throw UpdateProblem("The package SHA-256 did not match the signed release.")
            val prepared = packages.save(job, signed, part)
            ready = true
            mutableState.value = UpdateInstallState.ReadyToRestart
            return prepared
        } catch (e: Exception) {
            when (stop) {
                UpdateStop.Cancelled -> mutableState.value = UpdateInstallState.Cancelled
                UpdateStop.Stalled -> fail(UpdateStep.Download, "The download stopped responding.", "Check your connection and retry.")
                null -> problem(if (state.value is UpdateInstallState.Verifying) UpdateStep.Verify else UpdateStep.Download, e)
            }
            return null
        } finally {
            if (!ready) job?.let { runCatching { removeUpdateJob(it) } }
        }
    }

    private fun downloadPart(part: Path, asset: UpdateAsset, digest: MessageDigest): Long {
        val started = System.nanoTime()
        activity = started
        mutableState.value = UpdateInstallState.Downloading(0, asset.size, 0, null)
        val timer = Executors.newSingleThreadScheduledExecutor { work -> Thread(work, "update-download-timeout").apply { isDaemon = true } }
        val interval = (stallMillis / 4).coerceIn(1, 500)
        timer.scheduleWithFixedDelay({
            val now = System.nanoTime()
            if (millis(now - activity) >= stallMillis || millis(now - started) >= maxMillis) stopDownload(UpdateStop.Stalled)
        }, interval, interval, TimeUnit.MILLISECONDS)
        try {
            val count = fetchBody(part, asset, digest, started)
            synchronized(gate) {
                check(stop == null)
                mutableState.value = UpdateInstallState.Verifying()
            }
            return count
        } finally {
            timer.shutdownNow()
        }
    }

    private fun fetchBody(part: Path, asset: UpdateAsset, digest: MessageDigest, start: Long): Long {
        var uri = trustedAssetUri(asset.url)
        repeat(6) {
            check(stop == null)
            transport.open(uri, "RingMASTER/$version").use { response ->
                activity = System.nanoTime()
                when (response.status) {
                    200 -> return stream(part, response.body, asset.size, digest, start)
                    301, 302, 303, 307, 308 -> {
                        val next = response.location ?: throw UpdateProblem("The package redirect had no destination.")
                        uri = trustedAssetUri(uri.resolve(next).toString())
                    }
                    else -> throw UpdateProblem("The package server answered with HTTP ${response.status}.")
                }
            }
        }
        throw UpdateProblem("The package server redirected too many times.")
    }

    private fun stream(part: Path, input: InputStream, total: Long, digest: MessageDigest, start: Long): Long {
        var count = 0L
        var last = start
        Files.newOutputStream(part, CREATE_NEW, WRITE).use { output ->
            grantOwnerOnly(part)
            val buffer = ByteArray(128 * 1024)
            while (stop == null) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), total - count + 1).toInt())
                if (n < 0) break
                if (n == 0) continue
                activity = System.nanoTime()
                count += n
                if (count > total) throw UpdateProblem("The download was larger than the signed package size.")
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
                if (millis(activity - last) >= 125 || count == total) {
                    val rate = count * 1000 / millis(activity - start).coerceAtLeast(1)
                    val eta = if (rate == 0L) null else (total - count + rate - 1) / rate
                    mutableState.value = UpdateInstallState.Downloading(count, total, rate, eta)
                    last = activity
                }
            }
        }
        return count
    }

    fun install(
        record: Path,
        runInstaller: (PreparedUpdate) -> UpdateInstallerResult,
        restart: (() -> Unit)? = null,
    ): Boolean {
        var step = UpdateStep.Verify
        return try {
            mutableState.value = UpdateInstallState.Verifying(beforeInstall = true)
            val prepared = packages.reopen(record)
            packages.recheckPackage(prepared)
            step = UpdateStep.Install
            mutableState.value = UpdateInstallState.Installing
            val result = runInstaller(prepared)
            // The installer already committed. A cache/receipt error must not turn that into an installer failure.
            runCatching { packages.markInstalled(prepared) }
            runCatching { Files.deleteIfExists(prepared.file) }
            val reboot = result == UpdateInstallerResult.RebootRequired
            if (restart != null && !reboot) {
                step = UpdateStep.Restart
                mutableState.value = UpdateInstallState.Restarting
                restart()
            }
            mutableState.value = UpdateInstallState.Done(prepared.offer.manifest.version, reboot)
            true
        } catch (e: Exception) {
            problem(step, e)
            false
        }
    }

    fun fail(stage: UpdateStep, reason: String, next: String = "Try again or open the download page.", command: String? = null) {
        mutableState.value = UpdateInstallState.Failed(stage, reason, next, command)
    }

    private fun problem(step: UpdateStep, e: Exception) {
        when (e) {
            is UpdateProblem -> fail(step, e.message.orEmpty(), e.next, e.command)
            is FileSystemException -> fail(step, "RingMASTER could not access the update cache.", "Check available disk space and permissions.")
            else -> fail(step, when (step) {
                UpdateStep.Download -> "RingMASTER could not download the package."
                UpdateStep.Verify -> "RingMASTER could not verify the saved package."
                UpdateStep.Install -> "The package installer could not be started or did not finish."
                UpdateStep.Restart -> "The update installed, but RingMASTER could not reopen."
            })
        }
    }
}

private enum class UpdateStop { Cancelled, Stalled }
private fun millis(nanos: Long) = TimeUnit.NANOSECONDS.toMillis(nanos)
