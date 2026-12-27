@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import local.ringleader.core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tags as filters and groups, and the saved views of the Fleet page. RINGMASTER_VIEW_SHOTS=<folder> also writes pictures. */
class FleetViewTest {
    private val origin = "https://pve.example.test:8006"
    private fun guest(id: Int, vararg tags: String, status: String = "running", template: Boolean = false) =
        Guest(origin, id, "guest-$id", "node-a", "VM", status, template, tags = tags.toList(),
            metrics = GuestListMetrics(cpuFraction = .5, maxCpu = 4.0, memoryBytes = 1L shl 30, memoryLimitBytes = 4L shl 30))

    private fun <T> withFile(test: (Path) -> T): T {
        val folder = Files.createTempDirectory("fleet-views")
        try { return test(folder.resolve("fleet-views.json")) } finally { folder.toFile().deleteRecursively() }
    }

    @Test fun chosenTagsCombineAsAnyAllOrNone() {
        val tags = listOf("prod", "web")
        assertTrue(tagsMatch(tags, listOf("web", "db"), TagMatch.Any))
        assertFalse(tagsMatch(tags, listOf("web", "db"), TagMatch.All))
        assertTrue(tagsMatch(tags, listOf("web", "prod"), TagMatch.All))
        assertFalse(tagsMatch(tags, listOf("web"), TagMatch.None))
        assertTrue(tagsMatch(emptyList(), listOf("web"), TagMatch.None))
        TagMatch.entries.forEach { assertTrue(tagsMatch(emptyList(), emptyList(), it), "no chosen tag shows everything") }
    }

    @Test fun facetsPutChosenTagsFirstThenTheMostUsed() {
        val guests = listOf(guest(1, "web", "prod"), guest(2, "prod"), guest(3, "db"))
        assertEquals(listOf("gone" to 0, "prod" to 2, "db" to 1, "web" to 1), tagFacets(guests, listOf("gone")))
    }

    @Test fun aTagGroupTotalsItsRunningGuestsAndUntaggedOnesComeLast() {
        val groups = groupByTag(listOf(guest(1, "web", "prod"), guest(2, "prod", status = "stopped"), guest(3), guest(4, "prod", template = true)))
        assertEquals(listOf("prod", "web", null), groups.map { it.tag })
        val prod = groups.first()
        assertEquals(3, prod.guests.size); assertEquals(1, prod.running)
        assertEquals(2.0 to 4.0, prod.cores)
        assertEquals((1L shl 30) to (4L shl 30), prod.memory)
        assertNull(TagGroup("x", listOf(guest(5, "x", status = "stopped"))).cores)
    }

    @Test fun viewsAreKeptAndTheChosenOneComesBack() = withFile { file ->
        val lens = FleetLens(FleetViewStore(file))
        lens.toggle("prod"); lens.match = TagMatch.None; lens.byTag = true; lens.sort = "CPU"; lens.descending = true
        assertNull(lens.store!!.add(lens.view(" Production ", " web ", "Running")))
        assertEquals("A view with this name already exists.", lens.store!!.add(FleetView("production")))
        assertEquals("Enter a name.", lens.store!!.add(FleetView("  ")))
        val again = FleetLens(FleetViewStore(file))
        assertEquals(FleetView("Production", "Running", "web", listOf("prod"), TagMatch.None, true, "CPU", true), again.restart())
        assertEquals(listOf("prod"), again.tags); assertTrue(again.byTag)
        again.store!!.delete("Production")
        assertEquals(FleetView(), FleetLens(FleetViewStore(file)).restart())
    }

    @Test fun aFileThatCannotBeReadIsNeverReplaced() = withFile { file ->
        for (text in listOf("not json", """{"version":99,"views":[]}""")) {
            Files.writeString(file, text)
            val store = FleetViewStore(file)
            assertEquals(VIEWS_UNREADABLE, store.add(FleetView("Mine")))
            store.choose("Mine")
            assertEquals(text, Files.readString(file))
        }
        SaveStatus.dismiss()
    }

    @Test fun aTagColourAlwaysHasReadableText() {
        assertEquals(Color.Black, tagInk(TagColor(0xffff00)))
        assertEquals(Color.White, tagInk(TagColor(0x000080)))
        assertEquals(Color.Yellow, tagInk(TagColor(0x000080, 0xffff00)))
        assertEquals(Color.Black, tagInk(TagColor(0xffffff, 0xfffffe)), "an unreadable pair is corrected")
    }

    @Test fun clickingATagFiltersTheListAndGroupingShowsTotals() = withFile { file ->
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val workspace = sampleWorkspace(scope)
        workspace.setLive(false)
        val sets = listOf(listOf("prod", "web"), listOf("prod", "database"), listOf("lab"), emptyList(), listOf("media", "prod"))
        val before = workspace.state.value
        val colours = mapOf("prod" to TagColor(0xc62828), "web" to TagColor(0x1565c0, 0xffffff))
        val fleet = assertNotNull(before.overview).let { all ->
            all.copy(guests = all.guests.mapIndexed { i, g -> g.copy(tags = sets[i % sets.size]) }).withStyle(TagStyle(colours))
        }
        val state = before.copy(overview = fleet, selected = null)
        val lens = FleetLens(FleetViewStore(file))
        val shots = System.getenv("RINGMASTER_VIEW_SHOTS")?.let(::File)?.apply { mkdirs() }
        val scene = ImageComposeScene(1440, 900, Density(1f)) {
            MaterialTheme(colorScheme = ringColors) {
                CompositionLocalProvider(LocalReduceMotion provides true) {
                    Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) {
                        Box(Modifier.fillMaxSize().padding(16.dp)) { InventoryScreen(state, workspace, null, "", {}, "All", {}, {}, {}, lens = lens) }
                    }
                }
            }
        }
        var time = 0L
        fun settle(name: String? = null) {
            repeat(12) { time += 50_000_000L; scene.render(time).close() }
            if (name != null && shots != null) scene.render(time).use { File(shots, "$name.png").writeBytes(it.encodeToData()!!.bytes) }
        }
        fun texts() = scene.all().map { it.words() }
        try {
            settle("tags")
            val all = state.overview!!.guests
            val shown = all.filter { "prod" in it.tags }
            val hidden = all.first { g -> "prod" !in g.tags && shown.none { g.name in it.name } }
            assertTrue(texts().any { hidden.name in it })
            val chip = scene.all().first { it.words() == "prod  ${all.count { g -> "prod" in g.tags }}" }
            val at = chip.boundsInRoot.center
            listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release).forEach { scene.sendPointerEvent(it, at) }
            settle("filtered")
            assertEquals(listOf("prod"), lens.tags)
            assertTrue(listOf("Any of", "All of", "None of", "Clear tags").all { it in texts() })
            assertFalse(texts().any { hidden.name in it }, "a guest without the tag is gone from the list")
            lens.clearTags(); lens.byTag = true
            settle("grouped")
            assertTrue(texts().any { Regex("""\d+ guests? · \d+ running""").matches(it) })
        } finally { scene.close(); workspace.close(); scope.cancel() }
    }

    private fun Overview.withStyle(style: TagStyle) = copy(tagStyle = style)
}

private fun ImageComposeScene.all(): List<SemanticsNode> {
    val out = ArrayList<SemanticsNode>()
    fun visit(node: SemanticsNode) { out.add(node); node.children.forEach(::visit) }
    semanticsOwners.forEach { visit(it.rootSemanticsNode) }
    return out
}

private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
