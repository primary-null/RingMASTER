package local.ringleader.core

import java.time.Instant
import kotlin.test.*

class AiVisibilityTest {
    private val visibility = AiVisibility(setOf(AiHiddenItem.Guest(null, AiGuestKind.Qemu, 100)))
    private val shown = visibility.resources(parseAiPveResources(
        """{"data":[{"type":"node","node":"pve-1","status":"online"},
            {"type":"qemu","node":"pve-1","vmid":100,"name":"web"},{"type":"qemu","node":"pve-1","vmid":101,"name":"web-2"},
            {"type":"qemu","node":"pve-1","vmid":102,"name":"old web"},7]}""",
        skipMalformed = true,
    ))

    @Test fun visibleNamesStayReadableUnlessTheyNameAHiddenGuest() {
        assertEquals(listOf(101 to "web-2", 102 to Redact.MASK), shown.guests.map { it.vmid to it.name })
        assertEquals(1, shown.skippedRows)
    }

    @Test fun textHidesNumbersAndNamesButNotPercentages() {
        for (text in listOf("stop VM 100", "vm-100-disk-0", "0100", "web is down", "100 of 100%")) {
            assertEquals(Redact.MASK, visibility.mask(null, text), text)
        }
        for (text in listOf("status: 100% done", "VM 1001", "VM 101")) assertEquals(text, visibility.mask(null, text))
    }

    private fun hiding(name: String) = AiVisibility(setOf(AiHiddenItem.Guest(null, AiGuestKind.Qemu, 100))).also {
        it.resources(parseAiPveResources("""{"data":[{"type":"qemu","node":"pve-1","vmid":100,"name":"$name"}]}"""))
    }

    private fun task(type: String, subject: String?, status: String, outcome: AiTaskOutcome, remote: String? = null) =
        AiServerTask("upid", "pve-1", remote, type, subject, "root@pam", Instant.EPOCH, Instant.EPOCH, outcome, status)

    @Test fun aHiddenNameThatIsAnOrdinaryWordDoesNotHideOtherThings() {
        for (name in listOf("ok", "root", "pam", "job", "lab", "vzdump", "available", "dir")) {
            val hiding = hiding(name)
            assertTrue(hiding.task(task("vzdump", "", "OK", AiTaskOutcome.Succeeded)), name)
            assertTrue(hiding.task(task("vzdump", "", "job errors", AiTaskOutcome.Failed)), name)
            assertTrue(hiding.task(task("qmstart", "101", "job failed", AiTaskOutcome.Failed)), name)
            assertEquals("OK", hiding.status(null, AiTaskOutcome.Succeeded, "OK"))
        }
        assertEquals("available", hiding("lab").mask(null, "available"))
        assertEquals(Redact.MASK, hiding("lab").mask(null, "start\tlab\tnow"))
        assertFalse(hiding("lab").task(task("startall", "", "lab did not start", AiTaskOutcome.Failed)))
        assertFalse(hiding("lab").task(task("qmstart", "100", "OK", AiTaskOutcome.Succeeded)))
        val totals = AiStorageTotals(1, 0, 1, true, null, null, null, null)
        val row = AiStorageSummary("local", null, emptyList(), null, "dir", false, "available", null, null, null, null)
        assertEquals("dir" to "available", hiding("dir").storageText(AiStorageList(listOf(row), 0, 0, totals)).storages.single().let { it.type to it.status })
    }

    @Test fun datacenterTasksStayHiddenWhenTheirRemoteWasNotFullyListed() {
        val node = """{"type":"pve-node","node":"pve-1","status":"online"}"""
        val task = task("qmstart", "846317", "OK", AiTaskOutcome.Succeeded, "site-a")
        fun shown(body: String): Boolean {
            val visibility = AiVisibility(setOf(AiHiddenItem.Node("site-a", "pve-secret")))
            visibility.resources(parseAiPdmResources("""{"data":[$body]}""", skipMalformed = true))
            return visibility.task(task)
        }
        assertTrue(shown("""{"remote":"site-a","resources":[$node]}"""))
        for (body in listOf(
            "", """{"remote":"site-a","resources":null}""", """{"remote":"site-a"}""", """{"remote":"site-a","error":"down"}""",
            """{"remote":"site-a","resources":[$node,7]}""", """{"remote":"site-a","resources":[$node,$node]}""",
            """{"remote":"site-a","resources":[$node]},{"remote":"site-a","resources":[]}""",
        )) assertFalse(shown(body), body)
        assertFailsWith<AiParseException> { parseAiPdmResources("""{"data":[7]}""") }
    }

    @Test fun hiddenTasksLeaveNoCountButUnreadableRowsAreStillReported() {
        val hidden = """{"node":"pve-1","upid":"UPID:pve-1:00123456:00000010:693E9900:qmstart:100:root@pam:","starttime":100}"""
        assertEquals(AiTaskPage(emptyList(), 0, 0, false), parseAiTaskPage("""{"data":[$hidden]}""", "pve-1", false, visibility))
        assertEquals(1, parseAiTaskPage("""{"data":[$hidden,7,8]}""", "pve-1", false, visibility).skipped)
    }
}
