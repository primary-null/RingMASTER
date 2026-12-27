package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WordmarkTest {
    @AfterTest fun reset() = Appearance.preview(false)

    private fun withFile(block: (Path) -> Unit) {
        val folder = Files.createTempDirectory("wordmark")
        try { block(folder.resolve("motion.txt")) } finally { folder.toFile().deleteRecursively() }
    }

    @Test fun everyStartShowsTheOtherName() = withFile { file ->
        val seen = List(4) { WordmarkTurns(MotionPreferences(file)).let { turns -> turns.next().also(turns::shown) } }
        assertEquals(listOf(Wordmark.HatTip, Wordmark.ServerRack, Wordmark.HatTip, Wordmark.ServerRack), seen)
    }

    @Test fun reopeningFromTheTrayCountsAndQuittingWhileHiddenDoesNot() = withFile { file ->
        var visible by mutableStateOf(true)
        var drawn: Wordmark? = null
        val scene = ImageComposeScene(10, 10) { drawn = rememberWordmark(visible, WordmarkTurns(MotionPreferences(file))) }
        var time = 0L
        fun settle() = repeat(5) { time += 16_000_000L; scene.render(time).close() }
        try {
            settle(); assertEquals(Wordmark.HatTip, drawn)
            visible = false; settle(); assertEquals(Wordmark.ServerRack, drawn, "ready before the window is back")
            assertEquals(Wordmark.ServerRack, WordmarkTurns(MotionPreferences(file)).next(), "not seen yet, so still due after a quit")
            visible = true; settle(); assertEquals(Wordmark.ServerRack, drawn)
            assertEquals(Wordmark.HatTip, WordmarkTurns(MotionPreferences(file)).next())
        } finally { scene.close() }
    }

    @Test fun bothNamesAreDrawnInsideTheTitleBar() {
        for (mark in Wordmark.entries) for (path in listOf(mark.ink, mark.accent)) {
            val b = path.getBounds()
            assertTrue(b.left >= -.5f && b.right <= mark.width + .5f, "$mark is as wide as it says: $b")
            // Capitals at most 17 dp in a 32 dp bar leave 7.5 dp above and below.
            assertTrue(b.top * .17f >= -17 - 7.5f && b.bottom * .17f <= 7.5f, "$mark fits the bar: $b")
        }
    }

    /** Opt-in picture of both names in the title bar, dark and light: RINGMASTER_WORDMARK_SHOTS=<folder>. */
    @Test fun shots() {
        val out = System.getenv("RINGMASTER_WORDMARK_SHOTS")?.let(::File) ?: return
        out.mkdirs()
        for (light in listOf(false, true)) for (text in listOf(1f, 1.5f)) {
            Appearance.preview(light)
            val scene = ImageComposeScene(720, 192, Density(3f, text)) {
                Column { for (mark in Wordmark.entries) Row(
                    Modifier.fillMaxWidth().background(Tech.Raised).height(32.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.foundation.Image(AppIcon.small, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    WordmarkView(mark)
                } }
            }
            try { scene.render().use { File(out, "bar-${if (light) "light" else "dark"}-$text.png").writeBytes(it.encodeToData()!!.bytes) } }
            finally { scene.close() }
        }
    }
}
