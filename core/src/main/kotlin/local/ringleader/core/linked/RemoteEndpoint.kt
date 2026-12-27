package local.ringleader.core.linked

import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.canonicalOptionalPin
import local.ringleader.core.serverOrigin

private const val PVE_PORT = 8006
private const val ENDPOINT_LIMIT = 64
private const val ENDPOINT_CHARS = 512

/** One address Datacenter Manager reaches a server at, and the certificate it accepts there. Never holds a token. */
data class RemoteEndpoint(val origin: String, val pin: String? = null) {
    /** Addresses stay out of logs and reports. */
    override fun toString() = "RemoteEndpoint(redacted)"
}

/** The `nodes` of one remote: strings such as `192.0.2.10:8006,fingerprint=AB:CD`. A row that is not readable is left out. */
internal fun parseRemoteEndpoints(value: JsonElement?): List<RemoteEndpoint> =
    (value as? JsonArray).orEmpty().take(ENDPOINT_LIMIT).mapNotNull { row ->
        val text = (row as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= ENDPOINT_CHARS } ?: return@mapNotNull null
        try { endpoint(text) } catch (_: IllegalArgumentException) { null } catch (_: IllegalStateException) { null }
    }.distinct()

private fun endpoint(text: String): RemoteEndpoint {
    val parts = text.split(',').map { it.trim() }
    val fields = parts.mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 }?.let { (key, value) -> key.trim() to value.trim() } }.toMap()
    val host = fields["hostname"] ?: parts.first().takeIf { '=' !in it } ?: throw IllegalArgumentException("No address.")
    val origin = serverOrigin("https://$host")
    val full = if (origin.port == -1) serverOrigin("https://$host:$PVE_PORT") else origin
    return RemoteEndpoint(full.toString(), fields["fingerprint"]?.let(::canonicalOptionalPin))
}

/** True when both origins are the same host and port. No name is looked up. */
internal fun sameServerAddress(a: String, b: String): Boolean {
    val one = URI(a); val two = URI(b)
    fun port(uri: URI) = if (uri.port == -1) 443 else uri.port
    return one.host.equals(two.host, true) && port(one) == port(two)
}
