package local.ringleader.desktop

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import local.ringleader.core.Guest
import local.ringleader.core.profileFile

/** How several chosen tags combine. */
internal enum class TagMatch(val label: String, val help: String) {
    Any("Any of", "Guests with at least one of the chosen tags"),
    All("All of", "Guests with every chosen tag"),
    None("None of", "Guests with none of the chosen tags"),
}

internal fun tagsMatch(tags: List<String>, wanted: List<String>, match: TagMatch): Boolean = when {
    wanted.isEmpty() -> true
    match == TagMatch.Any -> wanted.any(tags::contains)
    match == TagMatch.All -> tags.containsAll(wanted)
    else -> wanted.none(tags::contains)
}

/** The fleet filter segments with their counts. Counts honour the search, like the list. Other appears while a guest is in it (or it is selected). */
internal fun fleetSegments(guests: List<Guest>, search: String, filter: String): List<Pair<String, Int>> {
    fun count(name: String) = guests.count { guestVisible(it, name, search) }
    val segments = listOf("All", "Running", "Stopped", "Templates").map { it to count(it) }
    return if (filter == "Other" || guests.any(::guestOtherStatus)) segments + ("Other" to count("Other")) else segments
}

/** Every tag of [guests] with how many carry it: the chosen ones first, then the most used. A chosen tag stays listed at 0. */
internal fun tagFacets(guests: List<Guest>, chosen: List<String>): List<Pair<String, Int>> {
    val counts = guests.flatMap { it.tags }.groupingBy { it }.eachCount()
    val rest = counts.entries.filter { it.key !in chosen }
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.key })
    return chosen.map { it to (counts[it] ?: 0) } + rest.map { it.key to it.value }
}

/** What the Fleet page shows and in which order. A saved view is this with a name. */
internal data class FleetView(
    val name: String = "",
    val status: String = "All",
    val search: String = "",
    val tags: List<String> = emptyList(),
    val match: TagMatch = TagMatch.Any,
    val byTag: Boolean = false,
    val sort: String = "ID",
    val descending: Boolean = false,
)

private val viewStatuses = listOf("All", "Running", "Stopped", "Templates", "Other")
private val viewSorts = listOf("ID", "Name", "CPU", "Memory", "Net", "Uptime")
internal const val VIEW_NAME_MAX = 40
internal const val VIEW_LIMIT = 50
internal const val VIEWS_UNREADABLE = "Saved Fleet views could not be read. The file is left untouched, so views cannot be saved."

/** Saved views in `fleet-views.json`, beside the profiles. They hold filters only, never an address or a secret. */
internal class FleetViewStore(private val file: Path = profileFile().resolveSibling("fleet-views.json")) {
    private var unreadable = false
    var views by mutableStateOf(emptyList<FleetView>())
        private set
    /** The name of the view that was chosen last. It opens again with the next connection. */
    var current by mutableStateOf<String?>(null)
        private set

    init { load() }

    /** Why [name] cannot be used for a new view, or null. */
    fun nameError(name: String): String? {
        val clean = name.trim()
        return when {
            unreadable -> VIEWS_UNREADABLE
            clean.isEmpty() -> "Enter a name."
            clean.length > VIEW_NAME_MAX -> "Use at most $VIEW_NAME_MAX characters."
            clean.any { it.isISOControl() } -> "Use plain text."
            views.any { it.name.equals(clean, true) } -> "A view with this name already exists."
            views.size >= VIEW_LIMIT -> "There are already $VIEW_LIMIT views. Delete one first."
            else -> null
        }
    }

    fun add(view: FleetView): String? {
        nameError(view.name)?.let { return it }
        val named = view.copy(name = view.name.trim())
        views = (views + named).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        current = named.name
        save()
        return null
    }

    fun replace(view: FleetView) {
        views = views.map { if (it.name == view.name) view else it }
        save()
    }

    fun delete(name: String) {
        views = views.filterNot { it.name == name }
        if (current == name) current = null
        save()
    }

    fun choose(name: String?) {
        if (current == name) return
        current = name
        save()
    }

    private fun load() {
        if (!Files.isRegularFile(file)) return
        try {
            val root = Json.parseToJsonElement(Files.readString(file)).jsonObject
            if (ConfigSchemas.newer(file, root["version"]?.jsonPrimitive?.intOrNull ?: 1)) { unreadable = true; return }
            views = root["views"]?.jsonArray.orEmpty().mapNotNull { (it as? JsonObject)?.let(::readView) }.distinctBy { it.name }
            current = root["current"]?.jsonPrimitive?.contentOrNull?.takeIf { name -> views.any { it.name == name } }
        } catch (e: IOException) { refuse(e) }
        catch (e: SerializationException) { refuse(e) }
        catch (e: IllegalArgumentException) { refuse(e) }
    }

    private fun refuse(cause: Exception) {
        unreadable = true
        SaveStatus.notice("$VIEWS_UNREADABLE (${cause.javaClass.simpleName})")
    }

    private fun readView(row: JsonObject): FleetView? {
        fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
        fun flag(key: String) = (row[key] as? JsonPrimitive)?.booleanOrNull == true
        val name = text("name")?.takeIf { it.isNotBlank() } ?: return null
        return FleetView(name, text("status")?.takeIf { it in viewStatuses } ?: "All", text("search").orEmpty(),
            (row["tags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.distinct(),
            TagMatch.entries.firstOrNull { it.name == text("match") } ?: TagMatch.Any, flag("byTag"),
            text("sort")?.takeIf { it in viewSorts } ?: "ID", flag("descending"))
    }

    private fun save() {
        if (unreadable || !ConfigSchemas.writable(file)) return
        val body = buildJsonObject {
            put("version", 1)
            put("current", current)
            putJsonArray("views") {
                views.forEach { view ->
                    addJsonObject {
                        put("name", view.name); put("status", view.status); put("search", view.search)
                        putJsonArray("tags") { view.tags.forEach { add(it) } }
                        put("match", view.match.name); put("byTag", view.byTag)
                        put("sort", view.sort); put("descending", view.descending)
                    }
                }
            }
        }
        runCatching {
            Files.createDirectories(file.parent)
            val temp = Files.createTempFile(file.parent, "fleet-views-", ".tmp")
            try {
                Files.writeString(temp, body.toString())
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally { Files.deleteIfExists(temp) }
        }.onFailure { SaveStatus.report("Fleet views", it) }
    }
}

/** The Fleet page's tags, grouping and sorting while the app runs. The search and the status filter live in the window. */
@Stable internal class FleetLens(val store: FleetViewStore? = null) {
    var tags by mutableStateOf(emptyList<String>())
    var match by mutableStateOf(TagMatch.Any)
    var byTag by mutableStateOf(false)
    var sort by mutableStateOf("ID")
    var descending by mutableStateOf(false)

    val saved: FleetView? get() = store?.let { s -> s.views.firstOrNull { it.name == s.current } }

    fun shows(guest: Guest) = tagsMatch(guest.tags, tags, match)
    fun toggle(tag: String) { tags = if (tag in tags) tags - tag else tags + tag }
    fun clearTags() { tags = emptyList(); match = TagMatch.Any }
    fun view(name: String, search: String, status: String) = FleetView(name, status, search.trim(), tags, match, byTag, sort, descending)

    fun apply(view: FleetView) {
        tags = view.tags; match = view.match; byTag = view.byTag; sort = view.sort; descending = view.descending
    }

    /** What a new connection starts with. The caller takes over the search and the status. */
    fun restart(): FleetView = (saved ?: FleetView()).also(::apply)
}
