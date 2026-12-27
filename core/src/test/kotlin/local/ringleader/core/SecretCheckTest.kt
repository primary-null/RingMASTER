package local.ringleader.core

import kotlin.test.*

/** Every secret here is made up. The warnings describe a character; they never repeat the secret and never change it. */
class SecretCheckTest {
    @Test fun aSpaceAtAnEndIsNamedAndOneInsideIsNot() {
        assertEquals("The password ends with a space. Remove it if you didn't mean it.", secretPasteWarning("made-up "))
        assertEquals("The password starts with a space. Remove it if you didn't mean it.", secretPasteWarning(" made-up"))
        assertEquals("The password starts and ends with a space. Remove it if you didn't mean it.", secretPasteWarning(" made-up "))
        assertEquals("The token secret ends with a space. Remove it if you didn't mean it.", secretPasteWarning("made-up ", password = false))
        for (fine in listOf("", "made up words", "p%C3+&=;:/\\\"'", "pässwörd-日本", "emoji-\uD83D\uDE80")) assertNull(secretPasteWarning(fine), fine)
    }

    @Test fun hiddenCharactersAreNamedWherever() {
        val cases = mapOf(
            "\t" to "a tab", "\u00a0" to "a non-breaking space", "\u202f" to "a non-breaking space", "\u200b" to "an invisible character",
            "\u200d" to "an invisible character", "\ufeff" to "an invisible character", "\u202e" to "an invisible character",
            "\u0007" to "a control character", "\u0085" to "a control character", "\u2028" to "a control character", "\u3000" to "an unusual space",
            "\n" to "a line break", "\r\n" to "a line break",
        )
        for ((hidden, name) in cases) for (secret in listOf("${hidden}made-up", "made${hidden}up", "made-up$hidden")) {
            val warning = assertNotNull(secretPasteWarning(secret), name)
            assertTrue("contains $name." in warning, warning)
            assertFalse("made" in warning || hidden in warning, name)
        }
        assertEquals("The password ends with a space and contains a tab and an invisible character. Remove it if you didn't mean it.",
            secretPasteWarning("a\tb\u200b "))
    }

    /** A line break is refused before anything is sent, and the form says so instead of asking for a password that is there. */
    @Test fun aPastedLineBreakIsNamedByTheConnection() {
        fun refusal(id: String, secret: String, kind: String) =
            assertFailsWith<IllegalArgumentException> { Connection("https://example.test:8006", id, secret, "", kind) }.message.orEmpty()
        for (kind in listOf(DIRECT_PVE_KIND, PDM_KIND)) for (end in listOf("\n", "\r\n", "\r")) {
            assertTrue(refusal("root@pam", "made-up$end", kind).startsWith("The password contains a line break."))
            assertTrue(refusal("root@pam!t", "made-up$end", kind).startsWith("The token secret contains a line break."))
            assertFalse("made-up" in refusal("root@pam", "made-up$end", kind))
        }
        assertEquals("Enter the password.", refusal("root@pam", "\n", DIRECT_PVE_KIND))
        assertEquals("Enter the API token secret.", refusal("root@pam!t", " ", PDM_KIND))
        // Any other character is only pointed out: the value goes on exactly as it was entered.
        Connection("https://example.test:8006", "root@pam", " made-up\u00a0", "").use { c -> c.withSecret { assertEquals(" made-up\u00a0", it) } }
    }
}
