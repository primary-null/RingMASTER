package local.ringleader.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal const val PAGE_TRANSITION_MS = 120

/** False while the page this is read in is still coming in. True outside a [PageTransitionHost] and when nothing moves. */
internal val LocalPageSettled = staticCompositionLocalOf<() -> Boolean> { { true } }

/** Page change slide in dp: 12 on the Full tier and an immediate switch on Lite or under Reduce motion. */
internal fun pageSlideDp(reduceMotion: Boolean, motion: RmMotion): Float = if (reduceMotion) 0f else motion.travel(12f)

/** The Watcher page, listed in the rail after the fixed pages when the parent provides a watcher. */
internal const val WATCHER_PAGE = "Watcher"

/** Navigation order for slide direction: the rail order, then pages that are not in it (always after, in a fixed order). */
internal fun pageOrder(page: String): Int {
    val known = ringPages.indexOf(page)
    if (known >= 0) return known
    val extra = listOf(WATCHER_PAGE).indexOf(page)
    return ringPages.size + if (extra >= 0) extra else 50
}

/** -1, 0 or 1: the side the new page comes in from. Unknown and equal pages do not slide. */
internal fun pageDirection(from: String, to: String): Int = pageOrder(to).compareTo(pageOrder(from)).coerceIn(-1, 1)

/** Used to choose the direction from the last destination committed to composition. */
private class ShownPage<T>(var target: T)

/**
 * Shows [target] in the first frame after a change and disposes the previous page and its effects. On the Full tier
 * only the new page moves. The graphics layer reads the slide position without recomposing the page on each frame.
 * [direction] gives the side it enters from (-1, 0, 1).
 */
@Composable internal fun <T> PageTransitionHost(
    target: T, modifier: Modifier = Modifier, direction: (from: T, to: T) -> Int = { _, _ -> 0 },
    content: @Composable (T) -> Unit,
) {
    val slideDp = pageSlideDp(LocalReduceMotion.current, LocalMotion.current)
    val slidePx = with(LocalDensity.current) { slideDp.dp.toPx() }
    val shown = remember { ShownPage(target) }
    val side = remember(target, slideDp) {
        if (slideDp == 0f || shown.target == target) 0 else direction(shown.target, target)
    }
    SideEffect { shown.target = target }

    Box(modifier) {
        key(target) {
            val progress = if (side == 0) null else remember { Animatable(0f) }
            if (progress != null) LaunchedEffect(progress) {
                progress.animateTo(1f, tween(PAGE_TRANSITION_MS, easing = MotionEase.Standard))
            }
            val currentProgress = rememberUpdatedState(progress)
            val settled = remember { { (currentProgress.value?.value ?: 1f) == 1f } }
            val pageModifier = if (progress == null) Modifier else Modifier.graphicsLayer {
                translationX = side * slidePx * (1f - progress.value)
            }
            Box(Modifier.fillMaxSize().then(pageModifier)) {
                CompositionLocalProvider(LocalPageSettled provides settled) { content(target) }
            }
        }
    }
}
