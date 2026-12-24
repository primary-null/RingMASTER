package local.ringleader.core

internal data class ResolvedPin(val pin: String?, val spki: String?, val error: String?)

internal fun resolvePinForSharing(
    profile: ConnectionProfile,
    approved: List<ApprovedCertificate>?,
    saved: List<ConnectionProfile>,
): ResolvedPin {
    if (profile.sha256Pin != null) {
        return ResolvedPin(profile.sha256Pin, profile.sha256Spki, null)
    }
    if (approved == null) {
        return ResolvedPin(null, null, SCHEDULE_TRUST_UNREADABLE)
    }
    return when (val resolved = resolveProfilePin(profile, approved, saved)) {
        is ProfilePin.Pinned -> ResolvedPin(resolved.pin, resolved.spki, null)
        ProfilePin.NormalTls -> ResolvedPin(null, null, null)
        ProfilePin.Conflict -> ResolvedPin(null, null, SCHEDULE_PIN_CONFLICT)
    }
}
