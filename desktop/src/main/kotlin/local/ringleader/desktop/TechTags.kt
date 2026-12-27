package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.ringleader.core.TagColor
import local.ringleader.core.automaticTagColor

/**
 * Shared status tags. [TechTag] is the small cut-corner chip. [TechTypeTag] is the fixed-width
 * network type chip. [TechLogTag] is the task-log chip, which must ellipsize a long exit status.
 * [PveTag] is a user-defined Proxmox tag.
 */
@Composable fun TechTag(label: String, tint: Color, modifier: Modifier = Modifier, help: String? = null) {
    if (help.isNullOrBlank()) TechTagChip(label, tint, modifier) else HelpTip(help) { TechTagChip(label, tint, modifier) }
}

@Composable private fun TechTagChip(label: String, tint: Color, modifier: Modifier) {
    // Fixed line height: the default for 9sp overflowed the box and the label sat on the border.
    // The extra end padding keeps the last letter clear of the cut bottom-right corner.
    // At least 16 units, and taller with large text: a fixed height clipped labels at the chip bottom at 150 %.
    Box(modifier.heightIn(min = 16.dp).border(1.dp, tint.copy(alpha = .75f), Tech.Control).padding(start = 4.dp, end = 7.dp), contentAlignment = Alignment.Center) {
        Text(label.uppercase(), fontFamily = Tech.Mono, fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold, color = tint, maxLines = 1, softWrap = false)
    }
}

@Composable fun HealthyTag(label: String, modifier: Modifier = Modifier, help: String? = null) = TechTag(label, Tech.Green, modifier, help)
@Composable fun AttentionTag(label: String, modifier: Modifier = Modifier, help: String? = null) = TechTag(label, Tech.Caution, modifier, help)
@Composable fun ProblemTag(label: String, modifier: Modifier = Modifier, help: String? = null) = TechTag(label, Tech.Red, modifier, help)
@Composable fun NeutralTag(label: String, modifier: Modifier = Modifier, help: String? = null) = TechTag(label, Tech.Muted, modifier, help)

/** Network interface type. Fixed 78dp so the column lines up; text starts clear of the cut corner. */
@Composable fun TechTypeTag(label: String, tint: Color, modifier: Modifier = Modifier) {
    Box(modifier.widthIn(min = 78.dp).heightIn(min = 16.dp).border(1.dp, tint.copy(alpha = .7f), Tech.Control).padding(start = 4.dp, end = 7.dp), contentAlignment = Alignment.CenterStart) {
        Text(label.uppercase(), fontFamily = Tech.Mono, fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold, color = tint, maxLines = 1, softWrap = false)
    }
}

/** Task-log status. The label can include the server's exit text, so it ellipsizes instead of growing. */
@Composable fun TechLogTag(label: String, tint: Color, modifier: Modifier = Modifier) {
    Text(label, modifier.border(1.dp, tint.copy(alpha = .6f), Tech.Control).padding(horizontal = 8.dp, vertical = 3.dp),
        color = tint, fontFamily = Tech.Mono, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

internal fun compactTag(tag: String) = if (tag.length > 14) tag.take(13) + "…" else tag

/** Black or white, whichever reads better on [fill]. */
internal fun readableOn(fill: Color): Color = if (contrastRatio(fill, Color.Black) >= contrastRatio(fill, Color.White)) Color.Black else Color.White

/** The text on a coloured tag: the colour set in Proxmox, unless it could not be read on that background. */
internal fun tagInk(color: TagColor): Color {
    val fill = Color(0xFF000000L or color.fill.toLong())
    val asked = color.text?.let { Color(0xFF000000L or it.toLong()) }
    return asked?.takeIf { contrastRatio(fill, it) >= 3f } ?: readableOn(fill)
}

/**
 * A Proxmox guest tag in the colour the datacenter gives it, or in a steady one of its own when it has none. Not uppercased; a long name is
 * shortened and the full name is the tooltip. Where a list can be filtered ([LocalTagLook]) a click chooses the tag. [count] is
 * how many guests have it.
 */
@Composable internal fun PveTag(tag: String, modifier: Modifier = Modifier, count: Int? = null) {
    val look = LocalTagLook.current
    val color = look.style.colorOf(tag) ?: remember(tag) { automaticTagColor(tag) }
    val chosen = tag in look.chosen
    val shape = CutCornerShape(4.dp)
    val fill = Color(0xFF000000L or color.fill.toLong())
    val edge = if (chosen) Tech.Ink else Color.Transparent
    val toggle = look.onToggle
    val click = if (toggle == null) Modifier
        else Modifier.semantics { selected = chosen }.clickable(onClickLabel = "Filter by $tag", role = Role.Button) { toggle(tag) }
    HelpTip(if (toggle == null) tag else if (chosen) "$tag · click to stop filtering" else "$tag · click to filter") {
        Box(modifier.height(if (count == null) 18.dp else 22.dp).background(fill, shape).border(1.dp, edge, shape).then(click)
            .padding(horizontal = if (count == null) 4.dp else 7.dp), contentAlignment = Alignment.Center) {
            val label = compactTag(tag) + if (count == null) "" else "  $count"
            Text(label, fontSize = if (count == null) 9.sp else 10.sp, lineHeight = 12.sp, color = tagInk(color),
                fontFamily = Tech.Mono, maxLines = 1, softWrap = false)
        }
    }
}

/** Recorded node HA. Green is a normal HA state, amber is a transition or maintenance, red is a failure. */
internal fun haTagTint(state: String): Color = when (state.lowercase()) {
    "online", "started", "active" -> Tech.Green
    "error", "fence", "failed" -> Tech.Red
    "maintenance", "migrate", "relocate", "freeze" -> Tech.Caution
    else -> Tech.Muted
}

/** Recorded storage status. Only a status that means the pool cannot be used becomes a tag. */
internal fun storageStatusTint(status: String): Color = when (status.lowercase()) {
    "error", "failed", "offline", "unavailable" -> Tech.Red
    "disabled", "inactive" -> Tech.Caution
    else -> Tech.Muted
}

internal fun storageStatusInactive(status: String) =
    status.lowercase() in setOf("disabled", "inactive", "offline", "unavailable", "error", "failed")
