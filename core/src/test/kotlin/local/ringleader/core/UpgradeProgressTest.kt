package local.ringleader.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpgradeProgressTest {
    private val esc = "\u001b"
    private val head = "Reading package lists... Done\r\nBuilding dependency tree... Done\r\n" +
        "3 upgraded, 1 newly installed, 0 to remove and 0 not upgraded.\r\n"
    private val ask = "Do you want to continue? [Y/n] "
    private val packages = "Get:1 http://deb.debian.org/debian trixie/main amd64 curl amd64 8.14 [269 kB]\r\n" +
        "\r0% [Working]\rGet:2 http://download.proxmox.com/debian/pve trixie/x amd64 pve-manager all 9.2.23 [3 MB]\r\nFetched 4 MB in 1s\r\n" +
        "Preparing to unpack .../curl_8.14_amd64.deb ...\r\nUnpacking curl (8.14) over (8.13) ...\r\n" +
        "Setting up curl (8.14) ...\r\n$esc[1mSetting up pve-manager (9.2.23) ...$esc[0m\r\nSetting up libssl3:amd64 (3.5) ...\r\n" +
        "Processing triggers for man-db (2.13.1-1) ...\r\n"
    private val tail = "\r\nYour System is up-to-date\r\n\r\nSeems you installed a kernel update - Please consider rebooting\r\n" +
        "this node to activate the new kernel.\r\n\r\nstarting shell\r\nroot@node-a:~# "

    private val notFully = "System not fully up to date (found 4 new packages)\r\n\r\nstarting shell\r\nroot@node-a:~# "

    private fun read(text: String) = UpgradeOutputReader().apply { feed(text) }.progress

    @Test fun aWholeUpgradeReadsTheSameInAnyChunks() {
        val text = head + ask + "Y\r\n" + packages + tail
        val whole = read(text)
        assertEquals(UpgradePhase.Done, whole.phase)
        assertEquals(4, whole.total)
        assertEquals(2, whole.downloaded)
        assertEquals(3, whole.configured)
        assertTrue(whole.rebootAdvised)
        assertNull(whole.question)
        for (seed in 0..20) {
            val random = Random(seed); val reader = UpgradeOutputReader(); var at = 0
            while (at < text.length) { val n = (at + 1 + random.nextInt(if (seed == 0) 1
                else 90)).coerceAtMost(text.length); reader.feed(text.substring(at, n)); at = n }
            assertEquals(whole, reader.progress, "seed $seed")
        }
    }

    @Test fun phasesFollowTheOutput() {
        val reader = UpgradeOutputReader()
        assertEquals(UpgradePhase.Preparing, reader.feed(head).phase)
        assertEquals(UpgradeQuestionKind.Proceed, reader.feed(ask).question?.kind)
        assertNull(reader.feed("Y\r\n").question)
        assertEquals(UpgradePhase.Downloading, reader.feed("Get:1 http://x y z\r\n").phase)
        assertEquals("curl", reader.feed("Unpacking curl:amd64 (8.14) over (8.13) ...\r\n").current)
        assertEquals(UpgradePhase.Finishing, reader.feed("Processing triggers for man-db (2.13) ...\r\n").phase)
        assertEquals(UpgradePhase.Installing, reader.feed("Setting up curl (8.14) ...\r\n").phase)
    }

    @Test fun theNewerSummaryIsRead() {
        val progress = read("Summary:\r\n  Upgrading: 38, Installing: 2, Removing: 1, Not Upgrading: 0\r\nContinue? [Y/n] ")
        assertEquals(40, progress.total)
        assertEquals(1, progress.removing)
        assertEquals(UpgradeQuestionKind.Proceed, progress.question?.kind)
    }

    @Test fun aConfigurationFileQuestionNamesItsFileAndComesBackAfterTheDifference() {
        val question = "*** sshd_config (Y/I/N/O/D/Z) [default=N] ? "
        val reader = UpgradeOutputReader()
        reader.feed(head + "Configuration file '/etc/ssh/sshd_config'\r\n ==> Modified (by you or by a script) since installation.\r\n$question")
        assertEquals("/etc/ssh/sshd_config", reader.progress.question?.file)
        reader.feed("D\r\n$esc[?1049h--- old\r\n+++ new\r\n:")
        assertTrue(reader.progress.needsTerminal)
        assertNull(reader.quiet().question)
        reader.feed("$esc[?1049l\r\n$question")
        assertFalse(reader.progress.needsTerminal)
        assertEquals(UpgradeQuestionKind.ConfigFile, reader.progress.question?.kind)
    }

    @Test fun abortAndErrorsEndAsFailed() {
        assertEquals(UpgradePhase.Failed, read(head + ask + "n\r\nAbort.\r\n\r\n$notFully").phase)
        val broken = read(head + "dpkg: error processing package curl (--configure):\r\nErrors were encountered while processing:\r\n curl\r\n" +
            "E: Sub-process /usr/bin/dpkg returned an error code (1)\r\n")
        assertEquals(3, broken.errors.size)
        assertFalse(broken.ended)
        assertEquals(UpgradePhase.Failed, read(head + "E: Unable to fetch some archives\r\nstarting shell\r\n").phase)
        assertTrue(read("W: Some index files failed\r\n").errors.isEmpty())
    }

    @Test fun packagesHeldBackAreNotAFailure() =
        assertEquals(UpgradePhase.Done, read(head + packages + "System not fully up to date (found 2 new packages)\r\n").phase)

    @Test fun anInterruptedUpdateIsNotAnUpdatedNode() {
        assertEquals(UpgradePhase.Failed, read(head + ask + "^C\r\n$notFully").phase)
        assertEquals(UpgradePhase.Failed, read(head + ask + "Y\r\nGet:1 http://x y z\r\n^C\r\n$notFully").phase)
        val nothing = "Reading package lists... Done\r\n0 upgraded, 0 newly installed, 0 to remove and 4 not upgraded.\r\n"
        assertEquals(UpgradePhase.Done, read(nothing + notFully).phase)
        assertEquals(UpgradePhase.Done, read("Your System is up-to-date\r\n\r\nstarting shell\r\n").phase)
    }

    @Test fun oldPackageListsAreSaidPlainly() {
        val old = read("\r\nYour package database is out of date. Please update that first.\r\n\r\nstarting shell\r\nroot@node-a:~# ")
        assertEquals(UpgradePhase.Failed, old.phase)
        assertTrue("three days" in old.errors.single())
    }

    @Test fun aShellOpenedFromAQuestionIsNotTheEnd() {
        val question = "*** sshd_config (Y/I/N/O/D/Z) [default=N] ? "
        val reader = UpgradeOutputReader()
        val first = reader.feed(head + "Unpacking curl (8.14) over (8.13) ...\r\n" + question).question
        reader.feed("Z\r\nType 'exit' when you're done.\r\nroot@node-a:/# ")
        assertTrue(reader.progress.shellOpen); assertFalse(reader.progress.ended); assertNull(reader.quiet().question)
        reader.feed("ls\r\nfile\r\nroot@node-a:/# exit\r\n")
        assertFalse(reader.progress.ended)
        val second = reader.feed(question).question
        assertFalse(reader.progress.shellOpen)
        assertEquals(first?.prompt, second?.prompt); assertTrue(first != second, "the same question asked again is a new one")
        reader.feed("N\r\nSetting up curl (8.14) ...\r\n\r\nYour System is up-to-date\r\n")
        assertEquals(UpgradePhase.Done, reader.progress.phase)
    }

    @Test fun silenceIsNeverTheEnd() {
        val reader = UpgradeOutputReader()
        reader.feed(head + packages)
        assertEquals(UpgradePhase.Finishing, reader.quiet().phase)
        assertNull(reader.progress.question)
    }

    @Test fun onlyALineThatWaitsBecomesAnUnknownQuestion() {
        fun quiet(text: String) = UpgradeOutputReader().apply { feed(head + text) }.quiet().question
        assertEquals("Restart services during package upgrades without asking? [yes/no]",
            quiet("Restart services during package upgrades without asking? [yes/no] ")?.prompt)
        assertEquals(UpgradeQuestionKind.Unknown, quiet("Press Enter to continue")?.kind)
        assertNull(quiet("Setting up curl (8.14)"))
        assertNull(quiet("\r12% [Connecting to deb.debian.org]"))
        assertNull(quiet("root@node-a:~# "))
        assertNull(quiet("some words"))
        val reader = UpgradeOutputReader()
        reader.feed(head + "Password:"); reader.quiet()
        assertEquals(UpgradeQuestionKind.Unknown, reader.feed(" x").question?.kind)
        assertNull(reader.feed("\r\nThanks\r\n").question)
    }

    @Test fun aDrawnDialogNeedsTheTerminalUntilTheLogReturns() {
        val reader = UpgradeOutputReader()
        reader.feed(head + (1..12).joinToString("") { "$esc[$it;4H| text |" })
        assertTrue(reader.progress.needsTerminal)
        reader.feed("\r\nSetting up curl (8.14) ...\r\nSetting up")
        assertFalse(reader.progress.needsTerminal)
    }

    @Test fun aShellBeforeAptIsNotTheEndAndNothingChangesAfterIt() {
        assertEquals(UpgradePhase.Preparing, read("root@node-a:~# ").phase)
        val reader = UpgradeOutputReader()
        reader.feed(head + packages + tail)
        val end = reader.progress
        reader.feed("apt update\r\nE: failed\r\nSetting up other (1) ...\r\nContinue? [Y/n] ")
        assertEquals(end, reader.progress)
    }

    @Test fun wordsInsideOtherLinesDoNotCountAndLongLinesAreBounded() {
        val reader = UpgradeOutputReader()
        reader.feed(head + "  * Fix: Setting up curl (8.14) twice\r\n note: E: nothing\r\n")
        assertEquals(UpgradePhase.Preparing, reader.progress.phase)
        assertTrue(reader.progress.errors.isEmpty())
        reader.feed("x".repeat(5_000_000)); reader.feed("\r\nSetting up curl (8.14) ...\r\n")
        assertEquals(1, reader.progress.configured)
    }

    @Test fun aRunJoinsSplitCharactersAndAsksOnlyAfterSilence() {
        var now = 0L
        val run = UpgradeRun { now }
        val bytes = (head + "Überschreiben? ").toByteArray()
        val at = head.length + 1
        run.accept(bytes.copyOf(at)); run.accept(bytes.copyOfRange(at, bytes.size))
        run.tick(); assertNull(run.progress.value.question)
        now = 5_000_000_000L
        run.tick(); assertEquals("Überschreiben?", run.progress.value.question?.prompt)
    }
}
