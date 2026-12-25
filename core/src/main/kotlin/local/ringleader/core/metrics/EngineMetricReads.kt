package local.ringleader.core.metrics

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.GuestRadioGateway
import local.ringleader.core.InventoryGateway
import local.ringleader.core.LiveInventoryGateway
import local.ringleader.core.ResourceId
import local.ringleader.core.UploadCancel
import local.ringleader.core.guesthelper.EngineMetricsReply
import local.ringleader.core.guesthelper.GuestHelperClient
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperIdentity
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPairings
import local.ringleader.core.guesthelper.GuestHelperPlace

/** The paired Engines as [EngineMetricFeed] asks them. The app's is [PairedEngineMetrics]; tests make up their own. */
interface EngineMetricReads {
    /** Moves on every pairing, unpairing and good check. */
    val changes: StateFlow<Int>
    /** The pairings on guests and nodes that can work: their token is still there. */
    fun links(): List<GuestHelperLink>
    /** Asks the Engine who it is and remembers its version. */
    suspend fun identify(link: GuestHelperLink): GuestHelperIdentity
    suspend fun metrics(link: GuestHelperLink, since: Long, step: Int): EngineMetricsReply
}

/** A gateway of the app that knows the paired Engines as well. A workspace gets them through it, with nothing more to pass. */
interface EngineMetricCarrier { val engineMetrics: EngineMetricReads? }

/** Only a workspace over the live inventory reads Engines: one over made-up data contacts nothing. */
internal fun engineReadsFor(inventory: InventoryGateway, radios: GuestRadioGateway): EngineMetricReads? =
    if (inventory is LiveInventoryGateway) (radios as? EngineMetricCarrier)?.engineMetrics else null

/** What a pairing's charts belong to in the session with [server], or null: another server's Engine is not this session's. */
internal fun engineTarget(place: GuestHelperPlace, server: String?): MetricTarget? = when (place) {
    is GuestHelperPlace.Guest -> if (place.remote != server) null
        else MetricTarget.Guest(ResourceId(place.remote, place.guest.scope, place.guest.kind, place.guest.vmid))
    is GuestHelperPlace.Node -> if (place.remote != server) null else MetricTarget.Node(place.node, place.scope)
    is GuestHelperPlace.Wsl -> null
}

/**
 * Reads metrics over the saved pairings: the pinned certificate, the token taken from its safe for each request, one fresh
 * connection each. There is one for the whole app, so what it remembers holds for every session: after a refused token or a
 * changed certificate nothing is sent to that Engine again until it is paired anew, or until a check the person started was
 * answered. The Engine locks out a computer after a few wrong tokens.
 */
class PairedEngineMetrics(private val pairings: GuestHelperPairings, override val changes: StateFlow<Int>) : EngineMetricReads {
    private class Refusal(val failure: GuestHelperFailure, val message: String, val lastSeen: Instant?)

    private val refused = ConcurrentHashMap<String, Refusal>()

    override fun links(): List<GuestHelperLink> = pairings.list().filter { it.place !is GuestHelperPlace.Wsl && pairings.hasToken(it) }

    override suspend fun identify(link: GuestHelperLink): GuestHelperIdentity = reach(link) { client, cancel ->
        // Not saving it only leaves the older version in Settings.
        client.whoami(cancel).also { pairings.seen(link.id, it) }
    }

    override suspend fun metrics(link: GuestHelperLink, since: Long, step: Int): EngineMetricsReply =
        reach(link) { client, cancel -> client.metrics(since, step, cancel) }

    /** One request off the caller's thread. Its connection is closed at once when the caller is cancelled. */
    private suspend fun <T> reach(link: GuestHelperLink, ask: (GuestHelperClient, UploadCancel) -> T): T = withContext(Dispatchers.IO) {
        refused[link.id]?.let { earlier ->
            if (pairings.link(link.id)?.lastSeen != earlier.lastSeen) refused.remove(link.id, earlier)
            else throw GuestHelperException(earlier.failure, earlier.message)
        }
        val cancel = UploadCancel()
        val closer = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { cancel.cancel() } }
        try {
            ask(pairings.client(link), cancel)
        } catch (e: GuestHelperException) {
            ensureActive()
            if (e.failure in FINAL) refused[link.id] = Refusal(e.failure, e.message.orEmpty(), pairings.link(link.id)?.lastSeen)
            throw e
        } finally {
            closer.cancel()
        }
    }

    internal companion object {
        /** A lockout means the token was wrong too: the Engine always answers the right one. */
        val FINAL = setOf(GuestHelperFailure.WrongToken, GuestHelperFailure.LockedOut, GuestHelperFailure.CertificateChanged)
    }
}
