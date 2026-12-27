@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Opt-in: records the website's clickable demo from the app's own screens with invented sample data. Set
 * RINGMASTER_SITE_DEMO to an output folder (site-demo/screens). Never connects to a server.
 *
 * Every screen of the demo is reached by the clicks a person would make. The click map is found the same way: on each
 * screen the recorder works the controls and looks at which recorded screen the app then shows. So a link in the demo is
 * always something the app does. The run fails when a screen can no longer be reached, or when nothing leads to it.
 *
 * Writes demo.json (screens, links, looks) and, for each window shape, one WebP per screen and look; for the screens with
 * history charts also the parts that change as the pointer moves along them.
 */
class SiteDemoTest {
    /** A recorded screen. [path]: the clicks from the start, each the label of a control ("rail:" for the side bar). */
    private class Stop(val id: String, val title: String, vararg val path: String)

    private class Look(val id: String, val label: String, val theme: ThemeMode, val accent: String? = null) {
        fun apply() {
            Appearance.preview(theme)
            Appearance.chooseAccents(ACCENT_PRESETS.single { it.name == (accent ?: "RingMASTER amber") }.accents)
        }
        val matches get() = Appearance.theme == theme && Appearance.accents == ACCENT_PRESETS.single { it.name == (accent ?: "RingMASTER amber") }.accents
    }
    private val looks = listOf(Look("dark", "Dark", ThemeMode.Dark), Look("light", "Light", ThemeMode.Light),
        Look("black", "Pitch Black", ThemeMode.PitchBlack), Look("violet", "Violet", ThemeMode.Dark, "Violet"))

    private var ticks = 0L
    private var quick = false
    private val faults = ArrayList<String>()

    @Test fun record() {
        val out = File(System.getenv("RINGMASTER_SITE_DEMO") ?: return).absoluteFile
        check(System.getenv("XDG_CONFIG_HOME").isNullOrBlank()) { "Unset XDG_CONFIG_HOME for the website demo." }
        val home = System.getProperty("user.home")
        val sandbox = Files.createTempDirectory("ringmaster-site-home")
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        // Choosing a theme saves it. An empty home stands in for the real one, so the settings of this computer stay as they are.
        System.setProperty("user.home", sandbox.toString())
        try { runSceneTest { all(out, sandbox) } } finally {
            Appearance.preview(false)
            System.setProperty("user.home", home)
            TimeZone.setDefault(zone)
            sandbox.toFile().deleteRecursively()
        }
    }

    private fun stops(fleet: SiteDemoFleet): List<Stop> = buildList {
        add(Stop("desk", "Desk"))
        add(Stop("fleet", "Fleet overview", "rail:Fleet"))
        for (g in fleet.guests) add(Stop("fleet-${g.id}", "Fleet: ${g.name}", "rail:Fleet", g.name))
        for (g in fleet.guests) add(Stop("guest-${g.id}", "${g.name}: Summary", "rail:Fleet", g.name, "Open details"))
        for (g in fleet.runningVms) add(Stop("console-${g.id}", "${g.name}: Console", "rail:Fleet", g.name, "Open details", "tab:Console"))
        for (tab in listOf("Hardware", "Snapshots", "Backups", "Radios", "Actions")) {
            add(Stop("guest-120-${tab.lowercase()}", "debian-workbench: $tab", "rail:Fleet", "debian-workbench", "Open details", "tab:$tab"))
        }
        add(Stop("metrics", "Metrics: CPU", "rail:Metrics"))
        for (metric in listOf("Memory", "Disk", "Network", "IO pressure")) {
            add(Stop("metrics-${metric.lowercase().replace(' ', '-')}", "Metrics: $metric", "rail:Metrics", metric))
        }
        for (node in listOf("a", "b", "c")) add(Stop("node-$node", "demo-node-$node", "rail:Fleet", "demo-node-$node"))
        for (page in listOf("Storage", "Activity", "Scan", "Radios", "VPN", "Tools", "Under the Hood", "Schedules")) {
            add(Stop(page.lowercase().replace(' ', '-'), if (page == "Tools") "Network tools" else page, "rail:$page"))
        }
        add(Stop("backups", "Backups", "rail:Backups"))
        add(Stop("backups-guest", "Backups: database", "rail:Backups", "database"))
        add(Stop("backups-jobs", "Backups: Jobs", "rail:Backups", "Jobs"))
        add(Stop("site-links", "Site links", "rail:Site links"))
        add(Stop("site-links-probe", "Site links: a slow link", "rail:Site links", "workshop.example.test"))
        add(Stop("firewall", "Firewall", "rail:Firewall"))
        add(Stop("firewall-guest", "Firewall: database", "rail:Firewall", "database"))
        for (view in listOf("Security groups", "IP sets", "Aliases")) {
            add(Stop("firewall-${view.lowercase().replace(' ', '-')}", "Firewall: $view", "rail:Firewall", view))
        }
        add(Stop("updates", "Node updates", "rail:Updates"))
        add(Stop("updates-node-a", "demo-node-a: updates", "rail:Updates", "Review#0"))
        add(Stop("updates-node-b", "demo-node-b: updates", "rail:Updates", "Review#1"))
        add(Stop("updates-node-c", "demo-node-c: updates", "rail:Updates", "Details"))
        add(Stop("radios-wifi", "Radios: Wi-Fi", "rail:Radios", "Wi-Fi"))
        add(Stop("lens-cpu", "Cluster CPU", "rail:Fleet", "lens:0"))
        add(Stop("lens-network", "Cluster network", "rail:Fleet", "lens:1"))
        add(Stop("settings", "Settings: Appearance", "rail:Fleet", "rail:Settings"))
        add(Stop("settings-size", "Settings: Size and text", "rail:Fleet", "rail:Settings", "SIZE AND TEXT"))
        add(Stop("settings-motion", "Settings: Motion and refresh", "rail:Fleet", "rail:Settings", "MOTION AND REFRESH"))
    }

    private fun List<StageControl>.named(step: String): StageControl? = when {
        step.startsWith("rail:") -> firstOrNull { it.rail && it.label == step.removePrefix("rail:") }
        step.startsWith("lens:") -> filter { !it.rail && "Open large" in it.texts }.getOrNull(step.removePrefix("lens:").toInt())
        // The same button on several rows, told apart by its row.
        '#' in step -> filter { !it.rail && it.texts.any { t -> t.equals(step.substringBefore('#'), ignoreCase = true) } }
            .getOrNull(step.substringAfter('#').toInt())
        step.startsWith("tab:") -> step.removePrefix("tab:").let { name -> lastOrNull { !it.rail && it.texts == listOf(name.uppercase()) } ?: named(name) }
        else -> filter { !it.rail && it.texts.any { t -> t.equals(step, ignoreCase = true) } }.maxByOrNull { it.bounds.width * it.bounds.height }
    }

    private suspend fun SiteDemoStage.go(stop: Stop) {
        home()
        for (step in stop.path) {
            if (step == "rail:Under the Hood") siteDemoTrace()
            val control = controls().named(step) ?: error("${stop.id}: no control '$step' in ${shape.id}. On screen: ${words().take(80)}")
            click(control)
        }
    }

    private suspend fun all(out: File, sandbox: Path) {
        val fleet = SiteDemoFleet(Instant.now())
        val clicks = rowClickClock
        // A second click on a row opens the guest when it comes quickly. Here every click is a single one unless asked for.
        rowClickClock = { ticks += if (quick) 10 else 60_000; ticks }
        // A console closes with its page, so Under the Hood shows only the invented requests.
        val keep = ConsoleKeepPreference.minutes
        ConsoleKeepPreference.preview(0)
        val list = ConsoleSwitcherPreference.expanded
        val encoder = Executors.newFixedThreadPool(2)
        val only = System.getenv("RINGMASTER_SITE_DEMO_ONLY")?.split(',')?.toSet()
        val shapes = listOf(DemoShape("wide", 1440, 900, true), DemoShape("narrow", 480, 1500, false, list = 2450, console = 860))
            .filter { only == null || it.id in only }
        // Recording one shape keeps the other as it was.
        val before = File(out, "demo.json").takeIf { only != null && it.exists() }
            ?.let { Json.parseToJsonElement(it.readText()).jsonObject["shapes"]!!.jsonObject }
        if (only == null) out.deleteRecursively() else shapes.forEach { File(out, it.id).deleteRecursively() }
        out.mkdirs()
        try {
            val stops = stops(fleet)
            val recorded = LinkedHashMap<String, JsonElement>(before.orEmpty())
            for (shape in shapes) try {
                // In a narrow window the list of guests would leave no room for the console beside it.
                ConsoleSwitcherPreference.expanded = shape.rail
                val began = System.nanoTime()
                val map = SiteDemoStage(fleet, shape, 1f, sandbox.resolve("map-${shape.id}"), currentCoroutineContext()).use { it.start(); map(it, stops) }
                val shown = stops.filter { it.id in map }
                val mapped = System.nanoTime()
                val hovers = SiteDemoStage(fleet, shape, 2f, sandbox.resolve("shot-${shape.id}"), currentCoroutineContext())
                    .use { it.start(); shoot(it, shown, out, encoder) }
                println("site demo ${shape.id}: map ${(mapped - began) / 1_000_000_000}s, pictures ${(System.nanoTime() - mapped) / 1_000_000_000}s")
                recorded[shape.id] = buildJsonObject { put("width", shape.width); put("height", shape.height); put("screens", map); put("hover", hovers) }
            } catch (e: IllegalStateException) { faults += "${shape.id}: $e".take(400) }
            val demo = buildJsonObject {
                put("version", AppVersion.value)
                put("start", "fleet")
                putJsonArray("looks") { looks.forEach { add(buildJsonObject { put("id", it.id); put("label", it.label) }) } }
                put("shapes", JsonObject(recorded))
            }
            File(out, "demo.json").writeText(demo.toString())
        } finally {
            encoder.shutdown(); encoder.awaitTermination(5, TimeUnit.MINUTES)
            rowClickClock = clicks
            ConsoleKeepPreference.preview(keep)
            ConsoleSwitcherPreference.expanded = list
        }
        checkNothingAsked()
        check(faults.isEmpty()) { faults.joinToString("\n") }
    }

    private fun area(b: Rect) = buildJsonArray { listOf(b.left, b.top, b.width, b.height).forEach { add(it.roundToInt()) } }

    /** Opens every screen once: a guest shows its console's last picture only after the console was open. */
    private suspend fun warm(stage: SiteDemoStage, stops: List<Stop>) { for (stop in stops) runCatching { stage.go(stop) } }

    /** Works the controls of every screen and notes where each one led. Screens a narrow window cannot reach are left out. */
    private suspend fun map(stage: SiteDemoStage, all: List<Stop>): JsonObject {
        looks.first().apply()
        val wide = stage.shape.rail
        val known = LinkedHashMap<String, Stop>()
        warm(stage, all)
        for (stop in all) {
            val lost = runCatching { stage.go(stop) }.exceptionOrNull()
            if (lost != null) { println("site demo: $lost".take(200)); if (wide) faults += "$lost"; continue }
            val twin = known[stage.signature()]
            if (twin == null) known[stage.signature()] = stop else faults += "${stop.id} and ${twin.id} show the same screen in ${stage.shape.id}"
        }
        val stops = known.values.toList()
        val names = stage.workspace.state.value.overview!!.guests.map { it.name }.toSet()
        val steps = stops.flatMap { it.path.toList() }.map { it.substringAfter(':').substringBefore('#') }.toSet() +
            setOf("Appearance", "Map", "Done", "Summary", "Open console", "\u2039 Fleet", "\u2190 All nodes", "\u2715",
                "Close details", "Guests", "Back to guests")
        // The same control on sister screens (the side bar, the guest list, the console list) is worked once.
        val worked = HashMap<String, Stop?>()
        suspend fun once(key: String, work: suspend () -> Stop?): Stop? = if (key in worked) worked[key] else work().also { worked[key] = it }
        val led = HashSet<String>()
        // Its last rows hang on the window's height.
        val sideBars = HashMap<Int, List<Pair<String, Rect>>>()
        val screens = LinkedHashMap<String, JsonObject>()
        suspend fun target(stop: Stop, twice: Boolean = false, find: (List<StageControl>) -> StageControl?): Stop? = try {
            looks.first().apply()
            stage.go(stop)
            val control = find(stage.controls())
            if (control?.rail == true && control.label == "Under the Hood") siteDemoTrace()
            ticks += 60_000
            quick = twice
            control?.let { stage.click(it) }
            if (twice) find(stage.controls())?.let { stage.click(it) }
            if (control == null) null else known[stage.signature()]
        } catch (e: IllegalStateException) { faults += "${stop.id}: $e".take(300); null } finally { quick = false }
        for (stop in stops) {
            looks.first().apply()
            stage.go(stop)
            val controls = stage.controls()
            val words = stage.words()
            val bar = controls.filter { it.rail }.map { it.label to it.bounds }
            if (bar.isNotEmpty() && bar != sideBars.getOrPut(stage.height) { bar }) faults += "The side bar changed on ${stop.id} in ${stage.shape.id}"
            val panel = stage.panel()
            val height = stage.height
            val inspector = if (stop.id.startsWith("fleet-")) stage.inspector() else null
            val close = if (stage.escape()) known[stage.signature()] else null
            val family = stop.id.substringBefore('-')
            val container = stop.id.substringAfter('-').take(3).toIntOrNull()?.let { id -> !stage.vm(id) } == true
            val links = buildJsonArray {
                controls.forEachIndexed { n, control ->
                    val large = family == "fleet" && ("Open large" in control.texts || control.label.startsWith("Radios", ignoreCase = true))
                    // Collapsing the side bar would change the window for every later step, so that control is left alone.
                    val worth = control.bounds.top >= 32 && !(control.rail && control.label == "Collapse") && (control.rail || large || stop.id == "radios" ||
                        steps.any { step -> control.texts.any { it.equals(step, ignoreCase = true) } })
                    val same: (List<StageControl>) -> StageControl? = { list -> list.getOrNull(n)?.takeIf { it.label == control.label } }
                    val key = "${control.label} ${area(control.bounds)}"
                    val row = family == "fleet" && control.label in names && !control.rail
                    val to = when {
                        !worth || (container && control.label.equals("Console", ignoreCase = true)) -> null
                        control.rail && !(family == "fleet" && control.label == "Fleet") -> once("rail $key") { target(stop, find = same) }
                        control.rail || !(row || large || (family == "console" && control.label in names)) -> target(stop, find = same)
                        else -> once("$family $key") { target(stop, find = same) }
                    }
                    val again: (List<StageControl>) -> StageControl? = { list -> list.firstOrNull { !it.rail && it.label == control.label } }
                    val twice = if (row) once("twice $key") { target(stop, true, again) } else null
                    if (to != null && to != stop) led += to.id
                    add(buildJsonObject {
                        put("at", area(control.bounds)); put("label", control.label.ifEmpty { "Control" })
                        if (to != null) put("to", to.id)
                        if (twice != null && twice != to) put("twice", twice.id)
                    })
                }
            }
            screens[stop.id] = buildJsonObject {
                put("title", stop.title); put("links", links)
                if (close != null) { put("close", close.id); led += close.id }
                panel?.let { put("panel", area(it)) }
                if (height != stage.shape.height) put("height", height)
                inspector?.let { put("inspector", it) }
                put("text", words.joinToString(" \u00b7 ").take(1500))
            }
        }
        // The theme tiles and colour presets change the look, not the screen, so they are worked once in every look.
        val settings = stops.single { it.id == "settings" }
        val changes = buildJsonObject {
            for (look in looks) {
                look.apply(); stage.go(settings)
                val names = stage.controls().map { it.label }
                put(look.id, buildJsonObject {
                    // System is left out: it would follow whatever the recording computer is set to.
                    val choices = ThemeMode.entries.filter { it != ThemeMode.System }.map { it.label.uppercase() } + ACCENT_PRESETS.map { it.name }
                    for (name in names.distinct().filter { it in choices }) {
                        look.apply(); stage.go(settings)
                        stage.click(stage.controls().first { it.label == name })
                        looks.firstOrNull { it.matches }?.let { put(name, it.id) }
                    }
                })
            }
        }
        looks.first().apply()
        val lost = stops.map { it.id }.filter { it !in led && it != "fleet" }
        for (id in lost) {
            val stop = stops.single { it.id == id }
            stage.go(stop)
            val was = known.entries.single { it.value == stop }.key.lines()
            val now = stage.signature().lines()
            faults += "No click leads to $id in ${stage.shape.id}. New words: ${(now - was.toSet()).take(8)}, gone: ${(was - now.toSet()).take(8)}"
        }
        return JsonObject(screens + ("settings" to JsonObject(screens.getValue("settings") + ("looks" to changes))))
    }

    private fun SiteDemoStage.vm(id: Int) = workspace.state.value.overview!!.guests.firstOrNull { it.id == id }?.kind != "Container"

    private fun webp(image: Image, file: File, encoder: ExecutorService): Future<*> = encoder.submit {
        // Quality 100 is lossless: text stays sharp, and flat screens stay small.
        image.use { file.writeBytes(it.encodeToData(EncodedImageFormat.WEBP, 100)!!.bytes) }
    }

    private suspend fun shoot(stage: SiteDemoStage, stops: List<Stop>, out: File, encoder: ExecutorService): JsonObject {
        val dir = File(out, stage.shape.id).apply { mkdirs() }
        val waiting = ArrayDeque<Future<*>>()
        val hover = LinkedHashMap<String, JsonElement>()
        warm(stage, stops)
        for (look in looks) {
            look.apply()
            for (stop in stops) {
                stage.go(stop)
                val picture = stage.picture()
                if (stop.id in HOVERED) {
                    hover[stop.id] = hover(stage, picture, File(dir, "${stop.id}.${look.id}"), encoder, waiting)
                }
                waiting += webp(picture, File(dir, "${stop.id}.${look.id}.webp"), encoder)
                while (waiting.size > 6) waiting.removeFirst().get()
            }
        }
        waiting.forEach { it.get() }
        looks.first().apply()
        return JsonObject(hover)
    }

    /**
     * Moves the pointer along the first history chart and keeps only the tiles that change, all in one picture. The charts of a
     * page share one crosshair, so the same tiles serve whichever chart the visitor points at.
     */
    private suspend fun hover(stage: SiteDemoStage, still: Image, file: File, encoder: ExecutorService, waiting: ArrayDeque<Future<*>>): JsonElement {
        val charts = stage.charts()
        val plot = charts.firstOrNull() ?: error("no chart on the hover screen: ${stage.words().take(60)}")
        val before = pixels(still)
        val seen = LinkedHashMap<Int, MutableList<Pair<Int, ByteArray>>>()
        val kept = ArrayList<ByteArray>()
        val frames = buildJsonArray {
            for (n in 0 until HOVER_STEPS) {
                val at = Offset(plot.left + 2 + (plot.width - 4) * n / (HOVER_STEPS - 1), plot.center.y)
                stage.point(at, if (n == 0) PointerEventType.Enter else PointerEventType.Move)
                val now = stage.picture().use { pixels(it) }
                add(buildJsonArray {
                    for (y in 0 until still.height step TILE) for (x in 0 until still.width step TILE) {
                        val tile = tile(now, still.width, still.height, x, y)
                        if (tile.contentEquals(tile(before, still.width, still.height, x, y))) continue
                        val same = seen.getOrPut(tile.contentHashCode()) { ArrayList() }
                        val index = same.firstOrNull { it.second.contentEquals(tile) }?.first ?: kept.size.also { kept += tile; same += it to tile }
                        add(index); add(x / TILE); add(y / TILE)
                    }
                })
            }
        }
        stage.point(Offset(2f, 2f)); stage.point(Offset(2f, 2f), PointerEventType.Exit)
        val rows = (kept.size + ATLAS - 1) / ATLAS
        val atlas = Surface.makeRasterN32Premul(ATLAS * TILE, maxOf(1, rows) * TILE).use { surface ->
            kept.forEachIndexed { i, tile ->
                Bitmap().use { bitmap ->
                    bitmap.allocN32Pixels(TILE, TILE); bitmap.installPixels(tile)
                    Image.makeFromBitmap(bitmap).use { surface.canvas.drawImage(it, (i % ATLAS * TILE).toFloat(), (i / ATLAS * TILE).toFloat()) }
                }
            }
            surface.makeImageSnapshot()
        }
        waiting += webp(atlas, File(file.path + ".hover.webp"), encoder)
        File(file.path + ".hover.json").writeText(frames.toString())
        return buildJsonArray { charts.forEach { add(area(it)) } }
    }

    private fun pixels(image: Image): ByteArray = Bitmap().use { all ->
        check(all.allocN32Pixels(image.width, image.height) && image.readPixels(all, 0, 0))
        all.readPixels(all.imageInfo, image.width * 4, 0, 0)!!
    }

    private fun tile(pixels: ByteArray, width: Int, height: Int, x: Int, y: Int) = ByteArray(TILE * TILE * 4).also { tile ->
        for (line in 0 until minOf(TILE, height - y)) {
            val from = ((y + line) * width + x) * 4
            pixels.copyInto(tile, line * TILE * 4, from, from + minOf(TILE, width - x) * 4)
        }
    }

    private companion object {
        /** Tile side in picture pixels, tiles per row of the hover picture, and pointer positions along a chart. */
        const val TILE = 64
        const val ATLAS = 32
        const val HOVER_STEPS = 40
        val HOVERED = setOf("guest-120", "guest-125", "lens-cpu", "lens-network")
    }
}
