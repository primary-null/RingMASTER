@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The picker as a person uses it: what each way of picking draws and saves, and what Apply and Cancel leave behind. */
class ColorPickerTest {
    private val sky = Color(0xFF66B5FF)

    private fun withPicker(area: AccentArea, block: suspend (CreateScene) -> Unit) = runSceneTest {
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("picker-home")
        System.setProperty("user.home", sandbox.toString())
        Appearance.preview(ThemeMode.Dark)
        val scene = ImageComposeScene(760, 900, coroutineContext = coroutineContext) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Column(Modifier.verticalScroll(rememberScrollState())) { AccentSettingsSection(initialPick = area) }
                    }
                }
            }
        }
        try {
            val ui = CreateScene(scene)
            ui.frames(); ui.frames()
            block(ui)
        } finally {
            scene.close()
            Appearance.preview(false)
            System.setProperty("user.home", home); sandbox.toFile().deleteRecursively()
        }
    }

    @Test fun arrowKeysSaveOnReleaseAndEscapePutsTheOldColourBack() = withPicker(AccentArea.Highlight) { ui ->
        val square = ui.nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == PICKER_SQUARE_TAG }
        assertEquals(true, square.config.getOrNull(SemanticsProperties.Focused), "the square has the keyboard when the picker opens")
        ui.key(Key.DirectionLeft, shift = true)
        val moved = assertNotNull(Appearance.accents[AccentArea.Highlight], "an arrow key saved on release")
        assertEquals(moved, Appearance.palette.amber)
        assertEquals(DarkPalette.amber, Appearance.palette.caution)
        ui.key(Key.Escape)
        assertEquals(AccentColors(), Appearance.accents)
        assertEquals(DarkPalette, Appearance.palette)
    }

    @Test fun applyKeepsTheColourAndRemembersIt() = withPicker(AccentArea.Highlight) { ui ->
        ui.key(Key.DirectionLeft, shift = true)
        val moved = assertNotNull(Appearance.accents[AccentArea.Highlight])
        ui.click("Apply")
        assertEquals(moved, Appearance.accents[AccentArea.Highlight])
        assertEquals(listOf(moved), Appearance.recentColors)
    }

    @Test fun applyWithoutAChangeLeavesAnAreaFollowing() = withPicker(AccentArea.Charts) { ui ->
        ui.click("Apply")
        assertEquals(AccentColors(), Appearance.accents)
    }

    @Test fun typedHexPreviewsAndInvalidTextIsNeverApplied() = withPicker(AccentArea.Highlight) { ui ->
        ui.type("#66B5FF")
        assertEquals(sky, Appearance.palette.amber)
        assertEquals(AccentColors(), Appearance.accents, "typing only previews")
        ui.type("#66B5FZ")
        ui.text("Not a colour. Use #RGB or #RRGGBB.")
        assertEquals(sky, Appearance.palette.amber)
        ui.click("Apply")
        assertEquals(AccentColors(), Appearance.accents, "Apply is off while a field is wrong")
        ui.click("Cancel")
        assertEquals(DarkPalette, Appearance.palette)
    }

    @Test fun aClickOnTheSquarePicksThatPointAndSavesIt() = withPicker(AccentArea.Motion) { ui ->
        val at = ui.nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == PICKER_SQUARE_TAG }.boundsInWindow.center
        ui.scene.sendPointerEvent(PointerEventType.Move, at)
        ui.scene.sendPointerEvent(PointerEventType.Press, at)
        ui.scene.sendPointerEvent(PointerEventType.Release, at)
        ui.frames()
        val picked = hsvOf(assertNotNull(Appearance.accents[AccentArea.Motion]))
        assertTrue(abs(picked.saturation - .5f) < .05f && abs(picked.value - .5f) < .05f, "$picked")
        assertEquals(setOf(AccentArea.Motion), Appearance.accents.picks.keys)
    }
}
