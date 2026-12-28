package local.ringleader.desktop

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.sp
import local.ringleader.core.ManualForm
import local.ringleader.core.PDM_KIND
import local.ringleader.core.PDM_TOKEN_HINT
import local.ringleader.core.ProfileDesk
import local.ringleader.core.WorkspaceState
import local.ringleader.core.pdmPasswordInstead

/** Opens the Connect form as given, asking for a password. Null where there is no Desk to open (scenes, tests). */
internal val LocalPasswordInstead = staticCompositionLocalOf<((ManualForm) -> Unit)?> { null }

/** Puts [form] into the Desk's Connect form with Password chosen. The Desk reads both when it opens. */
internal fun preparePasswordForm(desk: ProfileDesk, form: ManualForm, preferences: MotionPreferences = MotionPreferences()) {
    desk.manualForm = form
    preferences.put(DESK_PASSWORD_MODE, true)
}

/** The ways on from a failed connection: for a PDM token that sees nothing, a password comes first; always the way back. */
@Composable internal fun FailedConnectionWays(state: WorkspaceState, onDesk: () -> Unit, onDisconnect: () -> Unit) {
    val open = LocalPasswordInstead.current
    val form = if (open == null) null else pdmPasswordInstead(state)
    if (open != null && form != null) TechAction("Sign in with a password", active = true) {
        // The refused token would otherwise keep asking in the background.
        onDisconnect()
        open(form)
    }
    TechAction("Return to Desk", active = form == null, onClick = onDesk)
}

/** Under the API token fields for a PDM: what a new token lacks. */
@Composable internal fun PdmTokenHint(kind: String) {
    if (kind == PDM_KIND) Text(PDM_TOKEN_HINT, fontSize = 12.sp, lineHeight = 16.sp, color = Tech.Muted)
}
