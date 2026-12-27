package local.ringleader.core.backups

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupStatusTest {
    private val now = Instant.parse("2026-12-26T10:00:00Z")
    private val vm = BackupGuest(BackupGuestKey("qemu", 101), "Mail", "node-a", false)
    private val template = vm.copy(key = BackupGuestKey("qemu", 102), template = true)
    private val job = BackupJob("daily", true, "06:00", now.plusSeconds(20 * 3600), "vault", null, null, BackupSelection.All(emptySet()))
    private val good = BackupRun(vm.key, vm.node, now.minusSeconds(3 * 3600), now.minusSeconds(2 * 3600), false)
    private val copies = BackupCopies(now, listOf(BackupCopy(vm.key, vm.node, "vault", good.started, 2000)))
    private val empty = BackupCopies(now, emptyList())
    private val overview = BackupOverview(
        now, BackupRead(listOf(vm, template)), BackupRead(listOf(job)), BackupRead(emptySet()),
        BackupRead(listOf(good)), now.minusSeconds(35 * 86400L), mapOf(vm.node to BackupRead(ZoneId.of("UTC"))),
    )

    private fun row(view: BackupOverview = overview, scan: BackupCopies? = copies) = assessBackups(view, scan, now).single()

    @Test fun currentRunAndCopyProtectGuestAndLeaveTemplateApart() {
        assertEquals(BackupState.Protected, row().state)
        assertEquals(copies.copies.single(), row().copy)
        assertEquals(BackupState.AtRisk, row(scan = empty).state)
        assertEquals(BackupState.AtRisk, row(scan = copies.copy(copies = copies.copies.map { it.copy(storage = "wrong") })).state)
        val corrupt = copies.copy(copies = copies.copies.map { it.copy(failedVerification = true) })
        assertEquals(BackupState.AtRisk, row(scan = corrupt).state)
    }

    @Test fun latestFailedOrOverdueIsAtRisk() {
        val failure = good.copy(failed = true, started = now.minusSeconds(61), finished = now.minusSeconds(1))
        assertEquals(BackupState.AtRisk, row(overview.copy(history = BackupRead(listOf(good, failure)))).state)
        val earlyFailure = failure.copy(key = failure.key.copy(kind = ""))
        assertEquals(BackupState.AtRisk, row(overview.copy(history = BackupRead(listOf(good, earlyFailure)))).state)
        val yesterday = good.copy(started = now.minusSeconds(86400), finished = now.minusSeconds(86370))
        assertEquals(BackupState.AtRisk, row(overview.copy(history = BackupRead(listOf(yesterday)))).state)
        assertEquals(BackupState.AtRisk, row(overview.copy(history = BackupRead(emptyList()))).state)
        val overlap = failure.copy(started = good.started.minusSeconds(1))
        assertEquals(BackupState.Unknown, row(overview.copy(history = BackupRead(listOf(good, overlap)))).state)
    }

    @Test fun unscheduledStatesDescribeWhatTheAppSees() {
        val none = overview.copy(jobs = BackupRead(emptyList()), uncovered = BackupRead(setOf(vm.key)), history = BackupRead(emptyList()))
        assertEquals(BackupState.NotCovered, row(none, empty).state)
        assertContains(row(none, empty).reason, "RingMASTER sees")
        assertEquals(BackupState.AtRisk, row(none).state)
        val old = copies.copy(copies = copies.copies.map { it.copy(created = now.minusSeconds(8 * 86400L)) })
        assertContains(row(none, old).reason, "seven days")
        val disabled = overview.copy(jobs = BackupRead(listOf(job.copy(enabled = false))), history = BackupRead(emptyList()))
        assertEquals(BackupState.NotCovered, row(disabled, empty).state)
    }

    @Test fun missingInputsNeverProtectAGuest() {
        val pool = job.copy(selection = BackupSelection.Pool("pool", BackupRead(problem = BackupProblem.Refused)))
        val unsupported = job.copy(schedule = "2026-12-29 02:00")
        val cases = listOf(
            overview.copy(guests = BackupRead(listOf(vm), BackupProblem.Unreadable)),
            overview.copy(guests = BackupRead(listOf(vm.copy(template = null)))),
            overview.copy(jobs = BackupRead()), overview.copy(jobs = BackupRead(problem = BackupProblem.Refused)),
            overview.copy(uncovered = BackupRead()), overview.copy(uncovered = BackupRead(problem = BackupProblem.Unsupported)),
            overview.copy(uncovered = BackupRead(setOf(vm.key))),
            overview.copy(history = BackupRead()), overview.copy(history = BackupRead(listOf(good), BackupProblem.Incomplete)),
            overview.copy(history = BackupRead(listOf(good.copy(finished = now.plusSeconds(1))))),
            overview.copy(zones = emptyMap()), overview.copy(zones = mapOf(vm.node to BackupRead(problem = BackupProblem.Refused))),
            overview.copy(jobs = BackupRead(listOf(pool))), overview.copy(jobs = BackupRead(listOf(job.copy(schedule = null)))),
            overview.copy(jobs = BackupRead(listOf(unsupported))), overview.copy(readAt = now.minusSeconds(901)),
            overview.copy(history = BackupRead(emptyList()), historySince = now.minusSeconds(30)),
        )
        cases.forEach { assertEquals(BackupState.Unknown, row(it).state, it.toString()) }
        assertTrue(assessBackups(overview.copy(guests = BackupRead()), copies, now).isEmpty())
        assertContains(row(scan = null).reason, BackupProblem.NotChecked.text)
        for (problem in BackupProblem.entries) {
            assertEquals(BackupState.Unknown, row(scan = copies.copy(problem = problem)).state)
            assertContains(row(scan = copies.copy(problem = problem)).reason, problem.text)
        }
        assertContains(row(scan = copies.copy(readAt = now.minusSeconds(901))).reason, BackupProblem.Stale.text)
        assertContains(row(scan = empty.copy(restrictedGuests = setOf(vm.key))).reason, BackupProblem.Refused.text)
    }

    @Test fun selectionHonorsGuestListsExclusionsPoolsAndNode() {
        assertTrue(job.covers(vm) == true)
        assertFalse(job.copy(node = "node-b").covers(vm) == true)
        assertEquals(false, job.copy(selection = BackupSelection.All(setOf(101))).covers(vm))
        assertEquals(true, job.copy(selection = BackupSelection.Guests(setOf(101, 105))).covers(vm))
        assertEquals(true, job.copy(selection = BackupSelection.Pool("pool", BackupRead(setOf(vm.key)))).covers(vm))
        assertEquals(false, job.copy(selection = BackupSelection.Pool("pool", BackupRead(emptySet()))).covers(vm))
        assertNull(job.copy(selection = BackupSelection.Pool("pool", BackupRead())).covers(vm))
    }

    @Test fun calendarUsesNodeTimeAndDeclinesFormsItCannotInterpret() {
        assertEquals(Instant.parse("2026-12-25T21:30:00Z"), previousBackupSlot("mon..fri 21:30", ZoneId.of("UTC"), now))
        assertEquals(Instant.parse("2026-12-26T08:30:00Z"), previousBackupSlot("02:30", ZoneId.of("America/Chicago"), now))
        assertEquals(Instant.parse("2026-12-26T09:55:00Z"), previousBackupSlot("*:15,55", ZoneId.of("UTC"), now))
        assertNull(previousBackupSlot("*/20", ZoneId.of("UTC"), now))
        assertNull(previousBackupSlot("25:00", ZoneId.of("UTC"), now))
        assertNull(previousBackupSlot("02:30", ZoneId.of("America/Chicago"), Instant.parse("2026-03-08T10:00:00Z")))
    }
}
