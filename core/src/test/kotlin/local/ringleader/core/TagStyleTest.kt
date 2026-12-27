package local.ringleader.core

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TagStyleTest {
    private fun body(style: String) = """{"data":{"keyboard":"en-us","tag-style":$style}}"""

    @Test fun readsColoursOrderAndCase() {
        val style = parseTagStyle(body("""{"color-map":"Prod:FF0000:ffffff;db:00aa55","ordering":"config","case-sensitive":1}"""))
        assertEquals(TagColor(0xff0000, 0xffffff), style.colorOf("Prod"))
        assertNull(style.colorOf("prod"), "case matters when the datacenter says so")
        assertEquals(TagColor(0x00aa55), style.colorOf("db"))
        assertEquals(listOf("web", "db"), style.sorted(listOf("web", "db")))
    }

    @Test fun readsTheTextFormAndIgnoresCaseByDefault() {
        val style = parseTagStyle(body("\"shape=full,color-map=Prod:ff0000;x:12\""))
        assertEquals(TagColor(0xff0000), style.colorOf("prod"))
        assertEquals(1, style.colors.size, "a colour that is not six digits is left out")
        assertEquals(listOf("db", "Web"), style.sorted(listOf("Web", "db")))
    }

    @Test fun aTagWithoutAColourGetsASteadyOneOfItsOwn() {
        assertEquals(automaticTagColor("prod"), automaticTagColor("Prod"))
        val names = listOf("prod", "web", "db", "lab", "media", "backup", "test", "vpn", "web1", "web2")
        assertTrue(names.map(::automaticTagColor).distinct().size >= 9, "names are told apart")
    }

    @Test fun nothingSetMeansNoColours() {
        assertEquals(TagStyle.Default, parseTagStyle("""{"data":{}}"""))
        assertEquals(TagStyle.Default, parseTagStyle("""{"data":null}"""))
    }

    @Test fun aServerThatGivesNoColoursIsNotAskedAgainAtOnceAndKeepsTheLastOnes() {
        var now = 0L; var reads = 0
        val cache = TagStyleCache { now }
        val red = TagStyle(mapOf("prod" to TagColor(0xff0000)))
        assertEquals(red, cache.get { reads++; red })
        assertEquals(red, cache.get { reads++; TagStyle.Default })
        assertEquals(1, reads)
        now += 6L * 60 * 1_000_000_000
        assertEquals(red, cache.get { reads++; throw IOException("offline") })
        assertEquals(red, cache.get { reads++; TagStyle.Default })
        assertEquals(2, reads)
        assertEquals(TagStyle.Default, TagStyleCache { 0 }.get { error("no permission") })
    }

    @Test fun theFleetTakesTheOrderAndTheStyle() {
        val guest = Guest("https://pve.example.test:8006", 1, "a", "node-a", "VM", "running", tags = listOf("web", "db"))
        val fleet = Overview(1, listOf(guest)).withTagStyle(TagStyle.Default)
        assertEquals(listOf("db", "web"), fleet.guests.single().tags)
        assertTrue(fleet.tagStyle === TagStyle.Default)
    }
}
