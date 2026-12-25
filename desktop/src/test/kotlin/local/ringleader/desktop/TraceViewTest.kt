package local.ringleader.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceViewTest {
    @Test fun traceViewFollowsWeb() {
        assertFalse(AppHost(true).traceView)
        assertTrue(DesktopAppHost().traceView)
    }

    @Test fun pagesForHidesTheHoodInTheBrowser() {
        assertEquals(ringPages, pagesFor(DesktopAppHost()))
        assertFalse("Under the Hood" in pagesFor(AppHost(true)))
        assertTrue("Metrics" in pagesFor(AppHost(true)))
    }

    /** The key handler asks shortcutPage and the rail prints shortcutHint: both keep the numbers from before Metrics. */
    @Test fun everyNumberOpensThePageItAlwaysDid() {
        val before = listOf("Desk", "Fleet", "Storage", "Activity", "Scan", "Radios", "VPN", "Tools", "Under the Hood")
        assertEquals(before, (1..9).map { shortcutPage(it, DesktopAppHost()) })
        assertEquals(before.dropLast(1) + null, (1..9).map { shortcutPage(it, AppHost(true)) })
        // A key that is no number arrives as 0.
        assertNull(shortcutPage(0, DesktopAppHost()))
        for (host in listOf(DesktopAppHost(), AppHost(true))) for (page in railPagesFor(host, watcher = true)) {
            val number = (1..9).firstOrNull { shortcutPage(it, host) == page }
            assertEquals(if (page == "Metrics") "Ctrl M" else number?.let { "Ctrl $it" }, shortcutHint(page), page)
        }
    }
}
