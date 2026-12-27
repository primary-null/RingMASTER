package local.ringleader.desktop

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.Guest
import local.ringleader.core.TaskOutcome
import local.ringleader.core.backups.*
import local.ringleader.core.firewall.*
import local.ringleader.core.sitelinks.Election
import local.ringleader.core.sitelinks.Link
import local.ringleader.core.sitelinks.Report
import local.ringleader.core.sitelinks.Route
import local.ringleader.core.sitelinks.Signal
import local.ringleader.core.sitelinks.Snapshot
import local.ringleader.core.sitelinks.Source

private const val HOUR = 3_600L
private const val DAY = 24 * HOUR

/** Invented backups of [SiteDemoFleet]'s guests: one failed, one guest without a job, the others protected. */
internal class SiteDemoBackups(private val fleet: SiteDemoFleet) {
    private val now = fleet.now
    /** The nightly job starts a little before its first run in the fleet's task list. */
    private val nightly = now.minusSeconds(4 * HOUR + 300).let { it.minusSeconds(it.epochSecond % 300) }
    private val clock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)
    private val weekly = now.minusSeconds(DAY).atZone(ZoneOffset.UTC).toLocalDate()
    private val weeklyAt = weekly.atTime(2, 0).toInstant(ZoneOffset.UTC)
    private val media = fleet.guest("media-library")
    private val left = setOf(fleet.guest("archive").id, fleet.guest("ubuntu-template").id, media.id)

    private fun key(guest: Guest) = BackupGuestKey(if (guest.kind == "VM") "qemu" else "lxc", guest.id)
    private val covered = fleet.guests.filter { it.id !in left }

    /** A week of nightly runs. The latest one is the backup in the fleet's task list, where that shows a finished one. */
    private fun runs(guest: Guest, place: Int): List<BackupRun> {
        val listed = fleet.tasks.firstOrNull { it.type == "vzdump" && it.subjectId == "${guest.id}" && it.endedAt != null }
        return (0L..6L).map { day ->
            val start = nightly.plusSeconds(60L + place * 1_100L - day * DAY)
            if (day == 0L && listed != null) {
                BackupRun(key(guest), guest.node, listed.startedAt!!, listed.endedAt!!, listed.outcome != TaskOutcome.Succeeded)
            } else BackupRun(key(guest), guest.node, start, start.plusSeconds(150L + place * 31), false)
        }
    }
    private val history = covered.flatMapIndexed { n, guest -> runs(guest, n) } +
        BackupRun(key(media), media.node, weeklyAt.plusSeconds(4), weeklyAt.plusSeconds(1_260), false)

    val overview = BackupOverview(now,
        BackupRead(fleet.guests.map { BackupGuest(key(it), it.name, it.node, it.template) }),
        BackupRead(listOf(
            BackupJob("nightly-guests", true, clock.format(nightly), nightly.plusSeconds(DAY), "backup-store", "7 daily, 4 weekly", null,
                BackupSelection.All(left)),
            BackupJob("weekly-media", true, "${weekly.dayOfWeek.name.take(3).lowercase()} 02:00", weeklyAt.plusSeconds(7 * DAY), "backup-store",
                "4 weekly", null, BackupSelection.Guests(setOf(media.id))))),
        BackupRead(setOf(key(fleet.guest("archive")))), BackupRead(history), now.minusSeconds(35 * DAY),
        fleet.guests.map { it.node }.distinct().associateWith { BackupRead(ZoneId.of("UTC")) })

    val copies = BackupCopies(now.minusSeconds(40), history.filterNot { it.failed }.map { run ->
        BackupCopy(run.key, run.node, "backup-store", run.started, 2L * 1_073_741_824 + (run.key.id - 119) * 400_000_000L)
    })
}

/** An invented firewall: most guests filtered, one with an open card, one switched off. */
internal class SiteDemoFirewall : FirewallSource {
    private fun <T> read(value: T) = FirewallRead(value, Instant.now())
    private fun rule(position: Int, type: String, action: String, vararg fields: Pair<String, String>) = FirewallRule(position, type, action, true,
        JsonObject((listOf("pos" to "$position", "type" to type, "action" to action, "enable" to "1") + fields).associate { (name, value) ->
            name to if (name == "pos" || name == "enable") JsonPrimitive(value.toInt()) else JsonPrimitive(value)
        }))
    private val ssh = arrayOf("macro" to "SSH", "source" to "+dc/admin-hosts")

    override fun refresh() = Unit
    override suspend fun datacenter() = DatacenterFirewall(
        read(FirewallOptions(true, "DROP", "ACCEPT")),
        read(listOf(rule(0, "in", "ACCEPT", "proto" to "tcp", "dport" to "8006", "source" to "+dc/admin-hosts", "comment" to "Proxmox web interface"))),
        read(listOf(
            FirewallGroup("web-servers", read(listOf(rule(0, "in", "ACCEPT", "macro" to "HTTPS"), rule(1, "in", "ACCEPT", "macro" to "HTTP")))),
            FirewallGroup("database-clients", read(listOf(rule(0, "in", "ACCEPT", "proto" to "tcp", "dport" to "5432", "source" to "dc/web-server")))))),
        FirewallObjects(read(listOf(FirewallAlias("web-server", "192.0.2.26"), FirewallAlias("monitoring", "192.0.2.23"))),
            read(listOf(FirewallSet("admin-hosts", read(listOf(FirewallMember("198.51.100.10", false), FirewallMember("198.51.100.11", false))))))),
        read(mapOf("SSH" to "Secure shell traffic", "HTTP" to "Hypertext Transfer Protocol (WWW)", "HTTPS" to "Hypertext Transfer Protocol (WWW) over SSL",
            "DNS" to "Domain Name System traffic (upd/tcp)")))

    override suspend fun node(name: String) = NodeFirewall(read(FirewallOptions(true)),
        read(listOf(rule(0, "in", "ACCEPT", *ssh, "comment" to "Administration"))))

    override suspend fun guest(guest: Guest): GuestFirewall {
        val rules = when (guest.name) {
            "web" -> listOf(rule(0, "group", "web-servers"), rule(1, "in", "ACCEPT", *ssh))
            "database" -> listOf(rule(0, "group", "database-clients"), rule(1, "in", "ACCEPT", *ssh))
            "dns-service" -> listOf(rule(0, "in", "ACCEPT", "macro" to "DNS", "source" to "192.0.2.0/24"), rule(1, "in", "ACCEPT", *ssh))
            else -> listOf(rule(0, "in", "ACCEPT", *ssh))
        }
        val cards = if (guest.name == "gateway") listOf(FirewallCard("net0", true), FirewallCard("net1", false)) else listOf(FirewallCard("net0", true))
        return GuestFirewall(read(FirewallOptions(guest.name != "build-runner", "DROP", "ACCEPT")), read(cards), read(rules))
    }
    override suspend fun guestObjects(guest: Guest) = FirewallObjects(read(emptyList()), read(emptyList()))
}

/** Invented site links: two uplinks, WireGuard to three sites, probes and a small tailnet. */
internal fun siteDemoLinks(now: Instant): Map<Source, Snapshot?> {
    val read = now.minusSeconds(4)
    fun uplink(name: String, distance: Int, active: Boolean) = Link(name,
        "${if (active) "Active" else "Standby candidate"} · IPv4 · main · distance $distance", if (active) Signal.Selected else Signal.Candidate,
        route = Route("IPv4 · main", name, active, distance))
    fun site(name: String, host: Int, seconds: Long) = Link(name, "Router → wg-sites → 203.0.113.$host", Signal.Handshake, now.minusSeconds(seconds),
        detail = "Allowed addresses 10.20.$host.0/24")
    fun probe(host: String, delay: Double, loss: Double) = Link(host, "Router → Netwatch target", Signal.ProbeUp, delayMs = delay, lossPercent = loss)
    fun peer(name: String, via: String, signal: Signal) = Link(name, "This computer → $via", signal)
    val router = listOf(
        Report("IPv4 defaults", listOf(uplink("wan-fibre", 1, true), uplink("wan-lte", 5, false)), at = read),
        Report("Interfaces", listOf(Link("wan-fibre", "Router → WAN interface", Signal.Running, wan = true),
            Link("wan-lte", "Router → WAN interface", Signal.Running, wan = true), Link("ether3", "Router interface", Signal.Running),
            Link("ether4", "Router interface", Signal.Stopped)), at = read),
        Report("WireGuard", listOf(site("branch-office", 11, 41), site("workshop", 12, 96), site("holiday-home", 13, 74)), at = read),
        Report("Netwatch", listOf(probe("branch.example.test", 18.4, .0), probe("workshop.example.test", 63.0, 7.0)), at = read))
    val tailnet = Report("Peers", listOf(
        peer("pve-alpha", "Direct", Signal.PeerActive), peer("subnet-gw", "Direct · subnet router", Signal.PeerActive),
        peer("laptop-07", "Idle", Signal.PeerOnlineIdle), peer("friend-nas", "Idle", Signal.PeerOnlineIdle),
        peer("old-pbs", "Offline at control server", Signal.PeerOffline)), at = read)
    val fabric = listOf(
        Report("Zones", listOf(Link("sites", "Zone · evpn", Signal.Configuration)), at = read),
        Report("VNets", listOf(Link("office", "VNet · sites", Signal.Configuration)), at = read))
    return mapOf(Source.Tailnet to Snapshot(listOf(tailnet)),
        Source.Router to Snapshot(router, mapOf("IPv4 · main" to Election("IPv4 · main", setOf("wan-fibre"), now.minusSeconds(540), setOf("wan-lte")))),
        Source.Sdn to Snapshot(fabric))
}
