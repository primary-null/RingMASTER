package local.ringleader.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.metrics.jsonNonNegative

private const val PDM_CLUSTERS = 1_000
private const val PDM_PROBLEMS = 20

/** When Datacenter Manager last collected one cluster or backup server. [last] is epoch seconds; null means never. */
data class PdmCollection(val scope: String, val last: Double?, val error: String? = null)

/** One backup server as it answered just now. */
data class PdmBackupStatus(
    val scope: String, val cpu: Double? = null, val wait: Double? = null, val load: List<Double> = emptyList(),
    val memory: Double? = null, val memoryTotal: Double? = null, val swap: Double? = null, val swapTotal: Double? = null,
    /** Its system disk. The stores are in [PdmResources.stores]. */
    val disk: Double? = null, val diskTotal: Double? = null, val uptime: Double? = null,
)

/** One Ceph warning. [muted] ones do not count towards the health. */
data class PdmCephProblem(val code: String, val summary: String, val muted: Boolean = false)

/** One Ceph cluster. [health] is Ceph's own word, such as HEALTH_WARN, and null when it is not known. */
data class PdmCephCluster(
    val id: String, val name: String, val health: String? = null, val used: Double? = null, val total: Double? = null,
    val osds: Int? = null, val osdsUp: Int? = null, val monitors: Int? = null, val monitorsInQuorum: Int? = null,
    /** The clusters its members belong to. */
    val scopes: List<String> = emptyList(), val problems: List<PdmCephProblem> = emptyList(),
)

private fun objects(body: String): Sequence<JsonObject> = when (val data = pdmData(body)) {
    null -> emptySequence()
    is JsonArray -> data.asSequence().take(PDM_CLUSTERS).mapNotNull { it as? JsonObject }
    else -> error("Datacenter Manager returned no list.")
}

private fun one(body: String): JsonObject = pdmData(body) as? JsonObject ?: error("Datacenter Manager returned no status.")

private fun JsonObject.whole(key: String): Int? = amount(key)?.takeIf { it <= Int.MAX_VALUE }?.toInt()

internal fun parsePdmCollection(body: String): List<PdmCollection> = objects(body).mapNotNull { row ->
    val scope = row.word("remote")?.let(::pdmScopeOrNull) ?: return@mapNotNull null
    PdmCollection(scope, row.size("last-collection") ?: row.size("last_collection"), row.word("error"))
}.distinctBy { it.scope }.toList()

internal fun parsePdmBackupStatus(scope: String, body: String): PdmBackupStatus {
    val row = one(body)
    val memory = row["memory"] as? JsonObject
    val swap = row["swap"] as? JsonObject
    val root = row["root"] as? JsonObject
    val load = (row["loadavg"] as? JsonArray).orEmpty().take(3).mapNotNull(::jsonNonNegative)
    return PdmBackupStatus(
        scope, row.amount("cpu"), row.amount("wait"), load.takeIf { it.size == 3 }.orEmpty(),
        memory?.amount("used"), memory?.size("total"), swap?.amount("used"), swap?.amount("total"),
        root?.amount("used"), root?.size("total"), row.amount("uptime"),
    )
}

private val cephHealth = Regex("[A-Z][A-Z_]{1,31}")
private fun JsonObject.health(): String? = word("health")?.takeIf { it.matches(cephHealth) }

/** The list never waits for a cluster: it shows what Datacenter Manager last heard, so every number may be missing. */
internal fun parsePdmCephClusters(body: String): List<PdmCephCluster> = objects(body).mapNotNull { row ->
    val id = row.word("cluster") ?: return@mapNotNull null
    PdmCephCluster(
        id, row.word("display-name") ?: id, row.health(), row.amount("bytes-used"), row.size("bytes-total"),
        row.whole("osds-total"), row.whole("osds-up"), row.whole("mons-total"), row.whole("mons-in-quorum"),
        (row["remotes"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.let(::pdmScopeOrNull) },
    )
}.distinctBy { it.id }.toList()

internal fun parsePdmCephSummary(id: String, body: String): PdmCephCluster {
    val row = one(body)
    val problems = (row["checks"] as? JsonArray).orEmpty().take(PDM_PROBLEMS).mapNotNull { element ->
        val check = element as? JsonObject ?: return@mapNotNull null
        PdmCephProblem(check.word("code") ?: return@mapNotNull null, check.word("summary").orEmpty(), (check["muted"] as? JsonPrimitive)?.content == "true")
    }
    return PdmCephCluster(
        id, id, row.health(), row.amount("bytes-used"), row.size("bytes-total"),
        row.whole("osds-total"), row.whole("osds-up"), row.whole("mons-total"), row.whole("mons-in-quorum"), problems = problems,
    )
}
