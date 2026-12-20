package io.astrbot.android

import org.json.JSONArray
import org.json.JSONObject

internal data class ProviderInferenceRequest(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
)

/** Minimal real inference requests; /models is not accepted as a connectivity check. */
internal fun buildProviderInferenceRequest(
    type: String,
    apiBase: String,
    model: String,
    apiKey: String,
    customHeaders: JSONObject? = null,
): ProviderInferenceRequest {
    val anthropic = type.contains("anthropic", ignoreCase = true)
    val base = apiBase.trimEnd('/')
    val url = if (anthropic) "$base/v1/messages" else "$base/chat/completions"
    val headers = linkedMapOf<String, String>()
    if (anthropic) {
        headers["x-api-key"] = apiKey
        headers["anthropic-version"] = "2023-06-01"
    } else {
        headers["Authorization"] = "Bearer $apiKey"
    }
    headers["Content-Type"] = "application/json"
    headers["Accept"] = "application/json"
    headers["User-Agent"] = "Companion/1.0"
    customHeaders?.let { extra ->
        for (key in extra.keys()) {
            val value = extra.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) headers[key] = value
        }
    }
    val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "ping"))
    val payload = JSONObject()
        .put("model", model)
        .put("messages", messages)
        .put("max_tokens", 1)
    if (!anthropic) payload.put("stream", false)
    return ProviderInferenceRequest(url, headers, payload.toString())
}

internal fun extractProviderErrorMessage(body: String, code: Int): String {
    val trimmed = body.trim()
    if (trimmed.isNotEmpty()) {
        val root = runCatching { JSONObject(trimmed) }.getOrNull()
        if (root != null) {
            val error = root.optJSONObject("error")
            val message = error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: root.optString("message")?.takeIf { it.isNotBlank() }
                ?: error?.optString("code")?.takeIf { it.isNotBlank() }
                ?: root.optString("error")?.takeIf { it.isNotBlank() }
                ?: error?.optString("type")?.takeIf { it.isNotBlank() }
            if (!message.isNullOrBlank()) return message.take(220)
        }
        return trimmed.take(220)
    }
    return "HTTP $code"
}

internal fun providerTestResultForResponse(code: Int, body: String, latencyMs: Long): ProviderTestResult {
    if (code in 200..299) return ProviderTestResult(true, "连接成功 · HTTP $code", latencyMs)
    val detail = extractProviderErrorMessage(body, code)
    val message = when {
        detail.contains("MissingSessionID", ignoreCase = true) ->
            "缺少 x-opencode-session 请求头：$detail（HTTP $code）"
        code == 401 -> "API Key 无效或已过期（401）：$detail"
        code == 403 -> "无权限或额度受限（403）：$detail"
        code == 404 -> "模型或路径不存在（404）：$detail"
        code == 429 -> "请求过多（429）：$detail"
        code in 500..599 -> "上游服务异常（$code）：$detail"
        else -> "HTTP $code：$detail"
    }
    return ProviderTestResult(false, message, latencyMs)
}
