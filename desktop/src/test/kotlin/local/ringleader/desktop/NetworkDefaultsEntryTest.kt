package local.ringleader.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * NetworkDefaults.install() has to run before anything resolves a name or connects in the desktop and browser modes.
 */
class NetworkDefaultsEntryTest {
    @Test fun desktopAndWebInstallNetworkDefaultsBeforeAnythingElse() {
        val text = File("src/main/kotlin/local/ringleader/desktop/Main.kt").readText(Charsets.UTF_8)
        val body = text.substringAfter("fun main(args: Array<String>) {")
        val statements = body.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }
        assertEquals(listOf(
            "if (args.size == 1 && args[0] == \"--mcp\") {",
            "McpBridge.start()",
            "return",
            "}",
            "NetworkDefaults.install()",
        ), statements.take(5), "desktop and web install network defaults immediately after the MCP branch")
    }

    @Test fun noOtherProgramEntryPointStartsWithoutIt() {
        val entries = listOf(File("src/main/kotlin"), File("../core/src/main/kotlin")).flatMap { root ->
            assertTrue(root.isDirectory, "Missing source folder ${root.path}")
            root.walkTopDown().filter { it.isFile && it.extension == "kt" && Regex("""^\s*(@JvmStatic\s+)?fun main\(""", RegexOption.MULTILINE).containsMatchIn(it.readText(Charsets.UTF_8)) }.map { it.name }.toList()
        }.sorted()
        // ReleaseTool.kt signs update manifests offline and never opens a connection; NetworkSelfCheck.kt installs the defaults itself.
        assertEquals(listOf("Main.kt", "NetworkSelfCheck.kt", "ReleaseTool.kt"), entries, "a new entry point must call NetworkDefaults.install() first, then be added here")
    }
}
