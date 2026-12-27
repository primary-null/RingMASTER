package local.ringleader.desktop

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import local.ringleader.core.Overview
import local.ringleader.core.silentNodes

/** Says why guests show as unknown when a server is up but its status service has stopped. */
@Composable internal fun StatusSilenceNotice(overview: Overview?) {
    val silent = remember(overview) { overview?.silentNodes().orEmpty() }
    if (silent.isEmpty()) return
    val one = silent.size == 1
    TechPanel(Modifier.fillMaxWidth(), rail = Tech.Caution) {
        Text("${silent.joinToString()} ${if (one) "has" else "have"} stopped reporting", Modifier.identity(),
            color = Tech.Caution, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold)
        Text("Guests there show as unknown, but they may still be running. The Proxmox status service (pvestatd) has probably " +
            "stopped. Start it on ${if (one) "that server" else "those servers"} and the readings come back.",
            color = Tech.Ink, fontSize = 12.sp, lineHeight = 18.sp)
    }
}
