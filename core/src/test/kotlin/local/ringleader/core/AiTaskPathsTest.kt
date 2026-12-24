package local.ringleader.core

import kotlin.test.*

class AiTaskPathsTest {
    private val upid = "UPID:pve-1:00123456:00000010:693E9900:vzdump::root@pam!auditor:"

    @Test fun exactTaskRoutesAcceptOnlyValidatedPathsAndQueries() {
        val status = taskStatusPath("pve-1", upid)
        val log = taskLogPath("pve-1", upid, 123, 300)
        val list = aiPveTasksPath("pve-1", 1000, true, 100, false)
        val pve = listOf(status, log, list, aiNodeAuditPath("pve-1"), AI_BACKUP_SCHEDULE_PATH)
        assertTrue(pve.all(::isAiPveTaskReadPath))
        assertTrue(listOf(
            "$status?x=1", "$log&download=1", "$list&userfilter=root", log.replace("300", "1001"),
            status.replace("/pve-1/", "/pve-2/"), status.replace("vzdump", "%252f"),
            aiNodeAuditPath("../pve-1"), "$AI_BACKUP_SCHEDULE_PATH/", "/api2/json/cluster/backup",
        ).none(::isAiPveTaskReadPath))
        assertEquals("/api2/json/nodes/pve-1/tasks/<redacted>/log", aiTaskTracePath(log))
        val pdm = aiPdmTasksPath(1000, AiTaskFilters(node = "pve-1", remote = "site-a", vmid = 100, onlyFailed = true))
        assertTrue(isAiPdmTaskReadPath(pdm))
        assertTrue(listOf("$pdm&view=all", pdm.replace("site-a", "site..a"), pdm.replace("site-a", "%2fetc")).none(::isAiPdmTaskReadPath))
    }

    @Test fun taskRowsKeepValidSiblingsAndClassifyWarnings() {
        val json = """{"data":[null,{"node":"pve-1","upid":"$upid","starttime":"100","endtime":101,"status":"WARNINGS: 2"}]}"""
        val page = parseAiTaskPage(json, "pve-1", false)
        assertEquals(1, page.skipped)
        assertEquals(AiTaskOutcome.Warnings, page.rows.single().outcome)
        assertEquals(AiTaskOutcome.Unknown, aiTaskOutcome("unknown", true))
        assertEquals(AiTaskOutcome.Running, aiTaskOutcome("RUNNING", false))
        assertEquals(AiTaskOutcome.Unknown, aiTaskOutcome("RUNNING", true))
    }

    @Test fun logPageCountsMalformedAndMissingLinesButKeepsValidSiblings() {
        val json = """{"total":"10","data":[{"n":"8","t":"one"},null,{"n":8,"t":"duplicate"},{"n":10,"t":"last"}]}"""
        val page = parseAiLogPage(json, 7, 3)
        assertEquals(listOf(8 to "one", 10 to "last"), page.lines)
        assertEquals(2, page.skipped)
    }
}
