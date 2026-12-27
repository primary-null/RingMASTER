package local.ringleader.desktop

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val GRID = 24f
private const val FILL_ALPHA = 0.19f
private const val INV_SQRT2 = 0.70710677f

/**
 * Sidebar rail icons drawn on a 24-unit grid with a uniform stroke and a soft single-tint body fill.
 * In high contrast the soft fill is omitted so outlines stay sharp.
 */
internal fun DrawScope.railIcon(kind: String, c: Color) {
    val g = RailGrid(this, c, Appearance.palette.highContrast)
    when (kind) {
        "Desk" -> g.drawDesk()
        "Fleet" -> g.drawFleet()
        "Storage" -> g.drawStorage()
        "Metrics" -> g.drawMetrics()
        "Backups" -> g.drawBackups()
        "Site links" -> g.drawSiteLinks()
        "Firewall" -> g.drawFirewall()
        "Activity" -> g.drawActivity()
        "Scan" -> g.drawScan()
        "Radios" -> g.drawRadios()
        "VPN" -> g.drawVpn()
        "Tools" -> g.drawTools()
        "Under the Hood" -> g.drawUnderTheHood()
        "Schedules" -> g.drawSchedules()
        "Updates" -> g.drawUpdates()
        WATCHER_PAGE -> g.drawWatcher()
        "Notifications" -> g.drawNotifications()
        "Settings" -> g.drawSettings()
        "Collapse" -> g.drawChevron(left = true)
        "Expand" -> g.drawChevron(left = false)
    }
}

/** Maps 24-unit icon coordinates onto the target [DrawScope], centered in its square bounds. */
private class RailGrid(
    val scope: DrawScope,
    val c: Color,
    val highContrast: Boolean,
) {
    val side = scope.size.minDimension
    val u = side / GRID
    val ox = (scope.size.width - side) / 2f
    val oy = (scope.size.height - side) / 2f
    val fill: Color? = if (highContrast) null else c.copy(alpha = FILL_ALPHA)
    val stroke = Stroke(1.65f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val thin = Stroke(1.3f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)

    fun pt(x: Float, y: Float) = Offset(ox + x * u, oy + y * u)
    fun sz(w: Float, h: Float) = Size(w * u, h * u)
    fun r(v: Float) = v * u
    fun cr(v: Float) = CornerRadius(v * u, v * u)

    fun line(x1: Float, y1: Float, x2: Float, y2: Float, st: Stroke = stroke) {
        scope.drawLine(c, pt(x1, y1), pt(x2, y2), st.width, StrokeCap.Round)
    }

    fun dot(x: Float, y: Float, radius: Float) {
        scope.drawCircle(c, r(radius), pt(x, y))
    }

    fun ring(x: Float, y: Float, radius: Float, st: Stroke = stroke, color: Color = c) {
        scope.drawCircle(color, r(radius), pt(x, y), style = st)
    }

    fun roundBox(x: Float, y: Float, w: Float, h: Float, radius: Float, filled: Boolean = true, st: Stroke = stroke) {
        val topLeft = pt(x, y)
        val size = sz(w, h)
        val corner = cr(radius)
        if (filled && fill != null) scope.drawRoundRect(fill, topLeft, size, corner)
        scope.drawRoundRect(c, topLeft, size, corner, style = st)
    }

    fun path(block: PathBuilder.() -> Unit): Path = Path().also { PathBuilder(this, it).block() }
}

private class PathBuilder(private val g: RailGrid, private val p: Path) {
    fun move(x: Float, y: Float) = p.moveTo(g.ox + x * g.u, g.oy + y * g.u)
    fun line(x: Float, y: Float) = p.lineTo(g.ox + x * g.u, g.oy + y * g.u)
    fun quad(cx: Float, cy: Float, x: Float, y: Float) =
        p.quadraticTo(g.ox + cx * g.u, g.oy + cy * g.u, g.ox + x * g.u, g.oy + y * g.u)
    fun cubic(c1x: Float, c1y: Float, c2x: Float, c2y: Float, x: Float, y: Float) =
        p.cubicTo(g.ox + c1x * g.u, g.oy + c1y * g.u, g.ox + c2x * g.u, g.oy + c2y * g.u, g.ox + x * g.u, g.oy + y * g.u)
    fun close() = p.close()
}

/** Desk: industrial power plug with prongs, collar, housing and curved cord. */
private fun RailGrid.drawDesk() {
    val body = path {
        move(5.6f, 8.0f); line(18.4f, 8.0f); line(18.4f, 10.8f)
        cubic(18.4f, 14.2f, 15.8f, 16.4f, 12.0f, 16.4f)
        cubic(8.2f, 16.4f, 5.6f, 14.2f, 5.6f, 10.8f); close()
    }
    fill?.let { scope.drawPath(body, it) }
    line(8.8f, 2.6f, 8.8f, 8.0f)
    line(15.2f, 2.6f, 15.2f, 8.0f)
    line(4.4f, 8.0f, 19.6f, 8.0f)
    val shell = path {
        move(5.6f, 8.0f); line(5.6f, 10.8f)
        cubic(5.6f, 14.2f, 8.2f, 16.4f, 12.0f, 16.4f)
        cubic(15.8f, 16.4f, 18.4f, 14.2f, 18.4f, 10.8f); line(18.4f, 8.0f)
    }
    scope.drawPath(shell, c, style = stroke)
    line(10.2f, 16.4f, 13.8f, 16.4f)
    val cord = path {
        move(12.0f, 16.4f); line(12.0f, 18.4f)
        cubic(12.0f, 20.6f, 13.8f, 21.4f, 17.6f, 21.2f)
    }
    scope.drawPath(cord, c, style = stroke)
}

/** Fleet: two stacked rackmount server units with intake vents and status LEDs. */
private fun RailGrid.drawFleet() {
    for (top in listOf(2.6f, 13.8f)) {
        roundBox(2.5f, top, 19.0f, 7.6f, 2.0f)
        val mid = top + 3.8f
        line(6.0f, mid, 10.8f, mid, thin)
        dot(14.6f, mid, 1.0f)
        dot(18.2f, mid, 1.0f)
    }
}

/** Storage: vertical hard disk enclosure with platter, center spindle, label bar and LED. */
private fun RailGrid.drawStorage() {
    roundBox(4.6f, 2.2f, 14.8f, 19.6f, 2.4f)
    ring(12.0f, 9.6f, 4.5f, thin)
    dot(12.0f, 9.6f, 1.55f)
    line(7.8f, 18.0f, 13.2f, 18.0f, thin)
    dot(16.2f, 18.0f, 1.05f)
}

/** Backups: an archive box with a lid and an arrow going in. */
private fun RailGrid.drawBackups() {
    roundBox(2.6f, 3.0f, 18.8f, 5.0f, 1.4f)
    scope.drawPath(path { move(4.4f, 8.0f); line(4.4f, 19.4f); quad(4.4f, 21.0f, 6.0f, 21.0f)
        line(18.0f, 21.0f); quad(19.6f, 21.0f, 19.6f, 19.4f); line(19.6f, 8.0f) }, c, style = stroke)
    line(12.0f, 11.0f, 12.0f, 17.4f)
    scope.drawPath(path { move(9.2f, 14.8f); line(12.0f, 17.6f); line(14.8f, 14.8f) }, c, style = stroke)
}

/** Site links: three sites joined to one another. */
private fun RailGrid.drawSiteLinks() {
    roundBox(8.6f, 2.6f, 6.8f, 5.6f, 1.2f)
    roundBox(2.4f, 15.4f, 6.8f, 5.6f, 1.2f)
    roundBox(14.8f, 15.4f, 6.8f, 5.6f, 1.2f)
    line(9.8f, 8.4f, 6.6f, 15.0f, thin)
    line(14.2f, 8.4f, 17.4f, 15.0f, thin)
    line(9.6f, 18.2f, 14.4f, 18.2f, thin)
}

/** Firewall: a brick wall with staggered courses. */
private fun RailGrid.drawFirewall() {
    roundBox(2.6f, 4.0f, 18.8f, 16.0f, 1.6f)
    line(2.6f, 9.3f, 21.4f, 9.3f, thin)
    line(2.6f, 14.7f, 21.4f, 14.7f, thin)
    line(12.0f, 4.0f, 12.0f, 9.3f, thin)
    line(7.4f, 9.3f, 7.4f, 14.7f, thin)
    line(16.6f, 9.3f, 16.6f, 14.7f, thin)
    line(12.0f, 14.7f, 12.0f, 20.0f, thin)
}

/** Metrics: three rising chart bars inside an L-axis frame. */
private fun RailGrid.drawMetrics() {
    line(3.0f, 3.4f, 3.0f, 20.4f)
    line(3.0f, 20.4f, 21.0f, 20.4f)
    roundBox(6.0f, 13.2f, 3.4f, 5.2f, 0.8f)
    roundBox(11.4f, 9.2f, 3.4f, 9.2f, 0.8f)
    roundBox(16.8f, 5.0f, 3.4f, 13.4f, 0.8f)
}

/** Activity: live heartbeat pulse waveform with soft peak fills and a leading dot. */
private fun RailGrid.drawActivity() {
    val peakFill = if (highContrast) null else c.copy(alpha = 0.22f)
    if (peakFill != null) {
        scope.drawPath(path { move(5.6f, 12.6f); line(9.0f, 3.8f); line(12.2f, 12.6f); close() }, peakFill)
        scope.drawPath(path { move(12.2f, 12.6f); line(14.8f, 20.2f); line(17.6f, 12.6f); close() }, peakFill)
    }
    val wave = path {
        move(2.2f, 12.6f); line(5.6f, 12.6f); line(9.0f, 3.8f)
        line(14.8f, 20.2f); line(17.8f, 11.4f); line(21.4f, 11.4f)
    }
    scope.drawPath(wave, c, style = stroke)
    dot(21.4f, 11.4f, 1.4f)
}

/** Scan: radar scope with sweep wedge, arm, inner range ring and discovered blips. */
private fun RailGrid.drawScan() {
    fill?.let {
        scope.drawArc(it, startAngle = -90f, sweepAngle = 60f, useCenter = true, topLeft = pt(2.7f, 2.7f), size = sz(18.6f, 18.6f))
    }
    ring(12.0f, 12.0f, 9.3f)
    val innerColor = if (highContrast) c else c.copy(alpha = 0.65f)
    ring(12.0f, 12.0f, 4.8f, Stroke(1.2f * u, cap = StrokeCap.Round), innerColor)
    line(12.0f, 12.0f, 19.8f, 7.5f)
    dot(12.0f, 12.0f, 1.35f)
    dot(15.1f, 6.1f, 1.2f)
    dot(7.1f, 15.5f, 1.15f)
}

/** Radios: A-frame broadcast mast with emitter head and dual radio wave arcs. */
private fun RailGrid.drawRadios() {
    fill?.let {
        scope.drawPath(path { move(12.0f, 10.6f); line(8.2f, 21.0f); line(15.8f, 21.0f); close() }, it)
    }
    scope.drawPath(path { move(8.2f, 21.0f); line(12.0f, 10.6f); line(15.8f, 21.0f) }, c, style = stroke)
    line(9.6f, 17.6f, 14.4f, 17.6f, thin)
    dot(12.0f, 8.2f, 1.65f)
    for ((radius, span) in listOf(4.5f to 84f, 8.1f to 82f)) {
        val box = pt(12.0f - radius, 8.2f - radius)
        val dim = sz(radius * 2f, radius * 2f)
        scope.drawArc(c, 180f - span / 2f, span, false, box, dim, style = stroke)
        scope.drawArc(c, -span / 2f, span, false, box, dim, style = stroke)
    }
}

/** VPN: heraldic shield with a soft fill and a bold keyhole. */
private fun RailGrid.drawVpn() {
    val shield = path {
        move(12.0f, 2.4f); line(19.8f, 5.2f); line(19.3f, 11.8f)
        cubic(19.0f, 16.4f, 16.0f, 19.8f, 12.0f, 21.6f)
        cubic(8.0f, 19.8f, 5.0f, 16.4f, 4.7f, 11.8f); line(4.2f, 5.2f); close()
    }
    fill?.let { scope.drawPath(shield, it) }
    scope.drawPath(shield, c, style = stroke)
    dot(12.0f, 9.9f, 2.1f)
    val slot = path { move(11.2f, 11.4f); line(12.8f, 11.4f); line(13.3f, 15.8f); line(10.7f, 15.8f); close() }
    scope.drawPath(slot, c)
}

/**
 * Tools: open-end wrench in front crossed over a flathead screwdriver.
 * The screwdriver breaks cleanly on both sides of the wrench handle.
 */
private fun RailGrid.drawTools() {
    fun rwX(a: Float, b: Float) = 12f + (a - b) * INV_SQRT2
    fun rwY(a: Float, b: Float) = 12f + (-a - b) * INV_SQRT2
    fun rsX(a: Float, b: Float) = 12f + (a + b) * INV_SQRT2
    fun rsY(a: Float, b: Float) = 12f + (a - b) * INV_SQRT2

    // Flathead screwdriver: chisel tip and thin shaft (top-left), broken before the wrench.
    val tip = path {
        move(rsX(-10.9f, -1.35f), rsY(-10.9f, -1.35f))
        line(rsX(-10.9f, 1.35f), rsY(-10.9f, 1.35f))
        line(rsX(-7.8f, 0.72f), rsY(-7.8f, 0.72f))
        line(rsX(-7.8f, -0.72f), rsY(-7.8f, -0.72f))
        close()
    }
    scope.drawPath(tip, c)
    scope.drawPath(tip, c, style = Stroke(0.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
    line(rsX(-7.8f, 0f), rsY(-7.8f, 0f), rsX(-4.0f, 0f), rsY(-4.0f, 0f))

    // Chunky screwdriver grip (bottom-right), starting cleanly after the wrench.
    val grip = path {
        move(rsX(4.0f, -1.5f), rsY(4.0f, -1.5f))
        line(rsX(5.1f, -2.1f), rsY(5.1f, -2.1f))
        line(rsX(9.1f, -2.1f), rsY(9.1f, -2.1f))
        quad(rsX(10.9f, -2.1f), rsY(10.9f, -2.1f), rsX(10.9f, 0f), rsY(10.9f, 0f))
        quad(rsX(10.9f, 2.1f), rsY(10.9f, 2.1f), rsX(9.1f, 2.1f), rsY(9.1f, 2.1f))
        line(rsX(5.1f, 2.1f), rsY(5.1f, 2.1f))
        line(rsX(4.0f, 1.5f), rsY(4.0f, 1.5f))
        close()
    }
    fill?.let { scope.drawPath(grip, it) }
    scope.drawPath(grip, c, style = Stroke(1.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
    line(rsX(6.0f, 0f), rsY(6.0f, 0f), rsX(8.8f, 0f), rsY(8.8f, 0f), thin)

    // Open-end wrench in front: U-shaped jaw at top-right, sturdy shaft and rounded tail with hole.
    val wrench = path {
        move(rwX(4.7f, 1.85f), rwY(4.7f, 1.85f))
        line(rwX(8.9f, 1.85f), rwY(8.9f, 1.85f))
        quad(rwX(9.5f, 2.55f), rwY(9.5f, 2.55f), rwX(8.7f, 3.35f), rwY(8.7f, 3.35f))
        quad(rwX(6.2f, 5.15f), rwY(6.2f, 5.15f), rwX(3.3f, 3.85f), rwY(3.3f, 3.85f))
        quad(rwX(2.1f, 3.25f), rwY(2.1f, 3.25f), rwX(1.9f, 1.65f), rwY(1.9f, 1.65f))
        line(rwX(-8.3f, 1.65f), rwY(-8.3f, 1.65f))
        quad(rwX(-10.3f, 1.65f), rwY(-10.3f, 1.65f), rwX(-10.3f, 0f), rwY(-10.3f, 0f))
        quad(rwX(-10.3f, -1.65f), rwY(-10.3f, -1.65f), rwX(-8.3f, -1.65f), rwY(-8.3f, -1.65f))
        line(rwX(1.9f, -1.65f), rwY(1.9f, -1.65f))
        quad(rwX(2.1f, -3.25f), rwY(2.1f, -3.25f), rwX(3.3f, -3.85f), rwY(3.3f, -3.85f))
        quad(rwX(6.2f, -5.15f), rwY(6.2f, -5.15f), rwX(8.7f, -3.35f), rwY(8.7f, -3.35f))
        quad(rwX(9.5f, -2.55f), rwY(9.5f, -2.55f), rwX(8.9f, -1.85f), rwY(8.9f, -1.85f))
        line(rwX(4.7f, -1.85f), rwY(4.7f, -1.85f))
        quad(rwX(3.7f, 0f), rwY(3.7f, 0f), rwX(4.7f, 1.85f), rwY(4.7f, 1.85f))
        close()
    }
    fill?.let { scope.drawPath(wrench, it) }
    scope.drawPath(wrench, c, style = stroke)
    dot(rwX(-8.3f, 0f), rwY(-8.3f, 0f), 0.88f)
}

/** Under the Hood: square IC microchip with eight spaced pins and an inner die. */
private fun RailGrid.drawUnderTheHood() {
    roundBox(5.6f, 5.6f, 12.8f, 12.8f, 2.0f)
    roundBox(9.4f, 9.4f, 5.2f, 5.2f, 0.9f, filled = false, st = thin)
    for (p in listOf(9.2f, 14.8f)) {
        line(p, 2.6f, p, 5.6f)
        line(p, 18.4f, p, 21.4f)
        line(2.6f, p, 5.6f, p)
        line(18.4f, p, 21.4f, p)
    }
}

/** Schedules: calendar card with binding rings, tinted header bar and checkmark. */
private fun RailGrid.drawSchedules() {
    if (!highContrast) {
        val header = path {
            move(3.2f, 7.4f); cubic(3.2f, 6.2f, 4.2f, 5.2f, 5.4f, 5.2f)
            line(18.6f, 5.2f); cubic(19.8f, 5.2f, 20.8f, 6.2f, 20.8f, 7.4f)
            line(20.8f, 9.8f); line(3.2f, 9.8f); close()
        }
        scope.drawPath(header, c.copy(alpha = 0.22f))
    }
    roundBox(3.2f, 5.2f, 17.6f, 15.8f, 2.2f, filled = false)
    line(3.2f, 9.8f, 20.8f, 9.8f, thin)
    line(8.0f, 2.6f, 8.0f, 6.6f)
    line(16.0f, 2.6f, 16.0f, 6.6f)
    scope.drawPath(path { move(8.2f, 15.2f); line(10.9f, 17.8f); line(16.0f, 12.6f) }, c, style = stroke)
}

/** Node updates: a server unit with an arrow coming down into it. */
private fun RailGrid.drawUpdates() {
    roundBox(3.0f, 14.6f, 18.0f, 6.6f, 1.6f, filled = true)
    line(12.0f, 2.6f, 12.0f, 11.2f)
    scope.drawPath(path { move(8.0f, 7.4f); line(12.0f, 11.4f); line(16.0f, 7.4f) }, c, style = stroke)
    line(6.4f, 17.9f, 6.6f, 17.9f)
    line(13.0f, 17.9f, 17.6f, 17.9f, thin)
}

/** Watcher: watchful almond eye with iris ring and solid pupil. */
private fun RailGrid.drawWatcher() {
    val lids = path {
        move(2.2f, 12.0f)
        cubic(5.0f, 7.0f, 8.2f, 5.4f, 12.0f, 5.4f)
        cubic(15.8f, 5.4f, 19.0f, 7.0f, 21.8f, 12.0f)
        cubic(19.0f, 17.0f, 15.8f, 18.6f, 12.0f, 18.6f)
        cubic(8.2f, 18.6f, 5.0f, 17.0f, 2.2f, 12.0f); close()
    }
    fill?.let { scope.drawPath(lids, it) }
    scope.drawPath(lids, c, style = stroke)
    ring(12.0f, 12.0f, 3.8f)
    dot(12.0f, 12.0f, 1.65f)
}

/** Notifications: flared alert bell with crown stem and hanging clapper. */
private fun RailGrid.drawNotifications() {
    val bell = path {
        move(12.0f, 4.6f)
        cubic(8.4f, 4.6f, 6.4f, 7.0f, 6.4f, 10.6f)
        line(6.4f, 13.0f); quad(6.4f, 15.8f, 4.0f, 17.2f)
        line(20.0f, 17.2f); quad(17.6f, 15.8f, 17.6f, 13.0f)
        line(17.6f, 10.6f); cubic(17.6f, 7.0f, 15.6f, 4.6f, 12.0f, 4.6f); close()
    }
    fill?.let { scope.drawPath(bell, it) }
    scope.drawPath(bell, c, style = stroke)
    line(12.0f, 2.5f, 12.0f, 4.6f)
    scope.drawArc(c, startAngle = 15f, sweepAngle = 150f, useCenter = false, topLeft = pt(9.3f, 14.9f), size = sz(5.4f, 5.4f), style = stroke)
}

/** Settings: six-tooth continuous cogwheel with a hollow center axle. */
private fun RailGrid.drawSettings() {
    val gear = path {
        val teeth = 6
        val rIn = 6.7f
        val rOut = 9.6f
        val halfTip = 11.5
        val halfBase = 16.5
        var first = true
        for (i in 0 until teeth) {
            val center = i * 360.0 / teeth - 90.0
            val corners = arrayOf(
                center - halfBase to rIn,
                center - halfTip to rOut,
                center + halfTip to rOut,
                center + halfBase to rIn,
            )
            for ((deg, rad) in corners) {
                val a = deg * PI / 180.0
                val x = (12.0 + rad * cos(a)).toFloat()
                val y = (12.0 + rad * sin(a)).toFloat()
                if (first) { move(x, y); first = false } else line(x, y)
            }
        }
        close()
    }
    fill?.let {
        val ring = Path().apply {
            fillType = PathFillType.EvenOdd
            addPath(gear)
            addOval(Rect(center = pt(12.0f, 12.0f), radius = r(3.4f)))
        }
        scope.drawPath(ring, it)
    }
    scope.drawPath(gear, c, style = stroke)
    ring(12.0f, 12.0f, 3.4f)
}

/** Collapse / Expand chevrons, kept unchanged from the original rail. */
private fun RailGrid.drawChevron(left: Boolean) {
    val p = if (left) {
        path { move(14.9f, 5.3f); line(8.6f, 12.0f); line(14.9f, 18.7f) }
    } else {
        path { move(9.1f, 5.3f); line(15.4f, 12.0f); line(9.1f, 18.7f) }
    }
    scope.drawPath(p, c, style = stroke)
}
