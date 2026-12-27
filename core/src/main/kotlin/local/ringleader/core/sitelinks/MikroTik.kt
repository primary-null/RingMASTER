package local.ringleader.core.sitelinks

import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.*
import local.ringleader.core.*
import local.ringleader.core.integrations.*

internal fun interface RouterWire {
    fun get(origin: ServiceOrigin, pin: WireTrust.Pinned, request: WireRequest, cancel: UploadCancel): WireAnswer
}

/** The password safe holds the approved leaf alongside the password. A replacement leaf cannot unlock a saved password. */
class RouterAccount(address: String, private val user: String, private val vault: SecretVault) {
    val origin = ServiceOrigin.parseOrThrow(address)
    private val key: String

    init {
        require(origin.secure && origin.basePath.isEmpty())
        require(user.isNotBlank() && user.length <= 128 && user.none { it.isISOControl() || it == ':' })
        val bytes = MessageDigest.getInstance("SHA-256").digest("${origin.canonical}\n$user".toByteArray())
        key = "sitelinks:" + bytes.joinToString("") { "%02x".format(it) }
    }

    fun forget() = vault.forget(key)

    fun connect(review: ManualTrust, current: ManualTrust, password: CharArray, remember: Boolean, wire: ServiceWire): MikroTik =
        approved(review, current, password, remember) { server, pin, request, cancel ->
            wire.exchange(server, pin, request, WireLimits(totalMs = 8000), cancel)
        }

    internal fun approved(
        review: ManualTrust, current: ManualTrust, password: CharArray, remember: Boolean, wire: RouterWire,
    ): MikroTik {
        val cert = requireNotNull(review.certificate)
        require(review == current && review.origin == certificateOrigin(origin.canonical) && review.canApprove)
        require(review.observed == cert.fingerprint && cert.validAt(Instant.now()) && cert.fingerprint.matches(Regex("[a-f0-9]{64}")))
        val pin = cert.fingerprint
        val secret = if (password.isNotEmpty()) password.copyOf() else {
            require(remember)
            val saved = requireNotNull(vault.read(key))
            try {
                require(saved.size > pin.length && pin.indices.all { saved[it] == pin[it] })
                saved.copyOfRange(pin.length, saved.size)
            } finally { saved.fill('\u0000') }
        }
        return MikroTik(origin, user, pin, secret, wire, if (remember && password.isNotEmpty()) ::save else null)
    }

    private fun save(pin: String, secret: CharArray) {
        val entry = pin.toCharArray() + secret
        try { vault.store(key, user, "MikroTik · ${origin.authority}", entry) }
        finally { entry.fill('\u0000') }
    }
}

/** Only fixed GETs. The existing service wire pins before sending HTTP, never follows redirects and bounds time and reply size. */
class MikroTik internal constructor(
    private val origin: ServiceOrigin,
    private val user: String,
    pin: String,
    private val secret: CharArray,
    private val wire: RouterWire,
    private var remember: ((String, CharArray) -> Unit)?,
) : SiteAdapter, AutoCloseable {
    private val trust = WireTrust.Pinned(pin)
    private var closed = false
    private var vaultFailed = false

    @Synchronized override fun close() {
        closed = true
        secret.fill('\u0000')
        remember = null
    }

    @Synchronized private fun password(): CharArray {
        check(!closed)
        return secret.copyOf()
    }

    private fun authorization(): String {
        val chars = password()
        val plain = try { "$user:${chars.concatToString()}".toByteArray() } finally { chars.fill('\u0000') }
        return try { "Basic " + Base64.getEncoder().encodeToString(plain) } finally { plain.fill(0) }
    }

    private fun afterSuccess() {
        val store = synchronized(this) { remember.also { remember = null } } ?: return
        val value = password()
        try { store(trust.sha256, value) }
        catch (error: Exception) { vaultFailed = true }
        finally { value.fill('\u0000') }
    }

    override suspend fun read(): List<Report> = coroutineScope {
        val cancel = UploadCancel()
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { cancel.cancel() }
        }
        try {
            withContext(Dispatchers.IO) {
                val results = mutableListOf<Report>()
                var wan = emptySet<String>()
                var stopped: Problem? = null
                for (table in Table.entries) {
                    ensureActive()
                    val report = stopped?.let { Report(table.title, problem = it) } ?: fetch(table, cancel, wan)
                    when (report.problem) {
                        null -> afterSuccess()
                        Problem.Login, Problem.Certificate, Problem.Unavailable -> stopped = report.problem
                        else -> Unit
                    }
                    if (table == Table.Members) wan = report.links.map { it.name }.toSet()
                    results.add(report)
                }
                if (vaultFailed) results.add(Report("Remember", problem = Problem.Vault))
                results
            }
        } finally { closer.cancel() }
    }

    private fun fetch(table: Table, cancel: UploadCancel, wan: Set<String>): Report {
        fun failed(problem: Problem) = Report(table.title, problem = problem)
        val request = WireRequest(WireMethod.GET, "/rest/${table.query}", listOf("Authorization" to authorization()), carriesCredential = true)
        val trace = Trace.begin(TraceSource.Services, "GET ${request.path.substringBefore('?')}")
        val answer = try { wire.get(origin, trust, request, cancel).also { trace.end(status = it.status) } }
        catch (error: ServiceWireException) {
            trace.end(error = error)
            return failed(when (error.failure) {
                WireFailure.CertificateChanged, WireFailure.CertificateUntrusted, WireFailure.TlsFailed -> Problem.Certificate
                WireFailure.Malformed, WireFailure.TooDeep, WireFailure.TooLarge, WireFailure.EncodingRefused -> Problem.Invalid
                else -> Problem.Unavailable
            })
        } finally { trace.close() }
        return try {
            when (answer.status) {
                200 -> table.parse(routerRows(answer.body.decodeToString(throwOnInvalidSequence = true)), Instant.now(), wan)
                401 -> failed(Problem.Login)
                403 -> failed(Problem.Refused)
                404 -> failed(Problem.Missing)
                in 500..599 -> failed(Problem.Unavailable)
                else -> failed(Problem.Invalid)
            }
        } catch (error: Exception) {
            failed(Problem.Invalid)
        } finally { answer.body.fill(0) }
    }
}
