@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
package local.ringleader.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.WindowInfoImpl
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import local.ringleader.core.*
import local.ringleader.desktop.metrics.pages.FleetMetricsPageContent
import local.ringleader.desktop.metrics.pages.FleetSetStore
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Surface as SkiaSurface
import java.nio.file.Files
import java.nio.file.Path

/** A control of the app as the demo page needs it: what it is called, where it is (in dp), and the click the app gave it. */
internal class StageControl(val label: String, val texts: List<String>, val bounds: Rect, val rail: Boolean, val action: () -> Unit)

/**
 * One size of the demo window. [rail]: the navigation rail shows its labels. [list] and [console]: the height for the guest
 * list, so that every guest is on the picture, and for a console, so that all of it fits a phone.
 */
internal class DemoShape(val id: String, val width: Int, val height: Int, val rail: Boolean, val list: Int = height, val console: Int = height) {
    val tallest get() = maxOf(height, list, console)
    val railWidth get() = if (rail) 208f else 60f
}

/**
 * The app's window over [SiteDemoFleet], put together as Main.kt does it from the same screens, and a hand that works it:
 * it finds a control by its accessibility node and runs the click the app attached to it.
 */
internal class SiteDemoStage(private val fleet: SiteDemoFleet, val shape: DemoShape, val density: Float, private val dir: Path,
    private val context: kotlin.coroutines.CoroutineContext) : AutoCloseable {
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    val workspace = fleet.workspace(scope, narrow = !shape.rail)
    private val deskWorkspace = Workspace(scope)
    private val desk = ProfileDesk(deskWorkspace, ProfileStore(Files.createDirectories(dir).resolve("profiles.json")).apply {
        save(listOf(ConnectionProfile("00000000-0000-4000-8000-000000000021", "Home lab", DIRECT_PVE_KIND, SAMPLE_ADDRESS, "demo@pve!desk", null),
            ConnectionProfile("00000000-0000-4000-8000-000000000040", "Datacenter Manager", PDM_KIND, "https://pdm.example.test:8443", "demo@pam!desk", null)))
    }, vault = ReadmeVault("Windows Credential Manager"), rememberedProfiles = RememberedProfiles(dir.resolve("remembered.json")), io = Dispatchers.Unconfined)
    private val pins = PinStore(dir.resolve("pins.json")).apply {
        toggleGuest("demo", fleet.guest("debian-workbench")); toggleView("demo", fleet.guest("build-runner"), "Console")
        toggleGuest("demo", fleet.guest("database"))
    }
    private val pinned = pins.list("demo").map { pin -> pin.railLabel(fleet.guests.firstOrNull { pin.matches(it) }) }
    private val scan = siteDemoScan(scope)
    private val tools = siteDemoPing(scope)
    private val vpn = VpnSession(scope, VpnScreenScenesTest.FakeVpn(VpnScreenScenesTest.snapshot()
        .copy(tailscaleCli = "C:\\Program Files\\Tailscale\\tailscale.exe")), hostActions = true, readLocalNetworks = { emptyList() })
    private val schedules = SchedulerFixture()
    private val backups = SiteDemoBackups(fleet)
    private val firewall = SiteDemoFirewall()
    private val links = siteDemoLinks(fleet.now)
    private val modals = ModalStack()
    private val metricSets = FleetSetStore(dir.resolve("metric-sets.json"))

    private var page by mutableStateOf("Desk")
    private var settings by mutableStateOf<SettingsSection?>(null)
    private var fleetRequest by mutableStateOf<FleetRequest?>(null)
    private var radiosRequest by mutableStateOf<RadiosRequest?>(null)
    private var filter by mutableStateOf("All")
    private fun openGuest(resource: ResourceId?, tab: String) {
        resource?.let { fleetRequest = FleetRequest(it, tab, System.nanoTime()); page = "Fleet" }
    }
    private val radios = fleet.radios(RadiosNav(openGuest = { ref, tab -> openGuest(ref.resource, tab) },
        openNode = { node -> workspace.selectMember(node.name); page = "Fleet" },
        openRadios = { target -> radiosRequest = RadiosRequest(target, System.nanoTime()); page = "Radios" }))

    private val scene = ImageComposeScene((shape.width * density).toInt(), (shape.tallest * density).toInt(), Density(density), coroutineContext = context) {
        MaterialTheme(colorScheme = ringColors) {
            CompositionLocalProvider(LocalReduceMotion provides true, LocalNow provides fleet.now, LocalModalStack provides modals,
                LocalRadios provides radios, local.ringleader.desktop.metrics.pages.LocalMetricPageSource provides fleet.metrics) {
                Surface(Modifier.fillMaxSize(), color = Tech.Canvas, contentColor = Tech.Ink) { Window() }
            }
        }
    }

    @Composable private fun Window() {
        val real by workspace.state.collectAsState()
        val state = remember(real) { fleet.shown(real) }
        settings?.let { section -> SettingsDialog(state, workspace, section, { settings = it }, { settings = null }) {} }
        Column {
            Row(Modifier.fillMaxWidth().background(Tech.Raised).height(32.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(AppIcon.small, contentDescription = null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                WordmarkView(Wordmark.HatTip); Spacer(Modifier.weight(1f))
                WindowControl(WindowGlyph.Minimize) {}; WindowControl(WindowGlyph.Maximize) {}; WindowControl(WindowGlyph.Close) {}
            }
            Row(Modifier.weight(1f)) {
                NavigationRail(state, page, "Windows 11", workspace, initialExpanded = shape.rail, onSettings = { settings = SettingsSection.Appearance },
                    pins = pins, connectionKey = "demo", onPin = { pin ->
                        openGuest(fleet.guests.firstOrNull { pin.matches(it) }?.resource, if (pin.target == PIN_VIEW) pin.tab ?: "Summary" else "Summary")
                    }) { page = it }
                Column(Modifier.weight(1f).fillMaxHeight().padding(16.dp), verticalArrangement = Arrangement.spacedBy(Tech.Space8)) {
                    WorkspaceHeading(page, state, null)
                    HorizontalDivider(color = Tech.Edge)
                    Box(Modifier.weight(1f).fillMaxWidth()) { key(page) { Page(state) } }
                }
            }
        }
    }

    @Composable private fun Page(state: WorkspaceState) = when (page) {
        "Fleet" -> ChartLensHost(state, workspace) {
            InventoryScreen(state, workspace, null, "", {}, filter, { filter = it }, {}, {}, pins, "demo", fleetRequest) { fleetRequest = null }
        }
        "Storage" -> StoragePage(state, workspace, profileLabel = "Home lab")
        "Metrics" -> FleetMetricsPageContent(state, { true }, fleet.metrics.data, metricSets, onOpenGuest = { openGuest(it.resource, "Summary") },
            onOpenNode = { workspace.selectMember(it); page = "Fleet" }, clockMs = { fleet.now.toEpochMilli() })
        "Backups" -> local.ringleader.desktop.backups.BackupsView(backups.overview, backups.copies, fleet.now, false, false, null, {}, {}, {})
        "Site links" -> local.ringleader.desktop.sitelinks.SiteLinksContent(links, fleet.now) {}
        "Firewall" -> local.ringleader.desktop.firewall.FirewallPage(state.kind, firewall, fleet.guests, state.overview?.members.orEmpty().map { it.name })
        "Activity" -> ActivityScreen(state, workspace, null, {}, {})
        "Scan" -> ScanScreen(scan, emptyList()) {}
        "Radios" -> RadiosScreen(radios, null, radiosRequest) { radiosRequest = null }
        "VPN" -> VpnScreen(vpn, null, emptyList()) {}
        "Tools" -> ToolsScreen(tools)
        "Under the Hood" -> UnderTheHoodScreen(state)
        "Updates" -> NodeUpdatesScreen(state, workspace, {})
        "Schedules" -> SchedulesContent(schedules.engine, null, TrayStatus.Installed, true, {}, now = { schedules.now })
        else -> {
            val deskSession by deskWorkspace.state.collectAsState()
            val deskState by desk.state.collectAsState()
            DeskScreen(deskSession, deskState, desk, motion = remember { MotionPreferences(dir.resolve("motion.txt")) }) {}
        }
    }

    private var clock = 0L
    private val frames = ImageComposeScene::class.java.getDeclaredField("frameRecomposer").apply { isAccessible = true }.get(scene) as FrameRecomposer
    private val window = ImageComposeScene::class.java.getDeclaredField("_windowInfo").apply { isAccessible = true }.get(scene) as WindowInfoImpl
    private val inner = ImageComposeScene::class.java.getDeclaredField("scene").apply { isAccessible = true }.get(scene) as ComposeScene

    /** A frame nobody looks at: everything render() does, drawn into a recording instead of pixels, which is far cheaper. */
    private suspend fun frame() {
        clock += 100_000_000L
        frames.performFrame(clock)
        inner.measureAndLayout()
        PictureRecorder().use { recorder ->
            inner.draw(recorder.beginRecording(SkiaRect.makeWH(shape.width * density, height * density)).asComposeCanvas())
            recorder.finishRecordingAsPicture().close()
        }
        yield()
    }

    /** The window's height now, in dp. */
    var height = shape.tallest
        private set

    /** Gives the window the height for what it shows. True when that changed it. */
    private fun fit(): Boolean {
        val words = if (page == "Fleet" && modals.top == null) words() else emptyList()
        val wanted = when {
            words.isEmpty() -> shape.height
            words.any { it.startsWith("Connected ") } -> shape.console
            words.any { it.equals("\u2039 Fleet", ignoreCase = true) } -> shape.height
            else -> shape.list
        }
        if (wanted == height) return false
        height = wanted
        val size = IntSize((shape.width * density).toInt(), (wanted * density).toInt())
        scene.constraints = Constraints(maxWidth = size.width, maxHeight = size.height)
        // Dialogs are placed by the window's own size.
        window.containerSize = size
        return true
    }

    private suspend fun settle() { quiet(); if (fit()) quiet() }

    /** Lets the click land and its reads finish. Every read is answered at once, so a few frames are enough. */
    private suspend fun quiet() {
        repeat(5) { frame(); if (it % 2 == 0) delay(2) }
        var idle = 0
        repeat(400) {
            val s = workspace.state.value
            val reading = s.loading || s.inspectionLoading || s.chartHistoryLoading || s.detailsLoading || s.nodeStatusLoading
            val nodes = workspace.nodeMaintenance.updates.overview.value.nodes.values
            val listing = nodes.any { it.updates.loading || it.versions.loading || it.security?.done == false }
            // Metrics reads once for the page and again for the guests it then compares, so it has to be done twice in a row.
            val metrics = page == "Metrics" && modals.top == null && "Reading\u2026" in words()
            idle = if (!reading && !listing && !metrics && s.consoleStillBusy.isEmpty()) idle + 1 else 0
            if (idle > (if (page == "Metrics") 3 else 0)) return
            frame(); delay(10)
        }
    }

    suspend fun start() {
        workspace.connect(Connection(SAMPLE_ADDRESS, "demo@pve!desk", "invented-secret", ""))
        workspace.awaitInventory()
        desk.selectProfile("00000000-0000-4000-8000-000000000021")
        settle()
        workspace.setLive(false)
        workspace.refreshTasks()
        settle()
    }

    private fun walk(top: SemanticsNode): List<SemanticsNode> = buildList {
        fun visit(n: SemanticsNode) { add(n); n.children.forEach(::visit) }
        visit(top)
    }
    private fun texts(node: SemanticsNode): List<String> = walk(node).flatMap { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }.filter { it.isNotBlank() }

    /** The layer that takes the clicks: an open dialog is its own, above the window. */
    private val dialog get() = modals.top?.let { it.kind != ModalKind.Overlay } == true
    private fun top() = scene.semanticsOwners.toList().let { if (dialog) it.last() else it.first() }.rootSemanticsNode
    fun words(): List<String> = texts(top())

    /** The nodes of what lies on top: the dialog, the large chart without the page under it, or the whole window. */
    private fun layer(): List<SemanticsNode> = walk(top()).let { all -> if (modals.top?.kind != ModalKind.Overlay) all else all.drop(1 + backdrop(all)) }

    /** The large chart's backdrop: a wide control without words, drawn over the page. */
    private fun backdrop(nodes: List<SemanticsNode>) = nodes.indexOfLast {
        it.config.getOrNull(SemanticsActions.OnClick)?.action != null && texts(it).isEmpty() && it.boundsInWindow.width > shape.width * density * .7f
    }
    private fun ownWords(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun dp(n: SemanticsNode) = n.boundsInWindow.let { Rect(it.left / density, it.top / density, it.right / density, it.bottom / density) }

    fun controls(): List<StageControl> {
        val nodes = walk(top()).filter { n ->
            n.config.getOrNull(SemanticsActions.OnClick)?.action != null && n.config.getOrNull(SemanticsProperties.Disabled) == null
        }
        var railPage = 0
        var railPin = 0
        // A large chart lies over the page: what was drawn before its backdrop cannot be clicked.
        val backdrop = if (modals.top?.kind != ModalKind.Overlay) -1 else backdrop(nodes)
        val covered = nodes.take(backdrop + 1).toSet()
        return nodes.mapNotNull { n ->
            val b = dp(n)
            val inRail = !dialog && b.right <= shape.railWidth + 1 && b.top >= 32
            if (b.width < 6 || b.height < 6 || (n in covered && !inRail)) return@mapNotNull null
            val said = texts(n)
            // The collapsed rail draws its names only in tooltips, so its rows are told by their order.
            val name = when {
                !inRail -> null
                n.config.getOrNull(SemanticsProperties.Role) == Role.Tab -> (ringPages + "Settings" + "Collapse").getOrNull(railPage++)
                n.config.getOrNull(SemanticsProperties.Role) == Role.Button -> pinned.getOrNull(railPin++)
                else -> null
            }
            val opens = n.config.getOrNull(SemanticsActions.OnClick)?.label
            val label = name ?: said.firstOrNull { t -> fleet.guests.any { it.name == t } } ?: said.joinToString(" ").take(80).ifEmpty { opens ?: "" }
            StageControl(label, if (opens == null) said else said + opens, b, inRail) { n.config[SemanticsActions.OnClick].action!!() }
        }
    }

    suspend fun click(control: StageControl) { control.action(); settle() }

    /** The area an open dialog or chart covers. */
    fun panel(): Rect? = if (modals.top == null) null else layer()
        .filter { ownWords(it).any(String::isNotBlank) || it.config.getOrNull(SemanticsActions.OnClick) != null }.map(::dp)
        .filter { it.width > 0 && it.height > 0 && it.width < shape.width * .97f }
        .reduceOrNull { a, b -> Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom)) }

    /** Closes the open dialog or chart the way Escape does. False when nothing is open. */
    suspend fun escape(): Boolean = modals.closeTop().also { if (it) settle() }

    /** Back to the start: nothing open, nothing selected, the first page. */
    suspend fun home() {
        while (modals.closeTop()) settle()
        workspace.clearSelection(); workspace.clearMember()
        filter = "All"; RadiosPageMemory.view = RadiosView.Map
        page = "Desk"
        settle()
    }

    /** What is on screen, told apart by its words. Figures that count up are left out, and so is the page under a dialog or large chart. */
    fun signature(): String = (listOf(if (modals.top == null) page else "over", settings?.name, Appearance.theme.name, Appearance.accents.toString(), "|") +
        // The request log is never the same twice, and its page has no other screen.
        if (page == "Under the Hood" && modals.top == null) emptyList() else layer().flatMap(::ownWords)).joinToString("\n")
        .replace(Regex("[0-9]+"), "#").replace(Regex("(#\\s?[smhdw]\\b ?)+(ago)?|just now"), "#")

    suspend fun point(at: Offset, type: PointerEventType = PointerEventType.Move) {
        scene.sendPointerEvent(type, at * density); frame(); frame()
    }

    fun charts(): List<Rect> = layer().filter { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { " chart. Latest" in it }
    }.map(::dp)

    /** The picture on screen now. The caller closes it. */
    fun picture(): SkiaImage {
        clock += 100_000_000L
        val all = scene.render(clock)
        if (height == shape.tallest) return all
        return all.use { image ->
            SkiaSurface.makeRasterN32Premul(image.width, (height * density).toInt()).use { it.canvas.drawImage(image, 0f, 0f); it.makeImageSnapshot() }
        }
    }

    /** Where the inspector starts, in dp, when it lies under the guest list. */
    fun inspector(): Int? = if (shape.rail || height != shape.list) null
        else walk(top()).firstOrNull { "INSPECTOR" in ownWords(it) }?.let { dp(it).top.toInt() }

    override fun close() { scene.close(); desk.close(); workspace.close(); deskWorkspace.close(); schedules.close(); scope.cancel() }
}
