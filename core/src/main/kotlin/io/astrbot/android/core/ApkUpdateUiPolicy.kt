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

enum class UpdateEntryAction { DIRECT_DOWNLOAD, PROMPT }

data class UpdateEntryDecision(val action: UpdateEntryAction, val message: String = "")

/**
 * 「获取新版本」entry points always start the in-app update flow when a usable APK is known;
 * browsers are never opened by default. Missing APK / no result / errors only show an explicit
 * message, with 「前往 GitHub」 kept as a separate manual fallback entry.
 */
object UpdateEntryPolicy {
    fun decide(
        hasResult: Boolean,
        hasUpdate: Boolean,
        state: String,
        downloadUrl: String,
        checking: Boolean,
    ): UpdateEntryDecision = when {
        checking -> UpdateEntryDecision(UpdateEntryAction.PROMPT, "正在检查更新，请稍候")
        !hasResult -> UpdateEntryDecision(UpdateEntryAction.PROMPT, "尚未检查更新，请先点击「立即检查更新」")
        state == "error" -> UpdateEntryDecision(UpdateEntryAction.PROMPT, "上次检查更新失败，请重新检查更新")
        !hasUpdate -> UpdateEntryDecision(UpdateEntryAction.PROMPT, "当前已是最新版本，无需更新")
        downloadUrl.isBlank() -> UpdateEntryDecision(
            UpdateEntryAction.PROMPT,
            "该 Release 未找到可用的 arm64-v8a APK，请使用「前往 GitHub」手动下载",
        )
        else -> UpdateEntryDecision(UpdateEntryAction.DIRECT_DOWNLOAD)
    }
}
