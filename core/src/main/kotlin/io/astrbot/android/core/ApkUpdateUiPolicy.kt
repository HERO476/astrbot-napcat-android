package io.astrbot.android.core

data class ApkPermissionButtons(
    val showContinue: Boolean,
    val showAuthorize: Boolean,
    val continueEnabled: Boolean,
    val authorizePrimary: Boolean,
)

/** UI decision for NEED_PERMISSION: both explicit fallback actions stay visible on the page. */
object ApkUpdateUiPolicy {
    fun permissionButtons(phase: String, permissionGranted: Boolean, hasPending: Boolean): ApkPermissionButtons? {
        if (phase != "NEED_PERMISSION" || !hasPending) return null
        return ApkPermissionButtons(
            showContinue = true,
            showAuthorize = true,
            continueEnabled = permissionGranted,
            authorizePrimary = !permissionGranted,
        )
    }
}
