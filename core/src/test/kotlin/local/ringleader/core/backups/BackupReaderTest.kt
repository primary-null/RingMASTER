package local.ringleader.core.backups

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.ringleader.core.AiServerTask
import local.ringleader.core.AiTaskOutcome
import local.ringleader.core.AnswerRefusedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BackupReaderTest {
    private val now = Instant.parse("2026-12-26T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val resources = """{"data":[
        {"type":"node","node":"node-a","status":"online"},{"type":"node","node":"node-b","status":"online"},
        {"type":"qemu","vmid":101,"node":"node-a","name":"mail.example.test","template":0}
    ]}"""
    private val stores = """{"data":[
        {"storage":"local","content":"backup","shared":0},
        {"storage":"vault","content":"backup","shared":1},
        {"storage":"disabled","content":"backup","disable":1},
        {"storage":"volumes","content":"images"}
    ]}"""

    @Test fun onlyExplicitScanReadsStorageAndSharedTargetsAreVisitedOnce() = runTest {
        val requests = mutableListOf<String>()
        val reader = BackupReader({ path ->
            requests += path
            when {
                path.endsWith("/cluster/resources") -> resources
                path.endsWith("/cluster/backup") -> """{"data":[{"id":"pool-daily","pool":"ops","schedule":"06:00","storage":"vault"}]}"""
                path.endsWith("/included_volumes") -> """{"data":{"children":[{"id":101,"type":"qemu"}]}}"""
                path.endsWith("/not-backed-up") -> """{"data":[]}"""
                path.endsWith("/time") -> """{"data":{"timezone":"UTC","time":${now.epochSecond}}}"""
                path.contains("permissions?") -> """{"data":{"/nodes/node-a":{"Sys.Audit":1},"/nodes/node-b":{"Sys.Audit":1}}}"""
                path.endsWith("/access/permissions") -> """{"data":{"/":{"Datastore.Allocate":1}}}"""
                path.contains("/tasks?") -> """{"data":[]}"""
                path.endsWith("/json/storage") -> stores
                path.endsWith("/content?content=backup") -> """{"data":[]}"""
                else -> error("Unexpected route $path")
            }
        }, clock)
        val overview = reader.overview()
        assertTrue(overview.jobs.value!!.single().covers(overview.guests.value!!.single()) == true)
        assertNull(overview.history.problem)
        assertEquals(ZoneOffset.UTC, overview.zones["node-a"]?.value?.normalized())
        assertFalse(requests.any { "/storage" in it })
        val progress = mutableListOf<BackupScanProgress>()
        assertNull(reader.scan { progress.add(it) }.problem)
        assertEquals(listOf("local" to "node-a", "local" to "node-b", "vault" to "node-a"), progress.map { it.storage to it.node })
        assertEquals(listOf(0, 1, 2), progress.map { it.checked })
        assertTrue(progress.all { it.total == 3 })
        assertEquals(3, requests.count { it.endsWith("/content?content=backup") })
    }

    @Test fun cancelStopsBeforeAnotherStorageIsContacted() = runTest {
        var content = 0
        val reader = BackupReader({ path ->
            when {
                path.endsWith("/cluster/resources") -> resources
                path.endsWith("/json/storage") -> stores
                path.endsWith("/access/permissions") -> """{"data":{"/":{"Datastore.Allocate":1}}}"""
                path.endsWith("/content?content=backup") -> { content++; awaitCancellation() }
                else -> error("Unexpected route $path")
            }
        }, clock)
        val scan = launch { reader.scan() }
        runCurrent()
        scan.cancel()
        scan.join()
        assertEquals(1, content)
    }

    @Test fun hostileRowsAndLogsDoNotBecomeSuccessEvidence() {
        val badNode = backupData("""{"data":{"type":"qemu","vmid":101,"node":"../../node-b"}}""")
        val badJob = backupData("""{"data":{"id":"../../pool","all":1,"enabled":1}}""")
        val badFlag = backupData("""{"data":{"id":"pool","all":1,"enabled":{"value":1}}}""")
        assertNull(parseBackupGuest(badNode))
        assertNull(parseBackupJob(badJob))
        assertNull(parseBackupJob(badFlag))
        val exclude = parseBackupJob(backupData("""{"data":{"id":"exclude","all":1,"exclude":"101,102","prune-backups":{"keep-last":3}}}"""))!!
        assertEquals(BackupSelection.All(setOf(101, 102)), exclude.selection)
        assertEquals("3 last", exclude.retention)
        val target = BackupTarget("vault", "node-a")
        val file = """{"data":{"volid":"vault:backup/vm/101/2026-12-24T01:00:00Z","vmid":101,"ctime":1798074000,"approximate-size":4096}}"""
        assertTrue(parseBackupCopy(backupData(file), target, now)!!.approximateSize)
        assertNull(parseBackupCopy(backupData(file.replace("vmid\":101", "vmid\":102")), target, now))
        assertNull(parseBackupCopy(backupData(file.replace("1798074000", "9999999999")), target, now))
        assertFailsWith<AnswerRefusedException> { backupRows("[".repeat(65)) }
        val task = AiServerTask("unused", "node-a", null, "vzdump", "101", "backup@pve", now.minusSeconds(30), now,
            AiTaskOutcome.Succeeded, "OK")
        val good = listOf(
            "INFO: starting new backup job: vzdump 101",
            "INFO: Starting Backup of VM 101 (qemu)",
            "INFO: Finished Backup of VM 101 (00:00:20)",
            "INFO: Backup job finished successfully",
        )
        assertEquals(false, backupRunsFromLog(task, now, good).single().failed)
        assertFailsWith<InvalidBackupData> { backupRunsFromLog(task, now, good.drop(1)) }
        assertFailsWith<InvalidBackupData> { backupRunsFromLog(task, now, good.dropLast(1)) }
        assertFailsWith<InvalidBackupData> { backupRunsFromLog(task, now, good.map { it.replace("101", "102") }) }
        assertFailsWith<InvalidBackupData> { backupRunsFromLog(task, now, good + good) }
        val earlyFailure = backupRunsFromLog(task.copy(outcome = AiTaskOutcome.Failed), now, listOf("TASK ERROR: stopped"))
        assertTrue(earlyFailure.single().failed)
    }
}
