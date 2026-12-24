package local.ringleader.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UpgradePhase { Preparing, Downloading, Installing, Finishing, Done, Failed }
enum class UpgradeQuestionKind { Proceed, ConfigFile, Unknown }

/** [prompt] is the question as the node printed it. [file] is set only for a configuration file question. */
data class UpgradeQuestion(val kind: UpgradeQuestionKind, val prompt: String, val file: String? = null)

data class UpgradeProgress(
    val phase: UpgradePhase = UpgradePhase.Preparing,
    /** Packages to install or upgrade, from apt's summary. Null until apt has printed it. */
    val total: Int? = null,
    val removing: Int = 0,
    val downloaded: Int = 0,
    val configured: Int = 0,
    val current: String? = null,
    val question: UpgradeQuestion? = null,
    val errors: List<String> = emptyList(),
    val rebootAdvised: Boolean = false,
    /** A full-screen dialog or a pager is on screen: only the terminal can show and answer it. */
    val needsTerminal: Boolean = false,
) {
    val ended: Boolean get() = phase == UpgradePhase.Done || phase == UpgradePhase.Failed
}

private const val LINE_LIMIT = 8192
private const val ERROR_LIMIT = 20
/** This many cursor jumps without a new line is a drawn dialog, not a log. */
private const val DIALOG_JUMPS = 6

private val summary = Regex("^(\\d+) upgraded, (\\d+) newly installed,.*?(\\d+) to remove and \\d+ not upgraded")
private val newSummary = Regex("^\\s*Upgrading: (\\d+), Installing: (\\d+), Removing: (\\d+), Not Upgrading: \\d+")
private val fetched = Regex("^Get:(\\d+) ")
private val installing = Regex("^(?:Unpacking|Setting up|Removing) (\\S+) \\(")
private val configuredLine = Regex("^Setting up (\\S+) \\(")
private val configFile = Regex("^Configuration file '([^']+)'")
private val configQuestion = Regex("^\\*\\*\\* .+ \\(Y/I/N/O/D/Z\\) \\[default=[A-Z]] \\?\\s*$")
private val proceedQuestion = Regex("^(?:Do you want to continue|Continue)\\? \\[Y/n]\\s*$")
private val errorLine = Regex("^(?:E: |dpkg: error|Errors were encountered while processing)")
private val shellPrompt = Regex("^root@[A-Za-z0-9.-]+:[^ #]*# ?")
private val progressLine = Regex(
    "^(?:Get:|Hit:|Ign:|Fetched|Unpacking|Setting up|Preparing|Processing|Selecting|Removing|Reading|Building|\\(Reading|\\d+%)")
private val waitingLine = Regex("[?:\\]]\\s*$|\\[y/N]|\\[Y/n]|\\([yY]/[nN]\\)|^Press |\\(END\\)")
private val fullScreen = setOf("?1049", "?1047", "?47")

/**
 * Turns the text of Proxmox's upgrade terminal into progress and questions. It only reads: it sends nothing and answers
 * nothing. The phase never becomes Done because the text stopped, only because the node said the upgrade ended.
 */
class UpgradeOutputReader {
    private enum class Mode { Text, Escape, Csi, Osc, OscEscape, Charset }
    private var mode = Mode.Text
    private val parameters = StringBuilder()
    private val line = StringBuilder()
    private var returned = false
    private var jumps = 0
    private var alternate = false
    private var dialog = false
    private var started = false
    private var aborted = false
    private var shell = false
    private var file: String? = null
    private val downloads = mutableSetOf<Int>()
    private val packages = mutableSetOf<String>()
    var progress = UpgradeProgress()
        private set

    fun feed(text: String): UpgradeProgress {
        text.forEach(::take)
        settle()
        return progress
    }

    /** The node has been silent for a while: an unfinished line that seems to wait for an answer becomes a question. */
    fun quiet(): UpgradeProgress {
        val text = line.toString().trim()
        if (!progress.ended && !progress.needsTerminal && progress.question == null && text.isNotEmpty() &&
            !progressLine.containsMatchIn(text) && !shellPrompt.containsMatchIn(text) && waitingLine.containsMatchIn(text)
        ) progress = progress.copy(question = UpgradeQuestion(UpgradeQuestionKind.Unknown, text))
        return progress
    }

    private fun take(c: Char) {
        when (mode) {
            Mode.Escape -> mode = when (c) {
                '[' -> { parameters.clear(); Mode.Csi }
                ']' -> Mode.Osc
                '(', ')' -> Mode.Charset
                else -> Mode.Text
            }
            Mode.Charset -> mode = Mode.Text
            Mode.Osc -> if (c == '\u0007') mode = Mode.Text else if (c == '\u001b') mode = Mode.OscEscape
            Mode.OscEscape -> mode = if (c == '\\') Mode.Text else Mode.Osc
            Mode.Csi -> if (c in '@'..'~') { mode = Mode.Text; control(c) } else if (parameters.length < 32) parameters.append(c)
            Mode.Text -> when {
                c == '\u001b' -> mode = Mode.Escape
                c == '\n' -> finishLine()
                c == '\r' -> returned = true
                c == '\b' -> if (line.isNotEmpty()) line.setLength(line.length - 1)
                c.isISOControl() && c != '\t' -> Unit
                else -> {
                    // A lone carriage return starts the line again: apt redraws its percentage that way.
                    if (returned) { line.clear(); returned = false }
                    if (line.length < LINE_LIMIT) line.append(c)
                }
            }
        }
    }

    private fun control(final: Char) {
        when (final) {
            'h', 'l' -> if (parameters.toString() in fullScreen) { alternate = final == 'h'; line.clear() }
            'H', 'f' -> if (++jumps >= DIALOG_JUMPS) dialog = true
        }
    }

    private fun finishLine() {
        val text = line.toString().trimEnd()
        line.clear(); returned = false; jumps = 0
        if (progressLine.containsMatchIn(text)) dialog = false
        if (!alternate && !dialog && !shell) read(text)
    }

    private fun read(text: String) {
        if (shellPrompt.containsMatchIn(text) || text.equals("starting shell", ignoreCase = true)) return reachedShell()
        if (text.contains("consider rebooting", ignoreCase = true)) progress = progress.copy(rebootAdvised = true)
        if (progress.ended) return
        (summary.find(text) ?: newSummary.find(text))?.let {
            val (upgraded, added, removed) = it.destructured
            started = true
            progress = progress.copy(total = upgraded.toInt() + added.toInt(), removing = removed.toInt())
        }
        if (text.startsWith("Reading package lists")) started = true
        fetched.find(text)?.let {
            downloads += it.groupValues[1].toInt()
            val phase = if (progress.phase == UpgradePhase.Preparing) UpgradePhase.Downloading else progress.phase
            progress = progress.copy(phase = phase, downloaded = downloads.size)
        }
        configuredLine.find(text)?.let { packages += it.groupValues[1].substringBefore(':') }
        installing.find(text)?.let {
            started = true
            progress = progress.copy(phase = UpgradePhase.Installing, current = it.groupValues[1].substringBefore(':'), configured = packages.size)
        }
        if (text.startsWith("Processing triggers for")) progress = progress.copy(phase = UpgradePhase.Finishing, current = null)
        configFile.find(text)?.let { file = it.groupValues[1] }
        if (text == "Abort.") aborted = true
        if (errorLine.containsMatchIn(text) && progress.errors.size < ERROR_LIMIT) progress = progress.copy(errors = progress.errors + text.take(400))
        if (text.contains("Your System is up-to-date", ignoreCase = true) || text.contains("System not fully up to date", ignoreCase = true)) end()
    }

    private fun end() {
        if (progress.ended) return
        progress = progress.copy(phase = if (aborted || progress.errors.isNotEmpty()) UpgradePhase.Failed else UpgradePhase.Done, current = null)
    }

    /** A shell before apt has said anything is not the end of an upgrade. */
    private fun reachedShell() {
        if (!started && !progress.ended) return
        end()
        shell = true
    }

    /** What the unfinished line means. Decided once per chunk, from the line alone, so chunk borders do not matter. */
    private fun settle() {
        val screen = (alternate || dialog) && !progress.ended
        val text = if (screen) "" else line.toString()
        if (shellPrompt.matches(text)) reachedShell()
        val asked = progress.question
        val question = when {
            progress.ended || screen -> null
            proceedQuestion.matches(text) -> UpgradeQuestion(UpgradeQuestionKind.Proceed, text.trim())
            configQuestion.matches(text) -> UpgradeQuestion(UpgradeQuestionKind.ConfigFile, text.trim(), file)
            asked?.kind == UpgradeQuestionKind.Unknown && text.trim().startsWith(asked.prompt) -> asked
            else -> null
        }
        progress = progress.copy(question = question, needsTerminal = screen)
    }
}

/** Follows one upgrade terminal. Fed by the websocket thread, read by the screen. */
class UpgradeRun(private val nanoTime: () -> Long = System::nanoTime) {
    private val reader = UpgradeOutputReader()
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
    private var held = ByteArray(0)
    private var lastOutput = nanoTime()
    private val mutable = MutableStateFlow(UpgradeProgress())
    val progress = mutable.asStateFlow()

    @Synchronized internal fun accept(bytes: ByteArray) {
        lastOutput = nanoTime()
        val input = java.nio.ByteBuffer.wrap(held + bytes)
        val output = java.nio.CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, output, false)
        held = ByteArray(input.remaining()).also(input::get)
        mutable.value = reader.feed(output.flip().toString())
    }

    /** Called about once a second while the upgrade is on screen. */
    @Synchronized fun tick() {
        if (nanoTime() - lastOutput > QUIET_NANOS) mutable.value = reader.quiet()
    }

    private companion object { const val QUIET_NANOS = 4_000_000_000L }
}
