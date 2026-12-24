package local.ringleader.core

const val AI_STORAGE_FIELD_MAX_LENGTH: Int = 40
const val AI_STORAGE_NODE_LIMIT: Int = 32

/** Plain fill level reusing [StorageModel]'s 85% / 95% thresholds. */
enum class AiStorageLevel(val apiName: String) {
    Normal("normal"),
    High("high"),
    Critical("critical");
}

internal fun FillLevel.toAiStorageLevel(): AiStorageLevel = when (this) {
    FillLevel.Normal -> AiStorageLevel.Normal
    FillLevel.High -> AiStorageLevel.High
    FillLevel.Critical -> AiStorageLevel.Critical
}

/** Optional filters applied in memory after shared-storage grouping and before the 200-row cap. */
data class AiStorageFilters(
    val node: String? = null,
    val remote: String? = null,
    val onlyNearlyFull: Boolean = false,
)

/**
 * One distinct storage entry from `storage(connection, filters)`.
 * Shared storages seen from several nodes appear once with all their [nodes], so space is not counted twice.
 * Missing or inconsistent server numbers stay null, never 0.
 */
data class AiStorageSummary(
    val name: String,
    val node: String?,
    val nodes: List<String>,
    val remote: String?,
    val type: String?,
    val shared: Boolean?,
    val status: String?,
    val usedBytes: Long?,
    val totalBytes: Long?,
    val percentUsed: Double?,
    val level: AiStorageLevel?,
    val nodesDisagree: Boolean = false,
    val omittedNodes: Int = 0,
)

/**
 * Totals across distinct matching storages. [usedBytes], [totalBytes], [percentUsed], and [level] are set
 * only when [partial] is false (all numbers known, no skipped rows, no relevant missing remotes).
 */
data class AiStorageTotals(
    val distinctStorages: Int,
    val knownStorages: Int,
    val unknownStorages: Int,
    val partial: Boolean,
    val usedBytes: Long?,
    val totalBytes: Long?,
    val percentUsed: Double?,
    val level: AiStorageLevel?,
    val note: String? = null,
)

/** Bounded, stably ordered storage list with distinct-storage totals, skipped-row count, and missing PDM remotes. */
data class AiStorageList(
    val storages: List<AiStorageSummary>,
    val omitted: Int,
    val skippedRows: Int,
    val totals: AiStorageTotals,
    val missingRemotes: List<String> = emptyList(),
    /** Storages left out by the nearly-full filter because their fill level is unknown. */
    val unknownLeftOut: Int = 0,
)
