package local.ringleader.core.guesthelper

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The installer's last lines out of a terminal, however it broke and coloured them, and never half of them. */
class InstallerResultTest {
    private val pin = "0123456789abcdef".repeat(4)
    private val token = "0A1B2-C3D4E-F5G6H-7J8K9-MNPQR"
    private val line = "RINGMASTER-ENGINE-PAIRING version=0.3.0 port=8696 sha256=$pin token=$token"
    private val ready = "RINGMASTER-ENGINE-READY version=0.3.0 port=8696 sha256=$pin"
    private val addresses = "RINGMASTER-ENGINE-ADDRESSES 192.0.2.7 198.51.100.20 fd00::5"

    /** As a terminal of [width] columns shows it. */
    private fun wrapped(text: String, width: Int, end: String = "\n") = text.lines().joinToString(end) { it.chunked(width).joinToString(end) }
    private fun check(text: CharSequence, about: String = "") {
        val found = assertNotNull(findInstallerResult(text), about)
        assertEquals(listOf("0.3.0", 8696, pin, token), listOf(found.version, found.port, found.fingerprint, found.token?.concatToString()), about)
    }

    @Test fun aPlainResultIsRead() {
        check("root@node-a:~# ( set -e; … )\r\nplan\r\n$line\r\n$addresses \r\nroot@node-a:~# ")
        check(line)
        val found = findInstallerResult("$line\n$addresses\n")!!
        assertEquals(listOf("192.0.2.7", "198.51.100.20", "fd00::5"), found.addresses)
        assertFalse(token in found.toString())
    }

    @Test fun everyWidthOfTheTerminalGivesTheSame() {
        for (width in 20..200) {
            check(wrapped("plan\n$line\n$addresses\nroot@node-a:~# ", width), "$width")
            check(wrapped("plan\n$line\n$addresses\nroot@node-a:~# ", width, "\r\n"), "$width")
            // A screen copied as rows filled up with spaces.
            check(wrapped("plan\n$line\n$addresses", width).lines().joinToString("\n") { it.padEnd(width) }, "$width padded")
        }
    }

    @Test fun coloursTitlesAndCursorCodesAreTakenOut() {
        val title = "\u001b]0;root@node-a: ~\u0007"
        check("$title\u001b[1;32mroot@node-a\u001b[0m:~# x\r\n\u001b[?2004l\u001b[32m$line\u001b[0m\r\n\u001b(B\u001b[m$addresses\r\n$title")
        check("\u001b]0;t\u001b\\" + line.replace(" ", "\u001b[0m \u001b[1m") + "\u009b0m\u001b=")
    }

    @Test fun aLineThatIsNotCompleteIsNeverTaken() {
        for (cut in 0 until line.length) assertNull(findInstallerResult("plan\n" + line.take(cut)), "$cut")
        assertNull(findInstallerResult(line.dropLast(2) + "\nroot@node-a:~#"))
        assertNull(findInstallerResult(line.dropLast(2) + "\n$addresses"), "the next line does not fill it up")
        assertNull(findInstallerResult(line + "X"))
        for (cut in 0 until ready.length) assertNull(findInstallerResult(ready.take(cut)), "$cut")
        assertNull(findInstallerResult(ready + "0"))
        assertNull(findInstallerResult(ready.replace("READY", "PAIRING")), "a pairing line without its token")
    }

    @Test fun theLastResultCountsEvenWhenItIsNotComplete() {
        val older = line.replace(token, "ZZZZZ-ZZZZZ-ZZZZZ-ZZZZZ-ZZZZZ")
        check("$older\n…\n$line\n")
        assertNull(findInstallerResult("$older\nagain\n${line.take(60)}"), "the older token may not be valid any more")
    }

    @Test fun anUpgradeHasNoToken() {
        val found = findInstallerResult("$ready\n$addresses")!!
        assertNull(found.token)
        assertEquals(pin, found.fingerprint)
    }

    @Test fun otherTextIsNotAResult() {
        for (text in listOf("", "RingMASTER Engine was not installed: run this as root.", "echo $line", "x$line", line.lowercase(),
            line.replace("8696", "99999"),
            line.replace("0.3.0", "0.3;0"), line.replace("0A1B2", "0A1BU"), line.replace(pin, pin.uppercase()))) {
            assertNull(findInstallerResult(text), text)
        }
        assertNull(findInstallerResult(line + "\n" + "x".repeat(70_000)), "only the end of a long text is looked at")
        check("x".repeat(200_000) + "\n" + line)
    }

    @Test fun halfAnAddressIsLeftOut() {
        // 80 columns: the row ends inside the last address, which would look like 198.51.100.2.
        val long = "RINGMASTER-ENGINE-ADDRESSES " + "192.0.2.7 192.0.2.8 192.0.2.9 192.0.2.10 198.51.100.200"
        val width = long.length - 2
        val found = findInstallerResult(wrapped("$line\n$long", width))!!
        assertEquals(listOf("192.0.2.7", "192.0.2.8", "192.0.2.9", "192.0.2.10"), found.addresses)
        assertEquals(5, findInstallerResult(wrapped("$line\n$long", 90))!!.addresses.size)
    }

    @Test fun onlyRealAddressesAreTaken() {
        val hostile = "RINGMASTER-ENGINE-ADDRESSES evil.example 192.0.2.7 1.2.3 999.1.1.1 ::1 fe80::1 127.0.0.1 169.254.1.1 a:b;c fd00::zz fd00::5"
        assertEquals(listOf("192.0.2.7", "fd00::5"), findInstallerResult("$line\n$hostile")!!.addresses)
        assertEquals(listOf("192.0.2.7", "fd00::5"), parseInstallerOutput("$line\n$hostile")!!.addresses)
        for (good in listOf("0.0.0.0", "255.255.255.255", "2001:db8::1", "::ffff:192.0.2.1")) assertTrue(isAddress(good), good)
        for (bad in listOf("", "1.2.3.4.5", "1.2.3.4.", "256.1.1.1", "localhost", "a.b", ":", "1:2", "::1%eth0", "[::1]")) assertFalse(isAddress(bad), bad)
    }

    @Test fun anAddressThatCannotBeTheOtherSystemsIsLeftOut() {
        val here = listOf("127.0.0.1", "127.9.9.9", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "0:0:0:0:0:ffff:7f00:1", "::127.0.0.1", "0.0.0.0",
            "0.1.2.3", "::", "::ffff:0.0.0.0", "169.254.1.1", "::ffff:169.254.1.1", "fe80::1", "FEBF::1", "224.0.0.1", "239.1.1.1", "ff02::1",
            "::ffff:224.0.0.1", "255.255.255.255", "example.com", "")
        for (bad in here) assertFalse(isReachableAddress(bad), bad)
        for (good in listOf("192.0.2.7", "10.0.0.1", "100.64.0.1", "fd00::5", "2001:db8::1", "::ffff:192.0.2.1")) assertTrue(isReachableAddress(good), good)
        assertEquals(listOf("192.0.2.7", "fd00::5"), preferredAddresses(here + "fd00::5" + "192.0.2.7"))
        val row = "RINGMASTER-ENGINE-ADDRESSES ::ffff:127.0.0.1 0:0:0:0:0:0:0:1 192.0.2.7"
        assertEquals(listOf("192.0.2.7"), findInstallerResult("$line\n$row")!!.addresses)
    }

    @Test fun wholeResultsAreCounted() {
        assertEquals(0, findInstallerResults("root@node-a:~# ").count)
        for (width in listOf(40, 80, 200)) {
            val twice = findInstallerResults(wrapped("$line\n$addresses\nagain\n$ready\n$addresses", width))
            assertEquals(2, twice.count, "$width")
            assertNull(assertNotNull(twice.last).token, "the last one")
        }
        val cut = findInstallerResults("$line\nagain\n${line.take(60)}")
        assertEquals(1, cut.count)
        assertNull(cut.last, "the newest is not complete")
        val found = findInstallerResults(line)
        found.wipe()
        assertTrue(found.last!!.token!!.all { it == Char(0) })
    }

    @Test fun aPastedLineMayHaveTextAroundItButNotMuch() {
        assertEquals(token, parsePairingLine("  \n$line  ")!!.token?.concatToString())
        assertEquals(token, parsePairingLine(wrapped("Pairing token\n  $token\n$line\n$addresses\nroot@node-a:~#", 80))!!.token?.concatToString())
        assertNull(parsePairingLine(line + " ".repeat(5000)))
        assertNull(parsePairingLine(token))
    }

    @Test fun theTextItselfIsLeftToTheCaller() {
        val chars = line.toCharArray()
        val found = findInstallerResult(java.nio.CharBuffer.wrap(chars))!!
        assertContentEquals(line.toCharArray(), chars)
        found.token!!.fill(Char(0))
        assertEquals(token, findInstallerResult(line)!!.token?.concatToString(), "each call gives its own copy")
    }
}
