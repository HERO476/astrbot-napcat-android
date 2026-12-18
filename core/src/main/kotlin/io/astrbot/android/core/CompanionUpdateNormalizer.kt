package io.astrbot.android.core

data class NormalizedUpdateResult(
    val state: String,
    val message: String,
    val hasUpdate: Boolean,
    val changed: Boolean,
)

/** Normalizes persisted update state when the installed App version has caught up with the release. */
object CompanionUpdateNormalizer {
    fun normalize(storedState: String?, storedMessage: String?, latestVersion: String?, currentVersion: String): NormalizedUpdateResult? {
        if (storedState == null) return null
        val hasUpdate = storedState == "update_available" && CompanionVersion.isNewer(latestVersion.orEmpty(), currentVersion)
        if (storedState == "update_available" && !hasUpdate) {
            val clean = latestVersion.orEmpty().trim().removePrefix("v").removePrefix("V").ifBlank { currentVersion }
            return NormalizedUpdateResult(
                state = "up_to_date",
                message = "当前已是最新版本（v$clean）",
                hasUpdate = false,
                changed = true,
            )
        }
        return NormalizedUpdateResult(storedState, storedMessage.orEmpty(), hasUpdate, false)
    }
}
