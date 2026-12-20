package io.astrbot.android.core

const val QR_LOGIN_TTL_MS = 120_000L

fun isQrCodeExpired(modifiedAt: Long, now: Long, ttlMs: Long = QR_LOGIN_TTL_MS): Boolean =
    modifiedAt > 0L && now - modifiedAt > ttlMs

data class QrPanelVisibility(
    val loggedIn: Boolean,
    val eligible: Boolean,
    val showQr: Boolean,
    val showToggle: Boolean,
)

/**
 * QR is only eligible before login, while a fresh QR exists and NapCat is running/starting.
 * After login or when the user chooses desktop, the desktop/noVNC view must be reachable.
 */
fun decideQrPanel(
    onlineUin: String?,
    qrFresh: Boolean,
    running: Boolean,
    starting: Boolean,
    preferDesktop: Boolean,
): QrPanelVisibility {
    val loggedIn = !onlineUin.isNullOrBlank()
    val eligible = qrFresh && (running || starting) && !loggedIn
    val showQr = eligible && !preferDesktop
    return QrPanelVisibility(loggedIn, eligible, showQr, eligible && !showQr)
}

/**
 * Full-screen error overlay on the QR page is only for non-running NapCat/startup failures.
 * Once NapCat is running and logged in, unrelated stale manager errors must not cover noVNC.
 */
/**
 * noVNC WebView may only be created/loaded when the page is STARTED and either the user explicitly
 * chose desktop or NapCat is already running and logged in. starting/failed/stopped must never
 * create a background WebView behind the QR panel/recovery overlay.
 */
fun shouldLoadQrPageDesktopWebView(
    preferDesktop: Boolean,
    napcatRunning: Boolean,
    onlineUin: String?,
    lifecycleStarted: Boolean,
): Boolean {
    if (!lifecycleStarted) return false
    return preferDesktop || (napcatRunning && !onlineUin.isNullOrBlank())
}

fun qrPageRelevantError(
    napcatError: String?,
    managerError: String?,
    problemOperation: String?,
    napcatRunning: Boolean,
    onlineUin: String?,
    configurationInstalled: Boolean,
): String? {
    val loggedIn = !onlineUin.isNullOrBlank()
    if (napcatRunning && loggedIn) return null
    if (!napcatError.isNullOrBlank()) return napcatError
    if (managerError.isNullOrBlank()) return null
    if (!napcatRunning && !configurationInstalled) return managerError
    return managerError.takeIf { isNapCatRelatedFailure(null, it, problemOperation) }
}
