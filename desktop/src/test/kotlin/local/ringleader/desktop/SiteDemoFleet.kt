@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package local.ringleader.desktop

import kotlinx.coroutines.CoroutineScope
import local.ringleader.core.*
import local.ringleader.core.guesthelper.GUEST_HELPER_VERSION
import local.ringleader.core.metrics.EngineMetricState
import local.ringleader.core.metrics.EngineMetricStatus
import local.ringleader.core.metrics.MetricTarget
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.sin

/**
 * The invented fleet behind the website demo (SiteDemoTest). Every read of the workspace is answered here, so the screens
 * run their own code from click to picture and nothing is asked of a network, a credential store or this computer.
 */
internal class SiteDemoFleet(val now: Instant) {
    private val gib = 1073741824L

    /** One guest: cpu level, memory in GiB used and allowed, tags. Guest ids count up from 120. */
    private class Row(val name: String, val vm: Boolean, val running: Boolean, val node: Char, val cpu: Double, val mem: Double, val max: Int,
        vararg val tags: String)

    private val rows = listOf(
        Row("debian-workbench", true, true, 'a', .22, 2.6, 8, "dev"),
        Row("dns-service", false, true, 'a', .03, .3, 1, "infra"),
        Row("build-runner", true, true, 'a', .61, 9.8, 16, "ci"),
        Row("metrics", false, true, 'a', .14, 1.7, 4, "infra"),
        Row("gateway", true, true, 'b', .07, .9, 2, "infra", "edge"),
        Row("database", true, true, 'b', .34, 11.2, 16, "data"),
        Row("web", false, true, 'b', .18, .8, 2, "edge"),
        Row("archive", true, false, 'b', .0, .0, 4, "data"),
        Row("media-library", true, true, 'c', .09, 3.1, 8),
        Row("ubuntu-template", true, false, 'c', .0, .0, 4),
    )

    private class Job(val type: String, val id: String, val seconds: Long?, val ago: Long, val failed: Boolean = false)

    private val jobs = listOf(
        Job("vzdump", "121", null, 95), Job("qmstart", "122", 4, 1_310), Job("qmsnapshot", "120", 9, 2_580),
        Job("vzstart", "126", 2, 3_400), Job("qmshutdown", "127", 27, 4_720), Job("vzdump", "125", 48, 5_960, failed = true),
        Job("qmrollback", "120", 14, 7_150), Job("aptupdate", "", 11, 8_830), Job("vzdump", "123", 196, 9_640),
        Job("qmstart", "128", 5, 11_020), Job("qmreboot", "124", 33, 12_510), Job("vzdump", "120", 241, 14_400),
    )
    private val upSince = jobs.filter { it.type in setOf("qmstart", "vzstart", "qmreboot") && it.seconds != null }.associate { it.id to it.ago - it.seconds!! }

    private fun nodeName(row: Row) = "demo-node-${row.node}"
    private fun rowOf(guest: Guest) = rows[guest.id - 120]

    val guests = rows.mapIndexed { n, r ->
        val id = 120 + n
        Guest(SAMPLE_ADDRESS, id, r.name, nodeName(r), if (r.vm) "VM" else "Container", if (r.running) "running" else "stopped",
            r.name.endsWith("template"), lock = if (id == 121) "backup" else null, tags = r.tags.toList(),
            metrics = GuestListMetrics(cpuFraction = r.cpu.takeIf { r.running }, maxCpu = cores(r).toDouble(),
                memoryBytes = if (r.running) (r.mem * gib).toLong() else null, memoryLimitBytes = r.max * gib,
                uptimeSeconds = if (r.running) uptime(n) else null,
                netIn = if (r.running) 40_000L + n * 9_000 else null, netOut = if (r.running) 12_000L + n * 4_000 else null))
    }
    fun guest(name: String) = guests.single { it.name == name }
    val runningVms get() = guests.filter { it.kind == "VM" && it.status == "running" }

    private fun cores(row: Row) = if (row.max >= 8) 4 else 2
    private fun uptime(n: Int) = upSince["${120 + n}"] ?: (86_400L * (2 + n * 3) + 3_600L * n)

    private fun wave(n: Int, seed: Int) = sin(n * (.21 + seed * .037) + seed) * .35 + sin(n * (.83 + seed * .05) + seed * 2.1) * .18

    private fun series(seed: Int, level: Double, memUsed: Double, memMax: Int) = Series((0..59).map { n ->
        val wave = wave(n, seed)
        Sample(now.minusSeconds((59 - n) * 10L), (level * (1 + wave)).coerceIn(.004, .98),
            (memUsed * gib * (1 + sin(n * .11 + seed) * .03)).toLong(), memMax * gib,
            (40_000 + seed * 9_000) * (1 + wave), (12_000 + seed * 4_000) * (1 + sin(n * .4 + seed) * .4))
    })

    private val nodeLevels = listOf(Triple('a', .26, 14.4), Triple('b', .19, 12.9), Triple('c', .08, 3.1))
    private val live = FleetHistory(
        guests.mapIndexedNotNull { n, g -> rows[n].let { r -> if (r.running) g.resource to series(n + 1, r.cpu, r.mem, r.max) else null } }.toMap(),
        nodeLevels.mapIndexed { n, (c, level, mem) -> "demo-node-$c" to series(20 + n, level, mem, 32) }.toMap(),
        series(40, .19, 30.4, 96))

    private fun history(guest: Guest?, timeframe: String): List<HistoryPoint> {
        val row = rowOf(guest ?: return emptyList())
        if (!row.running) return emptyList()
        val seed = guest.id - 119
        val step = historySeconds(timeframe) / 59.0
        return (0..59).map { n ->
            val wave = sin(n * .19 + seed) * .35 + sin(n * .71 + seed * 2.1) * .18
            HistoryPoint(now.epochSecond - (59 - n) * step, mapOf(
                "maxcpu" to cores(row).toDouble(), "cpu" to (row.cpu * (1 + wave)).coerceIn(.004, .98),
                "maxmem" to (row.max * gib).toDouble(), "mem" to row.mem * gib * (1 + sin(n * .13 + seed) * .04),
                "netin" to 42_000.0 * (1 + wave), "netout" to 13_000.0 * (1 + abs(sin(n * .4 + seed)) * .6),
                "diskread" to 60_000.0 + 45_000.0 * abs(sin(n * .5 + seed)),
                "diskwrite" to 30_000.0 + 22_000.0 * abs(sin(n * .37 + seed * 1.3))))
        }
    }

    private fun inspection(guest: Guest, timeframe: String): GuestInspection {
        val row = rowOf(guest)
        val id = guest.id
        val config = if (row.vm) """{"data":{"cores":${cores(row)},"memory":${row.max * 1024},"ostype":"l26","agent":"1",
            "scsi0":"local-lvm:vm-$id-disk-0,size=32G","net0":"virtio=02:00:00:00:01:${id - 100},bridge=vmbr0,firewall=1","onboot":1}}"""
        else """{"data":{"cores":${cores(row)},"memory":${row.max * 1024},"ostype":"debian","rootfs":"local-lvm:vm-$id-disk-0,size=8G",
            "net0":"name=eth0,hwaddr=02:00:00:00:01:${id - 100},bridge=vmbr0,firewall=1","onboot":1}}"""
        val day = 86_400L
        return GuestInspection(guest.resource, guest.node, timeframe, InspectionSection(parseHardware(config)),
            InspectionSection(listOf(
                GuestSnapshot("clean-install", null, now.epochSecond - day * 21, "Fresh install, updates applied", false, false),
                GuestSnapshot("before-upgrade", "clean-install", now.epochSecond - day * 6, "Before the kernel upgrade", row.vm, false),
                GuestSnapshot("toolchain", "before-upgrade", now.epochSecond - 2_580, "Compiler toolchain installed", false, false),
                GuestSnapshot("current", "toolchain", null, null, false, true))),
            InspectionSection((0..4).map { n ->
                GuestBackup("sample-$n", "backup-store", now.epochSecond - 14_400 - n * day, 2 * gib + n * 73_400_320L, "Scheduled backup", n == 1)
            }),
            InspectionSection(history(guest, timeframe)), InspectionSection(if (row.running) listOf("192.0.2.${id - 100}") else emptyList()))
    }

    private val tasks = jobs.mapIndexed { n, job ->
        val outcome = when { job.seconds == null -> TaskOutcome.Running; job.failed -> TaskOutcome.Unsuccessful; else -> TaskOutcome.Succeeded }
        val start = now.minusSeconds(job.ago)
        val node = job.id.toIntOrNull()?.let { nodeName(rows[it - 120]) } ?: "demo-node-b"
        ClusterTask(SAMPLE_ADDRESS, sampleUpid(job.type, job.id, node, n), node, job.type, job.id, "demo@pve", start,
            job.seconds?.let { start.plusSeconds(it) },
            when (outcome) { TaskOutcome.Running -> "running"; TaskOutcome.Succeeded -> "OK"; else -> "Backup storage unavailable" }, outcome)
    }

    private val overview = sampleOverview(SAMPLE_ADDRESS).let { base ->
        base.copy(nodes = 3, guests = guests, members = nodeLevels.map { (c, level, mem) ->
            RecordedMember(SAMPLE_ADDRESS, "demo-node-$c", "online", null, level, 8.0, (mem * gib).toLong(), 32 * gib, 12 * gib, 94 * gib, 1_209_600L)
        })
    }

    /** Made-up metrics for the charts of a guest and a node. The clock stands still, and one node has an Engine. */
    val metrics = local.ringleader.desktop.metrics.pages.MetricPageSource(
        local.ringleader.desktop.metrics.pages.SampleMetricData(now.epochSecond.toDouble(), guests, overview.members,
            tasks.filter { it.type == "vzdump" }.map { it.startedAt!!.epochSecond.toDouble()..(it.endedAt ?: now).epochSecond.toDouble() },
            mapOf(MetricTarget.Node("demo-node-a") to EngineMetricState(EngineMetricStatus.Reading, GUEST_HELPER_VERSION, cores = 8,
                limits = mapOf("coretemp.0/Package id 0" to 90.0))))) { now.epochSecond.toDouble() }

    /** What the screens are given: the workspace's own state, with a finished hour of live samples and a clock that stands still. */
    fun shown(state: WorkspaceState): WorkspaceState = if (state.overview == null) state
        else state.copy(live = true, history = live, updatedAt = now.minusSeconds(1), tasksUpdatedAt = now,
            detailsUpdatedAt = state.detailsUpdatedAt?.let { now })

    private fun screen(guest: Guest): List<ConsoleLine> {
        val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC).format(now)
        val head = listOf(plainLine("Debian GNU/Linux 13 ${guest.name} tty1"), plainLine())
        fun prompt(command: String = "") = promptLine("demo", guest.name, command)
        return head + when (guest.name) {
            "build-runner" -> listOf(prompt("journalctl -u runner -n 4 --no-pager"), plainLine("runner[812]: job 4127 started: build and test"),
                plainLine("runner[812]: job 4127 finished: success"), plainLine("runner[812]: job 4128 started: package"),
                plainLine("runner[812]: waiting for the next job"), prompt())
            "database" -> listOf(prompt("systemctl is-active postgresql"), plainLine("active"), prompt("df -h /var/lib/postgresql"),
                plainLine("Filesystem      Size  Used Avail Use% Mounted on"), plainLine("/dev/sda1        31G   14G   16G  47% /"), prompt())
            else -> listOf(prompt("uptime"), plainLine(" $clock up 3 days,  4:17,  1 user,  load average: 0.21, 0.18, 0.12"), prompt("free -h"),
                plainLine("               total        used        free      shared  buff/cache   available"),
                plainLine("Mem:           7.8Gi       2.6Gi       3.1Gi        41Mi       2.3Gi       5.2Gi"),
                plainLine("Swap:          975Mi          0B       975Mi"), prompt("systemctl is-system-running"), plainLine("running"), prompt())
        }
    }
    /** The same for a window as narrow as a phone: about forty characters to a line. */
    private fun narrowScreen(guest: Guest): List<ConsoleLine> {
        fun prompt(command: String = "") = promptLine("demo", guest.name, command)
        val minutes = uptime(guest.id - 120) / 60
        val up = listOf(minutes / 10_080 to "week", minutes / 1_440 % 7 to "day", minutes / 60 % 24 to "hour", minutes % 60 to "minute")
            .filter { it.first > 0 }.joinToString { (n, unit) -> if (n == 1L) "1 $unit" else "$n ${unit}s" }
        return listOf(plainLine("Debian GNU/Linux 13 ${guest.name} tty1"), plainLine(), prompt("uptime -p"), plainLine("up $up")) + when (guest.name) {
            "build-runner" -> listOf(prompt("tail -n 3 ci.log"), plainLine("job 4127 finished: success"), plainLine("job 4128 started: package"),
                plainLine("waiting for the next job"), prompt())
            "database" -> listOf(prompt("du -sh backups"), plainLine("2.4G    backups"), prompt())
            else -> listOf(prompt("uname -r"), plainLine("6.12.57+deb13-amd64"), prompt("hostname -I"), plainLine("192.0.2.${guest.id - 100}"), prompt())
        }
    }

    /** A guest's screen. In a narrow window it has the shape of the space it gets, so its text stays readable. */
    private inner class Display(val narrow: Boolean, val width: Int, val height: Int) {
        fun pixels(guest: Guest) = if (narrow) drawConsole(width, height, narrowScreen(guest), 22) else drawConsole(width, height, screen(guest))
    }
    private fun consolePng(guest: Guest, display: Display): ByteArray {
        val image = java.awt.image.BufferedImage(display.width, display.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, display.width, display.height, display.pixels(guest), 0, display.width)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
    }

    fun workspace(scope: CoroutineScope, narrow: Boolean = false): Workspace {
        val live = if (narrow) Display(true, 572, 890) else Display(false, 1024, 640)
        val still = if (narrow) Display(true, 700, 438) else live
        val clock = { now }
        val shelf = SampleStorageShelf()
        return Workspace(scope,
            gateway = object : InventoryGateway {
                override suspend fun overview(connection: Connection) = overview
                override suspend fun details(connection: Connection, guest: Guest) = rowOf(guest).let { row ->
                    GuestDetails(guest, guest.status, cores(row), guest.metrics?.cpuFraction ?: .0, guest.metrics?.memoryBytes ?: 0, row.max * gib,
                        null, (if (row.vm) 32 else 8) * gib, guest.metrics?.uptimeSeconds ?: 0, guest.metrics?.netIn, guest.metrics?.netOut)
                }
            },
            taskGateway = object : TaskGateway { override suspend fun tasks(connection: Connection) = tasks },
            powerGateway = SamplePower(), nodeStatusGateway = SampleNodeStatus(),
            inspectionGateway = object : GuestInspectionGateway {
                override suspend fun read(connection: Connection, guest: Guest, storages: List<String>, timeframe: String) = inspection(guest, timeframe)
            },
            clock = clock,
            consoleStillGateway = object : ConsoleStillGateway {
                override suspend fun capture(connection: Connection, guest: Guest) =
                    ConsoleStill(still.width, still.height, consolePng(guest, still), now, false)
            },
            vncGateway = object : VncConsoleGateway {
                override suspend fun open(connection: Connection, guest: Guest) = pictureSession(live.width, live.height, live.pixels(guest))
            },
            taskLogGateway = SampleTaskLog(), permissionsGateway = SamplePermissions(), nodeToolsGateway = SiteDemoNodeTools(),
            storageContentGateway = SampleStorageContent(shelf), storageGateway = SampleStorage(clock), createGateway = sampleCreateGateway(shelf),
            storageActionGateway = SampleStorageActions(shelf), trustSource = { null },
            fleetRadioSource = SampleFleetRadioSource(), guestRadioGateway = SampleGuestRadioGateway(clock))
            .also { it.historyRead = { _, _, guest, timeframe, _ -> history(guest, timeframe) } }
    }

    /** The scene tests' invented adapters, held by this fleet's guests. */
    fun radios(nav: RadiosNav): RadiosHub {
        fun ref(guest: Guest) = RadioGuestRef("$SAMPLE_ADDRESS/${guest.kind}/${guest.id}", guest.id, guest.name, guest.kind, guest.node,
            guest.status == "running", guest.resource, SAMPLE_ADDRESS)
        val holders = mapOf(121 to ref(guest("dns-service")), 130 to ref(guest("archive")))
        fun own(ref: RadioGuestRef) = holders[ref.vmid] ?: ref
        val board = demoRadiosBoard(now)
        val held = board.copy(radios = board.radios.map { card -> card.copy(holder = card.holder?.let { it.copy(guest = own(it.guest)) }) },
            channels = board.channels.map { it.copy(guest = own(it.guest)) })
            .withStates(inUse = setOf("local/wifi0", "demo-node-a/pci/0000:03:00.0"), blocked = setOf("demo-node-a/usb/1-10"))
        val wifi = demoWifiPanel(at = now)
        val sources = wifi.sources.map { source -> if (source.key == demoBackupLab.key) source.copy(label = "VM 127 archive") else source }
        return RadiosHub(FixedRadiosFeed(held), FixedWifiFeed(wifi.copy(sources = sources)), InsideGuests(), nav)
    }

    /** Looks inside a VM, answered with invented adapters. */
    private inner class InsideGuests : BoardGuestRadios() {
        override fun probeRefusal(guest: Guest) = if (guest.kind == "VM" && guest.status == "running") null else super.probeRefusal(guest)
        override suspend fun probe(guest: Guest) = demoGuestProbe(now)
        override suspend fun wifiScan(guest: Guest) = demoWifiPanel(demoWorkbench.key, now)
    }
}

/** Three nodes in three states: a new kernel and a security fix, two small updates, and nothing to do. */
private class SiteDemoNodeTools(private val sample: NodeToolsGateway = SampleNodeTools()) : NodeToolsGateway by sample {
    override suspend fun updates(connection: Connection, node: String) = when (node) {
        "demo-node-a" -> samplePackageUpdates
        "demo-node-b" -> samplePackageUpdates.filter { it.name == "curl" || it.name == "tzdata" }
        else -> emptyList()
    }
    override suspend fun cluster(connection: Connection) = ClusterHealth(true, true, 3, 3, "demo-node-a")
}
