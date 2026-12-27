package local.ringleader.core.firewall

import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.SerializationException
import local.ringleader.core.*

/** Read surface shared by the live connection and the firewall page's offline fixtures. */
interface FirewallSource {
    fun refresh()
    suspend fun datacenter(): DatacenterFirewall
    suspend fun node(name: String): NodeFirewall
    suspend fun guest(guest: Guest): GuestFirewall
    suspend fun guestObjects(guest: Guest): FirewallObjects
}

/**
 * One cache per signed-in connection, reusing pinned transport and tickets.
 * https://pve.proxmox.com/pve-docs/api-viewer/index.html documents the GETs and their permissions:
 * datacenter options/rules/sets/aliases and group members use Sys.Audit at /,
 * group and macro indexes are open to authenticated users, node reads use Sys.Audit at /nodes/{node},
 * and both QEMU and LXC firewall/config reads use VM.Audit at /vms/{vmid}.
 */
class FirewallSession internal constructor(
    private val connection: Connection,
    private val clock: Clock,
    private val get: suspend (String) -> String,
) : FirewallSource {
    constructor(connection: Connection) : this(connection, Clock.systemUTC(), pinnedGet(connection))

    private data class Cached(
        val revision: Long,
        val result: FirewallRead<Any>,
    )

    private val revision = AtomicLong()
    private val cache = ConcurrentHashMap<String, Cached>()
    private val routeLocks = ConcurrentHashMap<String, Mutex>()
    private val requests = Semaphore(4)

    override fun refresh() { revision.incrementAndGet() }

    override suspend fun datacenter(): DatacenterFirewall = coroutineScope {
        val options = async { read("$cluster/options") { decodeOptions(it, false) } }
        val rules = async { rules(cluster) }
        val groups = async { groups() }
        val objects = async { objects(cluster) }
        val macros = async { read("$cluster/macros", ::decodeMacros) }
        DatacenterFirewall(options.await(), rules.await(), groups.await(), objects.await(), macros.await())
    }

    override suspend fun node(name: String): NodeFirewall = coroutineScope {
        val path = createNodePath(name) + "/firewall"
        val options = async { read("$path/options") { decodeOptions(it, true) } }
        val rules = async { rules(path) }
        NodeFirewall(options.await(), rules.await())
    }

    override suspend fun guest(guest: Guest): GuestFirewall = coroutineScope {
        val base = guestBase(guest)
        val options = async { read("$base/firewall/options") { decodeOptions(it, false) } }
        val cards = async { read("$base/config?current=1", ::decodeCards) }
        val rules = async { rules("$base/firewall") }
        GuestFirewall(options.await(), cards.await(), rules.await())
    }

    override suspend fun guestObjects(guest: Guest): FirewallObjects = objects("${guestBase(guest)}/firewall")

    private fun guestBase(guest: Guest) = boundGuestPath(connection, guest).removeSuffix("/status/current")

    private suspend fun groups(): FirewallRead<List<FirewallGroup>> =
        read("$cluster/groups") { decodeNames(it, "group") }.expand { names ->
            inBatches(names) { name -> FirewallGroup(name, read("$cluster/groups/$name", ::decodeRules)) }
        }

    private suspend fun objects(base: String): FirewallObjects = coroutineScope {
        val aliases = async { read("$base/aliases", ::decodeAliases) }
        val sets = read("$base/ipset") { decodeNames(it, "name") }.expand { names ->
            inBatches(names) { name -> FirewallSet(name, read("$base/ipset/$name", ::decodeMembers)) }
        }
        FirewallObjects(aliases.await(), sets)
    }

    private suspend fun rules(path: String): FirewallRead<List<FirewallRule>> = read("$path/rules", ::decodeRules)

    @Suppress("UNCHECKED_CAST") // Each private route always uses the same decoder.
    private suspend fun <T : Any> read(path: String, decode: (JsonElement) -> T): FirewallRead<T> {
        requireDirectRequest(connection)
        return routeLocks.computeIfAbsent(path) { Mutex() }.withLock {
            val wanted = revision.get()
            val previous = cache[path]
            val last = previous?.result as FirewallRead<T>?
            val reading = if (previous?.revision == wanted && last != null) last else {
                fetch(path, last, decode).also { cache[path] = Cached(wanted, it) }
            }
            val age = reading.readAt?.let { Duration.between(it, clock.instant()) }
            val problem = reading.problem ?: if (age != null && age >= firewallFreshness) FirewallProblem.Stale else null
            reading.copy(problem = problem)
        }
    }

    private suspend fun <T : Any> fetch(path: String, previous: FirewallRead<T>?, decode: (JsonElement) -> T): FirewallRead<T> =
        try {
            val data = requests.withPermit { firewallData(get(path)) }
            FirewallRead(decode(data), clock.instant())
        } catch (e: FirewallReplyProblem) {
            FirewallRead(previous?.value, previous?.readAt, e.problem)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GuestPermissionException) {
            FirewallRead(problem = FirewallProblem.Refused)
        } catch (e: SessionExpiredException) {
            throw e
        } catch (e: AnswerRefusedException) {
            FirewallRead(previous?.value, previous?.readAt, FirewallProblem.Malformed)
        } catch (e: SerializationException) {
            FirewallRead(previous?.value, previous?.readAt, FirewallProblem.Malformed)
        } catch (e: IOException) {
            FirewallRead(previous?.value, previous?.readAt, FirewallProblem.Failed)
        } catch (e: IllegalStateException) {
            val problem = when {
                e.message in setOf("The server returned HTTP 405.", "The server returned HTTP 501.") -> FirewallProblem.Unsupported
                e.message != endpointMissing -> FirewallProblem.Failed
                "/config?" in path -> FirewallProblem.Missing
                else -> FirewallProblem.Unsupported
            }
            FirewallRead(previous?.value, previous?.readAt, problem)
        }
}

private const val cluster = "/api2/json/cluster/firewall"
private const val endpointMissing = "This firewall read returned HTTP 404."
val firewallFreshness: Duration = Duration.ofMinutes(5)

private fun pinnedGet(connection: Connection): suspend (String) -> String {
    val transport = ProxmoxTransport()
    return { path -> runInterruptible(Dispatchers.IO) { transport.direct(connection, path, missing = endpointMissing, method = "GET") } }
}

private suspend fun <T, R> inBatches(values: List<T>, load: suspend (T) -> R): List<R> = coroutineScope {
    values.chunked(4).flatMap { batch -> batch.map { async { load(it) } }.awaitAll() }
}

private suspend fun <T, R> FirewallRead<T>.expand(readChildren: suspend (T) -> R): FirewallRead<R> =
    FirewallRead(value?.let { readChildren(it) }, readAt, problem)

/** Re-evaluate the age while the page is open without issuing any network request. */
fun <T> FirewallRead<T>.at(now: Instant): FirewallRead<T> =
    if (problem == null && readAt != null && Duration.between(readAt, now) >= firewallFreshness) copy(problem = FirewallProblem.Stale)
    else this

