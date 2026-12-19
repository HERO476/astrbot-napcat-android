package io.astrbot.android.core

data class TakeoverDecision(
    val openQrPage: Boolean,
    val startupAction: String?,
    val queuedNext: String?,
    val reason: String,
)

/** Only NapCat/QQ failures should suppress the one-tap auto startup; unrelated errors must not. */
fun isNapCatRelatedFailure(napcatError: String?, managerError: String?, problemOperation: String?): Boolean {
    if (!napcatError.isNullOrBlank()) return true
    val operation = problemOperation.orEmpty().lowercase()
    if (operation.contains("napcat") || operation.startsWith("desktop-qq")) return true
    val text = managerError.orEmpty().lowercase()
    if (text.isBlank()) return false
    return text.contains("napcat") || text.contains("qq 窗口") || text.contains("qq窗口") ||
        text.contains("linux qq") || text.contains("qq 启动") || text.contains("qq 二维码") ||
        (text.contains("启动超时") && (text.contains("napcat") || text.contains("qq")))
}

/**
 * Decides what a "QQ 扫码接管" tap does: always navigate to the QR page first, never enqueue a
 * duplicate startup while one is active, and leave failure recovery to the QR page itself.
 */
fun decideTakeover(
    environmentInstalled: Boolean,
    componentsReady: Boolean,
    running: Boolean,
    starting: Boolean,
    busy: Boolean,
    pendingRequest: Boolean,
    lastOperationFailed: Boolean,
): TakeoverDecision = when {
    running -> TakeoverDecision(true, null, null, "already-running")
    starting || busy || pendingRequest -> TakeoverDecision(true, null, null, "already-in-progress")
    !environmentInstalled || !componentsReady -> TakeoverDecision(true, "initialize", "napcat-oneclick", "needs-initialize")
    lastOperationFailed -> TakeoverDecision(true, null, null, "previous-failure")
    else -> TakeoverDecision(true, "napcat-oneclick", null, "start")
}
