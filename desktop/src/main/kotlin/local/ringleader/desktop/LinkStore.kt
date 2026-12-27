package local.ringleader.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import local.ringleader.core.linked.LinkChoice
import local.ringleader.core.linked.LinkMode
import local.ringleader.core.profileFile

internal const val LINKS_UNREADABLE = "Linked server choices could not be read. The file is left untouched, so new choices last until RingMASTER closes."

/** How each Datacenter Manager is used with the direct connections, in `linked-servers.json` beside the profiles. It holds addresses, never a secret. */
internal class LinkStore(private val file: Path = profileFile().resolveSibling("linked-servers.json")) {
    private var unreadable = false
    var choices by mutableStateOf(emptyMap<String, LinkChoice>())
        private set

    init { load() }

    fun of(origin: String): LinkChoice = choices[origin] ?: LinkChoice()

    fun put(origin: String, choice: LinkChoice) {
        if (choices[origin] == choice) return
        choices = choices + (origin to choice)
        save()
    }

    private fun load() {
        if (!Files.isRegularFile(file)) return
        try {
            val root = Json.parseToJsonElement(Files.readString(file)).jsonObject
            if (ConfigSchemas.newer(file, root["version"]?.jsonPrimitive?.intOrNull ?: 1)) { unreadable = true; return }
            choices = root["managers"]?.jsonObject.orEmpty().mapValues { (_, row) -> readChoice(row.jsonObject) }
        } catch (e: IOException) { refuse(e) }
        catch (e: SerializationException) { refuse(e) }
        catch (e: IllegalArgumentException) { refuse(e) }
    }

    private fun refuse(cause: Exception) {
        unreadable = true
        SaveStatus.notice("$LINKS_UNREADABLE (${cause.javaClass.simpleName})")
    }

    private fun texts(value: JsonElement?): Set<String> = (value as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()

    private fun readChoice(row: JsonObject) = LinkChoice(
        LinkMode.entries.firstOrNull { it.name == (row["mode"] as? JsonPrimitive)?.contentOrNull },
        texts(row["separate"]), texts(row["asked"]), (row["confirmed"] as? JsonObject).orEmpty().mapValues { texts(it.value) })

    private fun save() {
        if (unreadable || !ConfigSchemas.writable(file)) return
        val body = buildJsonObject {
            put("version", 1)
            putJsonObject("managers") {
                choices.forEach { (origin, choice) ->
                    putJsonObject(origin) {
                        put("mode", choice.mode?.name)
                        putJsonArray("separate") { choice.separate.forEach { add(it) } }
                        putJsonArray("asked") { choice.asked.forEach { add(it) } }
                        putJsonObject("confirmed") { choice.confirmed.forEach { (scope, origins) -> putJsonArray(scope) { origins.forEach { add(it) } } } }
                    }
                }
            }
        }
        runCatching {
            Files.createDirectories(file.parent)
            val temp = Files.createTempFile(file.parent, "linked-servers-", ".tmp")
            try {
                Files.writeString(temp, body.toString())
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally { Files.deleteIfExists(temp) }
        }.onFailure { SaveStatus.report("Linked servers", it) }
    }
}
