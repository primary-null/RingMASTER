@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import local.ringleader.core.ScanHit

@Composable internal fun ScanServiceRow(
    hit: ScanHit, highlighted: Boolean, first: Boolean, last: Boolean, links: ScanLinkActions, web: Boolean, onHover: (String?) -> Unit,
) {
    val corner = if (last) Modifier.clip(Tech.Plate) else Modifier
    Column(Modifier.fillMaxWidth().then(corner).background(Tech.Panel).drawBehind {
        val edge = Tech.Edge
        val stroke = 1.dp.toPx()
        val cut = if (last) minOf(18.dp.toPx(), size.width, size.height) else 0f
        val right = size.width - stroke / 2
        drawRect(edge, size = Size(3.dp.toPx(), size.height))
        drawLine(edge, Offset(right, 0f), Offset(right, size.height - cut), stroke)
        if (first) drawLine(edge, Offset(0f, stroke / 2), Offset(size.width, stroke / 2), stroke)
        if (last) {
            val bottom = size.height - stroke / 2
            val cutStart = Offset(size.width - cut, bottom)
            drawLine(edge, Offset(0f, bottom), cutStart, stroke)
            drawLine(edge, cutStart, Offset(right, size.height - cut), stroke)
        }
    }.padding(start = Tech.Space12 + 3.dp, end = Tech.Space12)) {
        if (first) Spacer(Modifier.height(Tech.Space12))
        if (!first) HorizontalDivider(color = Tech.Edge.copy(alpha = .6f))
        FlowRow(
            Modifier.fillMaxWidth().background(if (highlighted) Tech.Raised else Color.Transparent)
                .onPointerEvent(PointerEventType.Enter) { onHover(hit.origin) }
                .onPointerEvent(PointerEventType.Exit) { onHover(null) }
                .heightIn(min = 32.dp).padding(horizontal = 4.dp, vertical = 4.dp),
            itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tech.Space12), verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            KindGlyph(hit.kind, 28.dp)
            Column(Modifier.width(260.dp)) {
                val name = remember(hit) { serviceName(hit) }
                Text(name, Modifier.identity(), fontSize = Tech.Body, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(if (name == hit.kind.label) "No page title" else hit.kind.label, fontSize = Tech.Label, color = Tech.Muted)
            }
            Text(if (hit.secure) "TLS" else "HTTP", fontFamily = Tech.Mono, fontSize = Tech.Label,
                color = if (hit.secure) Tech.Green else Tech.Muted, modifier = Modifier.width(40.dp))
            ScanAddress(hit, links, web)
            if (!web) HelpTip("Open ${hit.origin} in your browser", identity = true) { MiniAction("Open") { links.open(hit.origin) } }
            HelpTip("Copy ${hit.origin}", identity = true) { MiniAction("Copy") { links.copy(hit.origin) } }
            ScanLinkNoteText(links.noteFor(hit.origin))
        }
        if (last) Spacer(Modifier.height(Tech.Space12))
    }
}
