package local.ringleader.core

import kotlin.test.Test
import kotlin.test.assertEquals

class StatusReportingTest {
    private fun silent(vararg rows: String) =
        parseOverview("""{"data":[${rows.joinToString(",")}]}""", "https://pve.example.test:8006").silentNodes()

    private fun node(name: String, status: String) = """{"type":"node","id":"node/$name","node":"$name","status":"$status"}"""
    private fun guest(id: Int, node: String, status: String) =
        """{"type":"qemu","id":"qemu/$id","vmid":$id,"node":"$node","status":"$status"}"""

    @Test fun aNodeWithoutReadingsIsNamed() =
        assertEquals(listOf("east"), silent(node("east", "unknown"), guest(100, "east", "unknown"), guest(101, "east", "unknown")))

    @Test fun aNodeWithoutGuestsIsNamedToo() = assertEquals(listOf("east"), silent(node("east", "unknown")))

    @Test fun onlyTheSilentNodeOfAClusterIsNamed() = assertEquals(
        listOf("west"),
        silent(node("east", "online"), guest(100, "east", "running"), node("west", "unknown"), guest(200, "west", "unknown")),
    )

    @Test fun aNodeThatIsDownIsNotCalledSilent() =
        assertEquals(emptyList(), silent(node("east", "offline"), guest(100, "east", "unknown")))

    @Test fun oneReportedGuestMeansTheNodeStillReports() =
        assertEquals(emptyList(), silent(node("east", "unknown"), guest(100, "east", "running"), guest(101, "east", "unknown")))
}
