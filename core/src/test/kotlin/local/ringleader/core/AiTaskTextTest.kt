package local.ringleader.core

import kotlin.test.*

class AiTaskTextTest {
    private val secret = "11111111-2222-4333-8444-555555555555"

    private val opening = "INFO: starting new backup job: vzdump --all 1"
    private fun parse(vararg lines: String) = parseAiBackupJobLog(listOf(opening) + lines)

    @Test fun jobLogCountsOutcomesOnlyWhenTheWholeLogAgrees() {
        val good = parse(
            "INFO: skip external VMs: 200", "INFO: Starting Backup of VM 100 (qemu)", "INFO: status: 10%",
            "INFO: Finished Backup of VM 100 (00:01:02)", "INFO: Starting Backup of VM 101 (lxc)", "ERROR: Backup of VM 101 failed -",
            "ERROR: Backup of VM 102 failed - Cannot execute a backup with stop mode", "INFO: Starting Backup of VM 103 (qemu)",
            "INFO: Finished Backup of VM 103 (00:00:09)", "INFO: Backup job finished with errors", "TASK ERROR: job errors",
        )
        assertTrue(good.ordered && !good.unfinished)
        assertEquals(AiBackupJobEnd.Errors, good.end)
        assertEquals(
            listOf(100 to AiGuestKind.Qemu, 101 to AiGuestKind.Lxc, 102 to null, 103 to AiGuestKind.Qemu),
            good.guests.map { it.vmid to it.kind },
        )
        assertEquals(listOf(false, true, true, false), good.guests.map { it.failed })
        val start = "INFO: Starting Backup of VM 100 (qemu)"
        val finish = "INFO: Finished Backup of VM 100 (00:00:01)"
        val close = "INFO: Backup job finished successfully"
        val bad = listOf(
            parse(start, "INFO: Finished Backup of VM 101 (00:00:01)"), parse(finish), parse(start, start), parse(start, close),
            parse(start, finish, "INFO: Starting Backup of VM 99999 (lxc)", "INFO: Finished Backup of VM 99999 (00:00:01)", finish),
            parse(start, finish, start), parse(start, finish, "INFO: Backup job finished with errors"),
            parse("ERROR: Backup of VM 100 failed - x", close), parse(start, finish, close, start),
            parse(opening), parseAiBackupJobLog(listOf(start, finish, close)), parseAiBackupJobLog(emptyList()),
        )
        for ((index, log) in bad.withIndex()) assertTrue(!log.ordered && log.guests.isEmpty(), "case $index")
        val stopped = parse(start, finish, "INFO: Starting Backup of VM 101 (lxc)")
        assertTrue(stopped.ordered && stopped.unfinished && stopped.end == AiBackupJobEnd.Missing)
        assertEquals(AiBackupJobEnd.Success, parse(close).end)
    }

    @Test fun serverTextHidesSecretsAndAddresses() {
        val samples = listOf(
            "task UPID:pve-1:00123456:00000010:693E9900:qmstart:100:planted@pam:", "PBS:backup@pbs:planted::planted",
            "mount cifs://admin:planted@10.0.0.5/planted", "GET https://planted:8006/api2/json", """{"password":"my\\"planted"}""",
            "run --password planted", "api_key=planted", "Authorization failed for Bearer planted.planted", "passphrase: planted",
            "api_key='planted words planted'", "run --password 'planted words planted' next", "run --password \"planted planted\"",
            "password=ab,planted", "ticket: planted1234", "token=planted", """{\"token\": \"planted planted\"}""", "client-secret = planted",
            "secret: planted", "client_secret: planted", "api_token: planted", "token: planted", "token => planted", "secret := planted",
            "password -> planted", "password->planted", "--password\tplanted", "Bearer\tplantedplanted", "pass=planted", "db_pass: planted",
            "access_key=planted", "password\u00a0=\u00a0planted", """{\\\"token\\\": \\\"planted planted\\\"}""",
            """{\"token\": \"my\\\"x planted\"}""", """{"token": "my\\"x planted"}""",
        )
        for (sample in samples) assertFalse("planted" in aiTaskText(sample, 160, secret).orEmpty(), sample)
        for (plain in listOf("INFO: Finished Backup of VM 100 (00:01:02)", "INFO: status: 12% (3.8 GiB of 32.0 GiB), duration 24",
            "ERROR: authentication ticket: expired", "token is expired", "no secret found", "bypass: yes", "invalid ticket: permission denied")) {
            assertEquals(plain, aiTaskText(plain, 160, secret))
        }
    }

    @Test fun secretsSplitOverLinesAreMasked() {
        val lines = listOf(
            "before", "x ${secret.take(20)}", "${secret.drop(20)} y", "password=", "planted", "plain",
            "-----BEGIN PRIVATE KEY-----", "planted", "-----END PRIVATE KEY-----", "after",
        )
        val clean = aiTaskLogText(lines, 160, secret)
        assertEquals(lines.size, clean.size)
        assertEquals(listOf("before", "plain", "after"), listOf(clean[0], clean[5], clean[9]))
        for (index in listOf(1, 2, 4, 6, 7, 8)) assertEquals(Redact.MASK, clean[index])
        val quoted = aiTaskLogText(listOf("password=\"planted", "planted", "planted\" then", "plain"), 160, secret)
        assertTrue(quoted.none { "planted" in it }, quoted.toString())
        assertTrue(quoted[2].endsWith("then"))
        assertEquals("plain", quoted[3])
        val stray = aiTaskLogText(listOf("password='x") + List(40) { "line $it" }, 160, secret)
        assertEquals("line 39", stray.last())
        assertEquals(listOf(Redact.MASK, Redact.MASK, "ok"), aiTaskLogText(listOf("planted", "-----END RSA PRIVATE KEY-----", "ok"), 160, secret))
    }

    @Test fun aValueOnTheNextLineIsMaskedButAMessageIsNot() {
        fun clean(vararg lines: String) = aiTaskLogText(lines.toList(), 160, secret)
        for (label in listOf("secret:", "client_secret:", "api_token:", "ticket:", "token =>", "pass=")) {
            assertEquals(listOf(Redact.MASK, "plain"), clean(label, "planted", "plain").drop(1), label)
            assertEquals(listOf("", Redact.MASK, "plain"), clean(label, "", "planted", "plain").drop(1), label)
        }
        assertEquals(listOf("INFO: going on", "plain"), clean("invalid ticket:", "INFO: going on", "plain").drop(1))
        assertEquals(Redact.MASK, aiTaskText("x ${secret.take(9)}\n${secret.drop(9)}", 160, secret))
    }

    @Test fun longLinesAreCleanedQuickly() {
        for (line in listOf("a-".repeat(400) + "A".repeat(400), "token-".repeat(170), "password ".repeat(110), "password=".repeat(4_000))) {
            val started = System.nanoTime()
            aiTaskLogText(List(400) { line }, 160, secret)
            val took = (System.nanoTime() - started) / 1_000_000
            assertTrue(took < 5_000, "${line.take(12)} took $took ms")
            println("${line.take(12)}: $took ms")
        }
    }
}
