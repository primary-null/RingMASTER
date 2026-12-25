package local.ringleader.desktop.metrics

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import local.ringleader.desktop.Tech

private val RAIL = 3.dp

/**
 * Looks like a TechPanel and is as high as what is in it. A TechPanel asks its content for a height first, and the answer is
 * too small when a chart's heading wraps: the last row of the table was cut off.
 */
@Composable
internal fun MetricPanel(modifier: Modifier = Modifier, padding: Dp = 10.dp, content: @Composable ColumnScope.() -> Unit) {
    val rail = Tech.Edge
    Surface(modifier.clip(Tech.Plate), color = Tech.Panel, shape = Tech.Plate, border = BorderStroke(1.dp, Tech.Edge)) {
        Column(
            Modifier.fillMaxWidth()
                .drawBehind { drawRect(rail, size = Size(RAIL.toPx(), size.height)) }
                .padding(start = RAIL).padding(padding),
            content = content,
        )
    }
}
