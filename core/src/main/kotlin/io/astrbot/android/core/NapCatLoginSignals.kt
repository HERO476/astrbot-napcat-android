package io.astrbot.android.core

enum class LoginProbeState { LOGGED_IN, LOGGED_OUT, UNKNOWN }

data class NapCatLogSignal(
    val qrScanned: Boolean = false,
    val qrExpired: Boolean = false,
    val qrFresh: Boolean = false,
    val loggedInEvent: Boolean = false,
    val loggedOutEvent: Boolean = false,
)

/** Extracts QR lifecycle signals from NapCat.Shell stdout. Login account comes from OneBot probe/config fallback. */
fun parseNapCatLogSignal(line: String): NapCatLogSignal {
    val expired = Regex("""Login Error,ErrType:\s*1\s+ErrCode:\s*3""").containsMatchIn(line)
    return when {
        expired -> NapCatLogSignal(qrExpired = true)
        line.contains("二维码已被扫描") -> NapCatLogSignal(qrScanned = true)
        line.contains("二维码已保存到") || line.contains("请扫描下面的二维码") -> NapCatLogSignal(qrFresh = true)
        // Require NapCat's [Login] tag so WebUI text such as "登录成功，登录态已保存" is not a login event.
        Regex("""\[Login\]\s*登录成功""").containsMatchIn(line) -> NapCatLogSignal(loggedInEvent = true)
        line.contains("登录服务已断开") || line.contains("登录已断开") ||
            line.contains("允许重新获取二维码") -> NapCatLogSignal(loggedOutEvent = true)
        else -> NapCatLogSignal()
    }
}

data class LoginProbeResolution(
    val state: LoginProbeState,
    val account: String?,
    val source: String?,
    val error: String?,
)

/**
 * Three-state login probe resolution:
 * - LOGGED_IN from OneBot WS is authoritative.
 * - LOGGED_OUT is authoritative and never falls back to an old onebot11_<uin>.json.
 * - UNKNOWN (timeout/connect failure/ws closed/empty login info) preserves the current UIN and may only
 *   use config-file fallback while OneBot 3001 is actually listening (adapter initialized after login).
 */
fun resolveLoginProbe(
    wsState: LoginProbeState,
    wsAccount: String?,
    wsError: String?,
    oneBotListening: Boolean,
    configAccount: String?,
): LoginProbeResolution = when (wsState) {
    LoginProbeState.LOGGED_IN -> LoginProbeResolution(
        LoginProbeState.LOGGED_IN, wsAccount, "onebot-ws", wsError)
    LoginProbeState.LOGGED_OUT -> LoginProbeResolution(
        LoginProbeState.LOGGED_OUT, null, null, wsError)
    LoginProbeState.UNKNOWN -> if (oneBotListening && !configAccount.isNullOrBlank() &&
        wsError?.startsWith("status=ok ") != true
    ) {
        LoginProbeResolution(LoginProbeState.LOGGED_IN, configAccount, "config-file", wsError)
    } else {
        LoginProbeResolution(LoginProbeState.UNKNOWN, null, null, wsError)
    }
}

/** Only an explicit LOGGED_OUT clears onlineUin; UNKNOWN preserves it; LOGGED_IN writes the probed account. */
fun mergeOnlineUin(current: String?, state: LoginProbeState, probedUin: String?): String? = when (state) {
    LoginProbeState.LOGGED_IN -> probedUin ?: current
    LoginProbeState.LOGGED_OUT -> null
    LoginProbeState.UNKNOWN -> current
}
