package local.ringleader.desktop

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import local.ringleader.core.TickerTarget

/** Keep the request and its expiry outside the lazy item's composition. */
@Composable internal fun scanTickerHighlight(list: LazyListState, summaryIndex: Int?, focus: PageFocus?): Long {
    val request = focus?.take { it is TickerTarget.Scan }
    var token by remember { mutableLongStateOf(0L) }
    LaunchedEffect(request?.token) {
        if (request != null) {
            if (summaryIndex != null) {
                list.revealScanItem(summaryIndex)
                token = request.token
            }
            focus.consume(request)
        }
    }
    LaunchedEffect(token) {
        if (token != 0L) {
            repeat(2) { withFrameNanos { } }
            delay(FOCUS_LIGHT_MS.toLong())
            token = 0L
        }
    }
    return token
}

/** Reveal a result by the shortest scroll needed. A row that fits and is visible stays where it is. */
internal suspend fun LazyListState.revealScanItem(index: Int) {
    // A ticker request can arrive before the new page's first layout.
    if (layoutInfo.totalItemsCount == 0) scroll { }
    val layout = layoutInfo
    val visible = layout.visibleItemsInfo.firstOrNull { it.index == index }
    if (visible != null) {
        val start = visible.offset
        val end = start + visible.size
        val delta = when {
            start < layout.viewportStartOffset && end > layout.viewportEndOffset -> 0
            start < layout.viewportStartOffset -> start - layout.viewportStartOffset
            end > layout.viewportEndOffset -> minOf(end - layout.viewportEndOffset, start - layout.viewportStartOffset)
            else -> 0
        }
        if (delta != 0) scrollBy(delta.toFloat())
        return
    }

    val below = layout.visibleItemsInfo.lastOrNull()?.let { index > it.index } == true
    scrollToItem(index)
    if (below) {
        val revealedLayout = layoutInfo
        val revealed = revealedLayout.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        val spaceBelow = revealedLayout.viewportEndOffset - (revealed.offset + revealed.size)
        if (spaceBelow > 0) scrollBy(-spaceBelow.toFloat())
    }
}
