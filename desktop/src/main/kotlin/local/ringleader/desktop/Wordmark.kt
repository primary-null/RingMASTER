package local.ringleader.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The drawn RingMASTER names. The shapes are in resources/wordmark with capitals 100 units high and the baseline at 0:
 * "ink" follows the theme's text colour and "accent" the highlight.
 */
enum class Wordmark(file: String) {
    /** The emblem's hat dots the i. */
    HatTip("hat-tip"),
    /** The E is three rack servers. */
    ServerRack("server-rack");

    private val parts: Map<String, String> by lazy {
        Wordmark::class.java.getResourceAsStream("/wordmark/$file.txt")!!.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.associate { it.substringBefore(' ') to it.substringAfter(' ') }
        }
    }
    val width: Float by lazy { parts.getValue("width").toFloat() }
    internal val ink: Path by lazy { PathParser().parsePathString(parts.getValue("ink")).toPath() }
    internal val accent: Path by lazy { PathParser().parsePathString(parts.getValue("accent")).toPath() }

    val other: Wordmark get() = if (this == HatTip) ServerRack else HatTip
}

/** Remembers which name was on screen last, so the next opening shows the other one. */
internal class WordmarkTurns(private val preferences: MotionPreferences = MotionPreferences()) {
    fun next(): Wordmark = if (preferences.option(KEY, false)) Wordmark.ServerRack else Wordmark.HatTip
    fun shown(mark: Wordmark) = preferences.put(KEY, mark == Wordmark.HatTip)

    private companion object { const val KEY = "wordmark.rackNext" }
}

/** The name for this opening. While the window is hidden it changes to the other one, ready for the next opening. */
@Composable internal fun rememberWordmark(visible: Boolean, turns: WordmarkTurns = remember { WordmarkTurns() }): Wordmark {
    var mark by remember { mutableStateOf(turns.next()) }
    LaunchedEffect(visible) { if (visible) turns.shown(mark) else mark = turns.next() }
    return mark
}

/** Draws [mark] with capitals [capitals] high. The hat and the tail of the g reach outside the measured box. */
@Composable internal fun WordmarkView(mark: Wordmark, modifier: Modifier = Modifier, capitals: TextUnit = 13.sp) {
    // Larger text grows the name too, up to what fits the title bar.
    val height = with(LocalDensity.current) { capitals.toDp() }.coerceAtMost(17.dp)
    Canvas(modifier.size(height * (mark.width / 100f), height).semantics { contentDescription = "RingMASTER" }) {
        val scale = size.height / 100f
        withTransform({ translate(0f, size.height); scale(scale, scale, androidx.compose.ui.geometry.Offset.Zero) }) {
            drawPath(mark.ink, Tech.Ink)
            drawPath(mark.accent, Tech.Amber)
        }
    }
}
