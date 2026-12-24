@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package local.ringleader.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import local.ringleader.core.AiActivityEntry
import local.ringleader.core.AiActivityLog
import local.ringleader.core.AiActivityOutcome
import local.ringleader.core.AiActivitySnapshot
import local.ringleader.core.AiConnectionRow
import local.ringleader.core.AiConnectionStatus
import local.ringleader.core.AiSharingService
import local.ringleader.core.AiSharingSnapshot
import local.ringleader.core.ConnectionProfile
import local.ringleader.core.PDM_KIND
import local.ringleader.core.VaultStatus
import local.ringleader.core.connectionKindLabel

internal const val AI_SHARING_DESCRIPTION =
    "AI apps on this computer can read connection labels, nodes, and guest status for shared connections. " +
        "What an AI app reads is sent to the company behind that AI app."

internal const val AI_PVE_TOKEN_STEPS =
    "In Proxmox VE, open Datacenter > Permissions > API Tokens. Add a token just for AI and keep Privilege Separation on. " +
        "Then, under Permissions, give that token the role PVEAuditor on the path /. " +
        "Its user needs at least the same access."

internal const val AI_PDM_TOKEN_STEPS =
    "In Proxmox Datacenter Manager, add an API token just for AI. Then give that token the role Auditor on the path /. " +
        "Its user needs at least the same access."

internal const val AI_CLIENT_SETUP_NOTE =
    "Paste one of these into your AI app. RingMASTER never edits other apps' files."

internal const val AI_EMPTY_CONNECTIONS =
    "No saved connections yet. Save a Proxmox VE or PDM connection on the Desk first."

internal const val AI_EMPTY_ACTIVITY = "No AI activity recorded yet."
internal const val AI_ACTIVITY_PAGE_SIZE = 10

internal class AiSharingController(
    val service: AiSharingService,
    private val disconnectChannel: () -> Boolean,
    val programPath: String = ringmasterProgramPath(),
    val copyToClipboard: (String) -> Unit = ::copyTextToSystemClipboard,
    val activity: AiActivityLog? = null,
    val timeZone: ZoneId = ZoneId.systemDefault(),
    val inventory: (ConnectionProfile) -> List<AiHideChoice> = { emptyList() },
) {
    suspend fun disconnectAi(): Result<Unit> {
        // Sharing goes off first, so it stays off even if this window closes while sessions are still ending.
        val saved = service.disconnectAi()
        withContext(NonCancellable + Dispatchers.IO) { disconnectChannel() }
        return saved
    }
}

internal val LocalAiSharing = staticCompositionLocalOf<AiSharingController?> { null }

internal data class AiAppsInitialForm(
    val profileId: String,
    val tokenId: String = "",
    val resultMessage: String? = null,
    val resultIsError: Boolean = false,
    val checking: Boolean = false,
)

internal fun ringmasterProgramPath(
    jpackagePath: String? = System.getProperty("jpackage.app-path"),
    processCommand: String? = runCatching { ProcessHandle.current().info().command().orElse(null) }.getOrNull(),
    osName: String = System.getProperty("os.name").orEmpty(),
): String {
    val candidate = jpackagePath?.trim()?.takeIf { it.isNotEmpty() }
        ?: processCommand?.trim()?.takeIf { it.isNotEmpty() && !isJavaLauncher(it) }
    if (candidate != null) return candidate
    return if (osName.lowercase().startsWith("windows")) {
        "C:\\Program Files\\RingMASTER\\RingMASTER.exe"
    } else {
        "ringmaster"
    }
}

private fun isJavaLauncher(command: String): Boolean {
    val name = File(command).name.lowercase()
    return name == "java" || name == "java.exe" || name == "javaw" || name == "javaw.exe"
}

internal fun chatGptMcpConfig(programPath: String): String {
    val escaped = escapeTomlString(programPath)
    return "[mcp_servers.ringmaster]\ncommand = \"$escaped\"\nargs = [\"--mcp\"]"
}

internal fun antigravityMcpConfig(programPath: String): String {
    val quoted = JsonPrimitive(programPath).toString()
    return "{\n  \"mcpServers\": {\n    \"ringmaster\": {\n      \"command\": $quoted,\n      \"args\": [\"--mcp\"]\n    }\n  }\n}"
}

internal fun grokBuildMcpCommand(programPath: String): String {
    val needsQuotes = programPath.any { it.isWhitespace() || it == '"' || it == '\'' }
    val rendered = if (needsQuotes) {
        "\"${programPath.replace("\"", "\\\"")}\""
    } else {
        programPath
    }
    return "grok mcp add ringmaster -- $rendered --mcp"
}

private fun escapeTomlString(value: String): String = buildString(value.length + 8) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}

private fun copyTextToSystemClipboard(text: String) {
    runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
}

@Composable internal fun AiAppsSettingsSection(initialForm: AiAppsInitialForm? = null) {
    val controller = LocalAiSharing.current
    val resident = LocalResident.current
    val scope = rememberCoroutineScope()

    val liveSnapshot = controller?.service?.state?.collectAsState()?.value
    val snapshot = liveSnapshot ?: AiSharingSnapshot(
        enabled = false,
        vaultStatus = VaultStatus.Available,
        vaultName = "",
        storeBlockedReason = null,
        connections = emptyList(),
    )
    val liveActivity = controller?.activity?.state?.collectAsState()?.value
    val activitySnapshot = liveActivity ?: AiActivitySnapshot()
    LaunchedEffect(controller) {
        controller?.service?.refresh()
        controller?.activity?.load()
    }

    var busy by remember { mutableStateOf(false) }
    var visibleActivityRows by remember(controller) { mutableStateOf(AI_ACTIVITY_PAGE_SIZE) }
    var actionNotice by remember { mutableStateOf<String?>(null) }
    var actionIsError by remember { mutableStateOf(false) }

    var sharingProfileId by remember(initialForm) { mutableStateOf(initialForm?.profileId) }
    var formTokenId by remember(initialForm) { mutableStateOf(initialForm?.tokenId.orEmpty()) }
    var formResult by remember(initialForm) { mutableStateOf(initialForm?.resultMessage) }
    var formResultError by remember(initialForm) { mutableStateOf(initialForm?.resultIsError == true) }
    var checking by remember(initialForm) { mutableStateOf(initialForm?.checking == true) }
    var copiedId by remember { mutableStateOf<String?>(null) }

    val secretState = remember(sharingProfileId) { TextFieldState() }
    DisposableEffect(secretState) {
        onDispose { wipeSecretInput(secretState) }
    }

    fun closeForm() {
        wipeSecretInput(secretState)
        sharingProfileId = null
        formTokenId = ""
        formResult = null
        formResultError = false
    }

    fun openForm(profileId: String) {
        wipeSecretInput(secretState)
        sharingProfileId = profileId
        formTokenId = ""
        formResult = null
        formResultError = false
    }

    fun submitShare(profile: ConnectionProfile) {
        val active = controller ?: return
        if (checking) return
        val captured = captureSecretInput(secretState)
        if (captured == null) {
            formResult = "Enter the API token secret."
            formResultError = true
            return
        }
        val secretCopy = try {
            captured.use { it.copyOf() }
        } finally {
            captured.close()
        }
        checking = true
        formResult = null
        formResultError = false
        scope.launch {
            val outcome = try {
                active.service.share(profile, formTokenId, secretCopy)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                secretCopy.fill('\u0000')
                checking = false
            }
            if (outcome.allowed) {
                closeForm()
                actionNotice = outcome.message
                actionIsError = false
            } else {
                formResult = outcome.message
                formResultError = true
            }
        }
    }

    val canTurnOn = controller != null &&
        snapshot.storeBlockedReason == null &&
        snapshot.vaultStatus is VaultStatus.Available
    val switchEnabled = !busy && (snapshot.enabled || canTurnOn)

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TechSwitch(
            checked = snapshot.enabled,
            enabled = switchEnabled,
            onChange = { next ->
                val active = controller ?: return@TechSwitch
                busy = true
                actionNotice = null
                scope.launch {
                    val result = try {
                        active.service.setEnabled(next)
                    } finally {
                        busy = false
                    }
                    result.exceptionOrNull()?.let { error ->
                        actionNotice = error.message ?: "AI sharing could not be changed."
                        actionIsError = true
                    }
                }
            },
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Allow AI apps to read shared connections", fontSize = 14.sp, color = Tech.Ink)
            Text(AI_SHARING_DESCRIPTION, fontSize = 11.sp, lineHeight = 16.sp, color = Tech.Muted)
        }
    }

    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatusTag(if (snapshot.enabled) "Sharing on" else "Sharing off", healthy = snapshot.enabled)
        Spacer(Modifier.weight(1f))
        MiniAction("Disconnect AI", primary = snapshot.enabled, enabled = controller != null && !busy) {
            val active = controller ?: return@MiniAction
            busy = true
            actionNotice = null
            scope.launch {
                val result = try {
                    active.disconnectAi()
                } finally {
                    busy = false
                }
                val err = result.exceptionOrNull()
                if (err != null) {
                    actionNotice = err.message ?: "AI sharing was turned off, but the setting could not be saved."
                    actionIsError = true
                } else {
                    actionNotice = "AI sharing is off and active AI sessions were closed. Saved AI tokens were kept."
                    actionIsError = false
                }
            }
        }
    }

    if (controller == null && resident != null) {
        Text(
            "AI sharing is off because this RingMASTER window does not hold the configuration lock.",
            fontSize = 12.sp,
            color = Tech.Caution,
        )
    }
    snapshot.storeBlockedReason?.let { reason ->
        Text(reason, fontSize = 12.sp, color = Tech.Red)
    }
    (snapshot.vaultStatus as? VaultStatus.Unavailable)?.let { unavailable ->
        Text(
            "No password safe is available. ${unavailable.reason} AI sharing requires the password safe.",
            fontSize = 12.sp,
            color = Tech.Caution,
        )
    }
    actionNotice?.let { notice ->
        Text(notice, fontSize = 12.sp, color = if (actionIsError) Tech.Red else Tech.Green)
    }

    HorizontalDivider(color = Tech.Edge)
    SectionLabel("Saved connections")
    if (snapshot.connections.isEmpty()) {
        Text(AI_EMPTY_CONNECTIONS, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            snapshot.connections.forEach { row ->
                key(row.profile.id) {
                    val formOpen = sharingProfileId == row.profile.id
                    AiConnectionCard(
                        row = row,
                        vaultAvailable = snapshot.vaultStatus is VaultStatus.Available && snapshot.storeBlockedReason == null,
                        busy = busy || checking,
                        formOpen = formOpen,
                        tokenId = if (formOpen) formTokenId else "",
                        secretState = secretState,
                        checking = formOpen && checking,
                        resultMessage = if (formOpen) formResult else null,
                        resultIsError = formOpen && formResultError,
                        onTokenId = { formTokenId = it; formResult = null },
                        onOpenForm = { openForm(row.profile.id) },
                        onCancelForm = ::closeForm,
                        onSubmitShare = { submitShare(row.profile) },
                        sharingController = controller,
                        onStopSharing = {
                            val active = controller ?: return@AiConnectionCard
                            busy = true
                            actionNotice = null
                            if (formOpen) closeForm()
                            scope.launch {
                                val result = try {
                                    active.service.stopSharing(row.profile.id)
                                } finally {
                                    busy = false
                                }
                                val err = result.exceptionOrNull()
                                if (err != null) {
                                    actionNotice = err.message ?: "Sharing stopped, but the token could not be removed."
                                    actionIsError = true
                                } else {
                                    actionNotice = "Stopped sharing ${row.profile.displayName} and removed its AI token."
                                    actionIsError = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    HorizontalDivider(color = Tech.Edge)
    AiActivitySection(
        snapshot = activitySnapshot,
        visibleCount = visibleActivityRows,
        timeZone = controller?.timeZone ?: ZoneId.systemDefault(),
        canClear = controller?.activity != null && !busy && activitySnapshot.entries.isNotEmpty(),
        onShowMore = { visibleActivityRows += AI_ACTIVITY_PAGE_SIZE },
        onClear = {
            val log = controller?.activity ?: return@AiActivitySection
            busy = true
            scope.launch {
                try {
                    log.clear()
                    visibleActivityRows = AI_ACTIVITY_PAGE_SIZE
                } finally {
                    busy = false
                }
            }
        },
    )

    HorizontalDivider(color = Tech.Edge)
    SectionLabel("Connect an AI app")
    Text(AI_CLIENT_SETUP_NOTE, fontSize = 12.sp, color = Tech.Muted)
    val programPath = controller?.programPath ?: ringmasterProgramPath()
    val copy = controller?.copyToClipboard ?: ::copyTextToSystemClipboard
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ClientSnippetCard(
            title = "ChatGPT",
            location = "~/.codex/config.toml",
            snippet = chatGptMcpConfig(programPath),
            copied = copiedId == "chatgpt",
            onCopy = { copy(chatGptMcpConfig(programPath)); copiedId = "chatgpt" },
        )
        ClientSnippetCard(
            title = "Antigravity",
            location = "~/.gemini/config/mcp_config.json",
            snippet = antigravityMcpConfig(programPath),
            copied = copiedId == "antigravity",
            onCopy = { copy(antigravityMcpConfig(programPath)); copiedId = "antigravity" },
        )
        ClientSnippetCard(
            title = "Grok Build",
            location = "Terminal command",
            snippet = grokBuildMcpCommand(programPath),
            copied = copiedId == "grok",
            onCopy = { copy(grokBuildMcpCommand(programPath)); copiedId = "grok" },
        )
    }
}

@Composable private fun AiConnectionCard(
    row: AiConnectionRow,
    vaultAvailable: Boolean,
    busy: Boolean,
    formOpen: Boolean,
    tokenId: String,
    secretState: TextFieldState,
    checking: Boolean,
    resultMessage: String?,
    resultIsError: Boolean,
    onTokenId: (String) -> Unit,
    onOpenForm: () -> Unit,
    onCancelForm: () -> Unit,
    onSubmitShare: () -> Unit,
    onStopSharing: () -> Unit,
    sharingController: AiSharingController?,
) {
    val profile = row.profile
    val scope = rememberCoroutineScope()
    var hideDraft by remember(row.canEditHidden) { mutableStateOf<AiHideDraft?>(null) }
    var hideError by remember { mutableStateOf<String?>(null) }
    var hideSaving by remember { mutableStateOf(false) }
    val edge = when {
        formOpen -> Tech.Amber
        row.status is AiConnectionStatus.NeedsAttention -> Tech.Caution.copy(alpha = .7f)
        else -> Tech.Edge
    }
    Column(
        Modifier.fillMaxWidth().border(1.dp, edge, Tech.Control).background(Tech.Black.copy(alpha = .3f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(profile.displayName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
                    IdentityTile(connectionKindLabel(profile.kind))
                }
                Text(
                    profile.origin,
                    Modifier.identity(),
                    fontFamily = Tech.Mono,
                    fontSize = 11.sp,
                    color = Tech.Muted,
                    maxLines = 1,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (row.canEditHidden && sharingController != null) {
                    MiniAction("Hide from AI", enabled = !busy && hideDraft == null) {
                        hideError = null
                        hideDraft = AiHideDraft(sharingController.inventory(profile), row.hidden)
                    }
                }
                when (row.status) {
                    AiConnectionStatus.Shared -> MiniAction("Stop sharing", enabled = !busy && !hideSaving, onClick = onStopSharing)
                    AiConnectionStatus.NotShared -> if (!formOpen) {
                        MiniAction(
                            label = "Share",
                            primary = true,
                            enabled = !busy && vaultAvailable,
                            onClick = onOpenForm,
                        )
                    }
                    is AiConnectionStatus.NeedsAttention -> {
                        if (vaultAvailable && !formOpen) {
                            MiniAction(
                                label = "Share",
                                primary = true,
                                enabled = !busy,
                                onClick = onOpenForm,
                            )
                        }
                        MiniAction("Stop sharing", enabled = !busy && !hideSaving, onClick = onStopSharing)
                    }
                    is AiConnectionStatus.CannotShare -> Unit
                }
            }
        }
        when (val status = row.status) {
            AiConnectionStatus.Shared -> Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusTag("Shared", healthy = true)
                if (row.hidden.isNotEmpty()) Text("${row.hidden.size} hidden", color = Tech.Muted, fontSize = 12.sp)
            }
            AiConnectionStatus.NotShared -> StatusTag("Not shared", healthy = false)
            is AiConnectionStatus.NeedsAttention -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("NEEDS ATTENTION", fontFamily = Tech.Mono, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Tech.Caution)
                Text(status.reason, fontSize = 12.sp, lineHeight = 16.sp, color = Tech.Caution)
                if (row.canEditHidden && row.hidden.isNotEmpty()) Text("${row.hidden.size} hidden", color = Tech.Muted, fontSize = 12.sp)
            }
            is AiConnectionStatus.CannotShare -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("CANNOT BE SHARED", fontFamily = Tech.Mono, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Tech.Muted)
                Text(status.reason, fontSize = 12.sp, lineHeight = 16.sp, color = Tech.Muted)
            }
        }
        val draft = hideDraft
        if (draft != null && sharingController != null) {
            HorizontalDivider(color = Tech.Edge)
            AiHideEditor(draft, hideSaving, hideError, onSave = {
                hideSaving = true
                hideError = null
                scope.launch {
                    try {
                        sharingController.service.setHiddenItems(profile.id, draft.selected).fold(
                            onSuccess = { hideDraft = null },
                            onFailure = { hideError = it.message ?: "The hidden items could not be saved." },
                        )
                    } finally {
                        hideSaving = false
                    }
                }
            }, onCancel = { hideDraft = null })
        }
        if (formOpen) {
            HorizontalDivider(color = Tech.Edge)
            val steps = if (profile.kind == PDM_KIND) AI_PDM_TOKEN_STEPS else AI_PVE_TOKEN_STEPS
            Text(steps, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
            TechField(
                value = tokenId,
                onValue = onTokenId,
                label = "AI token ID",
                placeholder = if (profile.kind == PDM_KIND) "ai-reader@pam!mcp" else "ai-reader@pve!mcp",
                enabled = !checking,
            )
            SecretInput(
                state = secretState,
                label = "AI token secret",
                onSubmit = onSubmitShare,
            )
            if (checking) {
                TechProgress()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TechBusy()
                    Text("Checking token permissions…", fontSize = 12.sp, color = Tech.Muted)
                }
            }
            resultMessage?.let { text ->
                Text(text, fontSize = 12.sp, lineHeight = 16.sp, color = if (resultIsError) Tech.Red else Tech.Green)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TechAction(
                    label = "Check and share",
                    active = true,
                    enabled = !checking && tokenId.isNotBlank() && secretState.text.isNotEmpty(),
                    onClick = onSubmitShare,
                )
                MiniAction("Cancel", enabled = !checking, onClick = onCancelForm)
            }
        }
    }
}

@Composable private fun ClientSnippetCard(
    title: String,
    location: String,
    snippet: String,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .3f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Tech.Ink)
                Text(location, fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Muted)
            }
            MiniAction(if (copied) "Copied" else "Copy", primary = !copied, onClick = onCopy)
        }
        SelectionContainer {
            Text(
                snippet,
                Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .35f)).padding(8.dp),
                fontFamily = Tech.Mono,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = Tech.Ink,
            )
        }
    }
}

private val aiActivityTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

internal fun formatAiActivityTime(time: Instant, zone: ZoneId): String =
    aiActivityTimeFormatter.withZone(zone).format(time)

@Composable private fun AiActivitySection(
    snapshot: AiActivitySnapshot,
    visibleCount: Int,
    timeZone: ZoneId,
    canClear: Boolean,
    onShowMore: () -> Unit,
    onClear: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionLabel("Activity", Modifier.weight(1f))
        MiniAction("Clear", enabled = canClear, onClick = onClear)
    }
    snapshot.writeProblem?.let { problem ->
        Text(problem, fontSize = 12.sp, lineHeight = 16.sp, color = Tech.Red)
    }
    if (snapshot.entries.isEmpty()) {
        Text(AI_EMPTY_ACTIVITY, fontSize = 12.sp, lineHeight = 17.sp, color = Tech.Muted)
        return
    }
    val shown = snapshot.entries.take(visibleCount)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        shown.forEach { entry ->
            AiActivityRowCard(entry, timeZone)
        }
    }
    if (snapshot.entries.size > shown.size) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MiniAction("Show more", onClick = onShowMore)
            Text(
                "Showing ${shown.size} of ${snapshot.entries.size}",
                fontFamily = Tech.Mono,
                fontSize = 11.sp,
                color = Tech.Muted,
            )
        }
    }
}

@Composable private fun AiActivityRowCard(entry: AiActivityEntry, timeZone: ZoneId) {
    val outcomeColor = when (entry.outcome) {
        AiActivityOutcome.Allowed -> Tech.Green
        AiActivityOutcome.Refused,
        AiActivityOutcome.CertificateProblem,
        AiActivityOutcome.Failed,
        -> Tech.Red
        AiActivityOutcome.Unreachable,
        AiActivityOutcome.TimedOut,
        -> Tech.Caution
        AiActivityOutcome.NotFound,
        AiActivityOutcome.Cancelled,
        -> Tech.Muted
    }
    val connectionText = entry.connectionLabel ?: if (entry.tool == "connections") {
        "All shared connections"
    } else {
        "Unknown connection"
    }
    Column(
        Modifier.fillMaxWidth().border(1.dp, Tech.Edge, Tech.Control).background(Tech.Black.copy(alpha = .3f)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                formatAiActivityTime(entry.time, timeZone),
                fontFamily = Tech.Mono,
                fontSize = 11.sp,
                color = Tech.Muted,
            )
            Text(
                entry.clientName,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Tech.Ink,
                maxLines = 1,
            )
            IdentityTile("unverified")
            Spacer(Modifier.weight(1f))
            Text(
                entry.outcome.label,
                fontFamily = Tech.Mono,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = outcomeColor,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(entry.tool, fontFamily = Tech.Mono, fontSize = 11.sp, color = Tech.Ink)
            Text("·", fontSize = 11.sp, color = Tech.Muted)
            Text(connectionText, fontSize = 12.sp, color = Tech.Muted, maxLines = 1)
        }
    }
}
