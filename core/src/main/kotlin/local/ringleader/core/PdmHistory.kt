package local.ringleader.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import local.ringleader.core.metrics.MetricTarget

internal const val PDM_HISTORY_NONE = "This connection has no history to read."
internal const val PDM_HISTORY_TWICE = "This name does not belong to exactly one cluster. Open it from its cluster."
internal const val PDM_HISTORY_UNLISTED = "Datacenter Manager does not list this."
internal const val PDM_HISTORY_DENIED = "Not permitted for this token"

/**
 * History through Datacenter Manager, for one session: what may be asked, which cluster a name means, and what an error means
 * for the session. It shares the workspace's dispatcher and holds nothing.
 */
internal class PdmHistory(
    private val state: StateFlow<WorkspaceState>,
    private val connection: () -> Connection?,
    private val reads: PdmMetricReads?,
    private val expire: (epoch: Long) -> Unit,
) {
    /** Datacenter Manager's to answer or to refuse: the session is one, or what is asked about lives in a cluster of one. */
    fun owns(node: String?, guest: Guest?, scope: String): Boolean =
        state.value.kind == PDM_KIND || connection()?.kind == PDM_KIND || scope.isNotEmpty() || (node == null && !guest?.scope.isNullOrEmpty())

    /** The guest, or the node called [node] in [scope]; without a [scope] the only cluster that has such a node. */
    fun target(guest: Guest?, node: String?, scope: String): MetricTarget? = when {
        node != null -> MetricTarget.Node(node, scope.ifEmpty { only { r -> r.nodes.any { it == node } } ?: return null })
        guest != null -> MetricTarget.Guest(guest.resource)
        else -> null
    }

    fun storage(node: String, storage: String, scope: String): MetricTarget.Storage? = MetricTarget.Storage(
        node, storage, scope.ifEmpty { only { r -> r.resources.storage.any { it.node == node && it.id == storage } } ?: return null },
    )

    private fun only(has: (FleetRemote) -> Boolean): String? = state.value.overview?.remotes.orEmpty().filter(has).singleOrNull()?.scope

    /** Null when the read may be sent; otherwise the sentence to show, and nothing is sent. */
    fun refusal(target: MetricTarget?): String? {
        val now = state.value
        val open = connection()
        return when {
            open == null || !now.connected -> HISTORY_NOT_CONNECTED
            now.kind != PDM_KIND || open.kind != PDM_KIND -> HISTORY_OTHER_CONNECTION
            reads == null -> PDM_HISTORY_NONE
            now.stale -> HISTORY_STALE
            // Without a cluster the name was not found in exactly one of them.
            target == null -> PDM_HISTORY_TWICE
            else -> if (listed(target, now.overview ?: return HISTORY_STALE)) null else PDM_HISTORY_UNLISTED
        }
    }

    /** A name the token cannot see is not asked for. */
    private fun listed(target: MetricTarget, overview: Overview): Boolean {
        fun remote(scope: String) = overview.remotes.singleOrNull { it.scope == scope }
        return when (target) {
            is MetricTarget.Guest -> overview.guests.any { it.resource == target.resource }
            is MetricTarget.Node -> remote(target.scope)?.nodes.orEmpty().any { it == target.name }
            is MetricTarget.Storage -> remote(target.scope)?.resources?.storage.orEmpty().any { it.node == target.node && it.id == target.storage }
            is MetricTarget.Backup -> remote(target.scope)?.let { r ->
                r.product == "pbs" && (target.store == null || r.resources.stores.any { it.name == target.store })
            } == true
            is MetricTarget.Inside -> false
        }
    }

    suspend fun points(open: Connection, target: MetricTarget?, timeframe: String, cf: String): List<HistoryPoint> =
        (reads ?: error(PDM_HISTORY_NONE)).history(open, target ?: error(PDM_HISTORY_TWICE), timeframe, cf)

    /** One read for a chart. It never throws for a refusal or a failure; that is the section's error. */
    suspend fun read(target: MetricTarget?, timeframe: String, cf: String): InspectionSection<List<HistoryPoint>> {
        refusal(target)?.let { return InspectionSection(error = it) }
        val open = connection() ?: return InspectionSection(error = HISTORY_NOT_CONNECTED)
        val epoch = state.value.connectionEpoch
        return try {
            InspectionSection(points(open, target, timeframe, cf))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionExpiredException) {
            expire(epoch)
            InspectionSection(error = e.message ?: "The server refused this session. Connect again.")
        } catch (e: GuestPermissionException) {
            InspectionSection(error = PDM_HISTORY_DENIED)
        } catch (e: Exception) {
            InspectionSection(error = readableError(e))
        }
    }
}
