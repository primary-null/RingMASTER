package local.ringleader.desktop.sitelinks

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import local.ringleader.core.ManualTrust
import local.ringleader.core.integrations.ServiceWire
import local.ringleader.core.probeTlsCertificate
import local.ringleader.core.sitelinks.RouterAccount
import local.ringleader.desktop.*

/** A probe can only populate the review. The explicit approval button is the sole route to a credentialed GET. */
@Composable internal fun RouterSetup(session: SiteLinksSession) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<ManualTrust?>(null) }
    var password by remember { mutableStateOf("") }
    var rememberSecret by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun account() = RouterAccount(session.address, session.user, SystemVault.instance)
    fun runAction(errorText: String, operation: suspend () -> Unit) {
        busy = true
        message = ""
        scope.launch {
            try { operation() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { message = errorText }
            finally { busy = false }
        }
    }

    TechPanel(Modifier.fillMaxWidth()) {
        SectionLabel("MikroTik · RouterOS 7")
        Spacer(Modifier.height(6.dp))
        if (session.monitor != null) {
            Text(session.address, Modifier.identity(), color = Tech.Ink)
            MiniAction("Disconnect") { session.replace(null) }
        } else {
            Text("1. In WinBox, enable www-ssl with a certificate. Restrict access to your LAN or VPN.", color = Tech.Ink, fontSize = Tech.Body)
            Text("2. In System → Users → Groups, add a read-only group with only read, api and rest-api.", color = Tech.Ink, fontSize = Tech.Body)
            Text("3. Add a user in that group with a unique password. Limit its allowed address to this computer.", color = Tech.Ink, fontSize = Tech.Body)
            Spacer(Modifier.height(8.dp))
            TechField(session.address, {
                session.address = it
                review = null
                password = ""
            }, "HTTPS address", Modifier.identity(), "https://router.example.test", enabled = !busy)
            TechField(session.user, {
                session.user = it
                review = null
                password = ""
            }, "User", Modifier.identity(), enabled = !busy)
            Spacer(Modifier.height(8.dp))
            MiniAction("Check certificate", enabled = !busy) {
                review = null
                runAction("Check the HTTPS address, user and certificate.") {
                    val server = account().origin.canonical
                    val certificate = checkNotNull(probeTlsCertificate(server))
                    review = session.desk.manualTrust(server, certificate = certificate)
                }
            }
            val trust = review
            if (trust != null) {
                Text("Compare SHA-256 with the router before trusting this session.", color = Tech.Ink, fontSize = Tech.Body)
                Text(trust.origin.orEmpty(), Modifier.identity(), color = Tech.Ink, fontSize = Tech.Body)
                Text(trust.observed.orEmpty().chunked(4).joinToString(" "), Modifier.identity(), color = Tech.Ink, fontFamily = Tech.Mono)
                trust.certificate?.let {
                    Text("Valid from ${it.notBefore} to ${it.notAfter}", color = Tech.Muted, fontSize = Tech.Body)
                }
                if (trust.changed) {
                    Text("Certificate changed. Previously approved SHA-256", color = Tech.Caution)
                    Text(trust.known.joinToString(), Modifier.identity(), color = Tech.Caution, fontFamily = Tech.Mono)
                }
                if (!trust.canApprove) {
                    Text(if (trust.observedOutOfDate) "Certificate outside its validity dates." else "Certificate refused. Check saved certificates.",
                        color = Tech.Red)
                } else {
                    Text("Password", color = Tech.Muted, fontSize = Tech.Body)
                    BasicTextField(password, { password = it }, Modifier.fillMaxWidth().semantics { contentDescription = "Router password" }
                        .border(1.dp, Tech.Edge, Tech.Control).padding(8.dp), enabled = !busy, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), cursorBrush = SolidColor(Tech.Amber),
                        textStyle = TextStyle(color = Tech.Ink, fontSize = Tech.Body, fontFamily = Tech.Sans))
                    TechCheck(rememberSecret, { rememberSecret = it }, "Remember in the password safe", enabled = !busy)
                    if (rememberSecret) Text("Leave the password blank to use the saved one for this certificate.", color = Tech.Muted, fontSize = Tech.Body)
                    MiniAction("Trust and connect", primary = true, enabled = !busy && (password.isNotEmpty() || rememberSecret)) {
                        runAction("Cannot connect. Check the certificate or type the password again.") {
                            val account = account()
                            val current = session.desk.manualTrust(account.origin.canonical, certificate = trust.certificate)
                            val chars = password.toCharArray()
                            password = ""
                            val wire = ServiceWire("RingMASTER/" + GuestEngine.userAgentVersion(AppVersion.value))
                            var next: local.ringleader.core.sitelinks.MikroTik? = null
                            try {
                                withContext(Dispatchers.IO) { next = account.connect(trust, current, chars, rememberSecret, wire) }
                                session.replace(checkNotNull(next))
                                next = null
                                review = null
                            } finally {
                                next?.close()
                                chars.fill('\u0000')
                            }
                        }
                    }
                }
            }
            MiniAction("Forget saved password", enabled = !busy && session.address.isNotBlank() && session.user.isNotBlank()) {
                runAction("Could not remove the saved password. Check the address, user and password safe.") {
                    val account = account()
                    withContext(Dispatchers.IO) { account.forget() }
                    message = "No saved password for this address and user."
                }
            }
            if (busy) StatusTag("Checking…")
            if (message.isNotEmpty()) Text(message, color = Tech.Caution, fontSize = Tech.Body)
        }
    }
}
