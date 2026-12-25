package local.ringleader.desktop.metrics

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricTimeViewTest {
    @Test fun presetsClockTickPauseAndResumeLive() {
        var now = 1_700_000_000.0
        val view = MetricTimeView(MetricTimePreset.Min30) { now }
        assertTrue(view.live)
        assertEquals(MetricTimePreset.Min30, view.preset)
        assertEquals(now - 1800.0, view.from, 1e-6)
        assertEquals(now, view.to, 1e-6)

        // Clock moves forward while live -> window slides with it.
        now += 30.0
        view.tick()
        assertEquals(now, view.to, 1e-6)
        assertEquals(now - 1800.0, view.from, 1e-6)

        // Switching preset resets span and stays live.
        view.selectPreset(MetricTimePreset.Hour6)
        assertEquals(6 * 3600.0, view.span, 1e-6)
        assertTrue(view.live)

        // Pausing stops tick from moving the window.
        view.pauseLive()
        val frozenTo = view.to
        now += 120.0
        view.tick()
        assertEquals(frozenTo, view.to, 1e-6)

        // Resuming jumps back to now with the preset span.
        view.resumeLive()
        assertTrue(view.live)
        assertEquals(now, view.to, 1e-6)
        assertEquals(now - 6 * 3600.0, view.from, 1e-6)
    }

    @Test fun zoomStackPausesLiveAndUndoesInOrder() {
        var now = 10_000.0
        val view = MetricTimeView(MetricTimePreset.Hour1) { now }
        assertFalse(view.canZoomBack)

        assertTrue(view.zoomTo(7_000.0, 8_000.0))
        assertFalse(view.live, "zooming must pause live following")
        assertTrue(view.canZoomBack)
        assertEquals(1, view.zoomDepth)
        assertEquals(7_000.0, view.from, 1e-6)
        assertEquals(8_000.0, view.to, 1e-6)

        assertTrue(view.zoomAround(7_500.0, 0.5))
        assertEquals(2, view.zoomDepth)
        assertEquals(500.0, view.span, 1e-6)

        // Undo second zoom.
        assertTrue(view.zoomBack())
        assertEquals(1, view.zoomDepth)
        assertEquals(7_000.0, view.from, 1e-6)
        assertEquals(8_000.0, view.to, 1e-6)

        // Undo first zoom restores live mode and catches up to now.
        now = 10_060.0
        assertTrue(view.zoomBack())
        assertFalse(view.canZoomBack)
        assertTrue(view.live)
        assertEquals(10_060.0, view.to, 1e-6)
        assertFalse(view.zoomBack())
    }

    @Test fun panLimitsKeepWindowBetweenEarliestBoundAndNow() {
        val now = 10_000.0
        val view = MetricTimeView(MetricTimePreset.Min30) { now }
        view.earliestBound = 5_000.0

        // Pan backwards pauses live.
        view.panBy(-2_000.0)
        assertFalse(view.live)
        assertEquals(6_200.0, view.from, 1e-6)
        assertEquals(8_000.0, view.to, 1e-6)

        // Panning past earliestBound clamps cleanly.
        view.panBy(-9_000.0)
        assertEquals(5_000.0, view.from, 1e-6)
        assertEquals(6_800.0, view.to, 1e-6)

        // Panning into the future clamps at now.
        view.panBy(50_000.0)
        assertEquals(8_200.0, view.from, 1e-6)
        assertEquals(10_000.0, view.to, 1e-6)
    }

    @Test fun cursorHoverPinAndEscapeBehaviour() {
        val view = MetricTimeView(MetricTimePreset.Min15) { 5_000.0 }
        view.hoverCursor(4_500.0)
        assertEquals(4_500.0, view.cursor)
        assertFalse(view.cursorPinned)

        // Pin locks cursor against hover moves and exit clears.
        view.togglePin(4_500.0)
        assertTrue(view.cursorPinned)
        view.hoverCursor(4_800.0)
        assertEquals(4_500.0, view.cursor)
        view.clearHover()
        assertEquals(4_500.0, view.cursor)

        // Second click unpins and clears.
        view.togglePin(4_500.0)
        assertFalse(view.cursorPinned)
        assertNull(view.cursor)

        // Escape releases pinned cursor too.
        view.togglePin(4_600.0)
        view.releaseCursor()
        assertFalse(view.cursorPinned)
        assertNull(view.cursor)
    }

    @Test fun customDateTimeParsingAndValidation() {
        val utc = ZoneOffset.UTC
        val ok = validateCustomRange("2026-12-24 14:00", "2026-12-24 14:30", utc)
        assertTrue(ok.valid)
        assertNotNull(ok.from)
        assertEquals(1800.0, ok.to!! - ok.from!!, 1e-6)

        val reversed = validateCustomRange("2026-12-24 15:00", "2026-12-24 14:00", utc)
        assertFalse(reversed.valid)
        assertEquals("End must be after start", reversed.toError)

        val tooShort = validateCustomRange("2026-12-24 14:00:00", "2026-12-24 14:00:05", utc)
        assertFalse(tooShort.valid)
        assertNotNull(tooShort.toError)

        val bad = validateCustomRange("not-a-date", "2026-12-24 14:30", utc)
        assertFalse(bad.valid)
        assertNotNull(bad.fromError)

        // Round-trip format -> parse.
        val formatted = formatMetricDateTime(ok.from!!, utc)
        assertEquals("2026-12-24 14:00", formatted)
        assertEquals(ok.from, parseMetricDateTime(formatted, utc))
    }
}
