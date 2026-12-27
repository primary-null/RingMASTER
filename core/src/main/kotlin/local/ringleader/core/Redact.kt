package local.ringleader.core

import java.net.URI
import java.net.URLDecoder

/** Diagnostic boundary: structured secret fields and bodies are discarded before storage. */
object Redact {
    const val MASK = "<redacted>"
    private val sensitive = Regex("(?i)authorization|cookie|csrf|password|passwd|totp|otp|ticket|secret|token|tfa-challenge|private.?key|credential")
    private val headers = Regex("""(?im)(authorization|cookie|set-cookie|csrfpreventiontoken)["']?\s*[:=]\s*[^\r\n]+""")
    private val assignment = Regex("(?i)([\\\"']?(?:password|passwd|totp|otp|vncticket|ticket|token|secret|PVEAuthCookie|PDMAuthCookie|CSRFPreventionToken|tfa-challenge)[\\\"']?\\s*[:=]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s&,;}]+)")
    private val apiToken = Regex("(?i)(PVEAPIToken|PDMAPIToken)=[^\\s,;\\\"']+")
    /**
     * A console or login ticket. `PVE:` and `PDM:` are also the default host names of the products ("connect to pve:8006 failed"), so
     * they count only in the shape of a ticket, `PVE:user@realm:...`: a user id with an `@` right after the colon. The console
     * ticket prefixes cannot be a host name and are masked whatever follows. Tickets are not found inside a longer word.
     */
    private val ticket = Regex("(?i)(?:PVESPICEPROXY|PVEVNC|PVNC|PTERM):[^\\s&\\\"'<>]+|\\b(?:PVE|PDM):(?=[^\\s:@/&\\\"'<>]{1,64}@)[^\\s&\\\"'<>]+")
    /** A PDM two-factor challenge carries JSON inside the ticket, so it is masked to the next space, before any other rule cuts it. */
    private val challenge = Regex("(?i)\\b(?:PVE|PDM)(?::|%3A)(?:!|%21)tfa(?:!|%21)[^\\s<>]+")
    /** A ticket as it stands in a cookie or a form body, with its colons percent-encoded. */
    private val encodedTicket = Regex("(?i)\\b(?:PVE|PDM)%3A[^\\s&;\\\"'<>]+")
    /**
     * Query parameters whose values stay readable: Proxmox routing and paging data the API client and consoles send.
     * Every other query value is masked, so a name the secret list does not know (api_key, sig, jwt) is hidden too.
     */
    val readableQuery = setOf(
        "port", "start", "limit", "content", "vmid", "node", "type", "timeframe", "cf", "service", "pid", "max-age",
        "history", "start-time", "local-only", "node-list",
    )
    fun key(name: String) = sensitive.containsMatchIn(name)
    private fun decode(name: String) = runCatching { URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
    private fun readable(rawName: String) = decode(rawName).lowercase() in readableQuery
    fun text(value: String): String {
        val queries = Regex("([?&])([^=&\\s]+)=([^&\\s]*)").replace(encodedTicket.replace(challenge.replace(value, MASK), MASK)) { m ->
            if(readable(m.groupValues[2])) m.value else "${m.groupValues[1]}${m.groupValues[2]}=$MASK"
        }
        var s = headers.replace(queries) { "${it.groupValues[1]}: $MASK" }
        s = apiToken.replace(s) { "${it.groupValues[1]}=$MASK" }
        s = assignment.replace(s) { "${it.groupValues[1]}$MASK" }
        s = ticket.replace(s, MASK)
        // URL user-info is never diagnostic data.
        return s.replace(Regex("(?i)(https?|wss?)://[^/\\s@]+@"), "$1://$MASK@")
    }
    fun url(value: String): String = runCatching {
        val u = URI(value)
        val query = u.rawQuery?.split('&')?.joinToString("&") { part ->
            val k = part.substringBefore('=')
            when {
                '=' !in part -> if (readable(k)) part else MASK
                readable(k) -> text(part)
                else -> "$k=$MASK"
            }
        }
        buildString {
            u.scheme?.let { append(it).append("://") }
            u.rawAuthority?.let { append(it.substringAfterLast('@')) }
            append(u.rawPath.orEmpty())
            query?.let { append('?').append(it) }
            // Fragments can carry login keys and are never needed for request diagnosis.
        }
    }.getOrElse { text(value.substringBefore('#')) }
    /** Opaque plugin commands and scripts may carry unlabelled credentials; never copy their arguments. */
    fun commandDetails(command: List<String>): Map<String,String> {
        val program=command.firstOrNull().orEmpty().substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe").lowercase()
        val safe=program in setOf("ping","tracert","traceroute","iperf3")
        var hideNext=false
        val args=if(!safe) "<opaque arguments omitted>" else command.drop(1).joinToString(" ") { arg ->
            val hide=hideNext
            hideNext=key(arg.substringBefore('=')) || arg in setOf("-p","-U","-A")
            if(hide) MASK else text(arg)
        }
        return mapOf("argumentCount" to (command.size-1).coerceAtLeast(0).toString(),"arguments" to args)
    }
    fun details(values: Map<String, String>): Map<String, String> = values.entries.associate { (k,v) ->
        text(k).take(100) to when {
            key(k) || k.lowercase().contains("body") || k.lowercase().contains("payload") -> MASK
            k.equals("url", true) -> url(v)
            else -> text(v).take(2000)
        }
    }
}
