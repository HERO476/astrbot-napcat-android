package io.astrbot.android.runtime

import android.content.Context
import org.json.JSONObject
import java.util.UUID

internal const val OPENCODE_SESSION_HEADER = "x-opencode-session"
internal const val OPENCODE_SESSION_PREFIX = "ses_"

internal val OPENCODE_PRESET_SOURCE_IDS = setOf(
    "opencode",
    "opencode-anthropic",
    "opencode-go",
    "opencode-go-anthropic",
)

internal fun isOpenCodePresetSource(id: String): Boolean = id in OPENCODE_PRESET_SOURCE_IDS

internal fun newOpenCodeSessionId(): String =
    OPENCODE_SESSION_PREFIX + UUID.randomUUID().toString().replace("-", "")

/** Stable per-installation OpenCode session id; persists across app restarts, never in source or APK. */
internal object OpenCodeSessionStore {
    private const val PREFS = "companion_preset_runtime"
    private const val KEY = "opencode_session"

    @Synchronized
    fun get(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY, null)?.trim()
        if (!existing.isNullOrEmpty() && existing.startsWith(OPENCODE_SESSION_PREFIX)) return existing
        val created = newOpenCodeSessionId()
        prefs.edit().putString(KEY, created).commit()
        return created
    }
}

/**
 * Adds the stable session header only when absent/blank. Existing user-defined custom headers,
 * api_base, model and enable values are never touched.
 */
internal fun ensureOpenCodeSessionHeader(source: JSONObject, session: String): Boolean {
    if (!isOpenCodePresetSource(source.optString("id"))) return false
    val headers = source.optJSONObject("custom_headers") ?: JSONObject().also { source.put("custom_headers", it) }
    val existing = headers.optString(OPENCODE_SESSION_HEADER).trim()
    if (existing.isNotEmpty()) return false
    headers.put(OPENCODE_SESSION_HEADER, session)
    return true
}

/** Migrates existing OpenCode sources and fills new preset entries. Returns the number of rows changed. */
internal fun ensureOpenCodeSessions(document: JSONObject, session: String): Int {
    val sources = document.optJSONArray("provider_sources") ?: return 0
    var changed = 0
    for (index in 0 until sources.length()) {
        val source = sources.optJSONObject(index) ?: continue
        if (ensureOpenCodeSessionHeader(source, session)) changed++
    }
    return changed
}

/** Applies the session header to config-template-snippet entries keyed by display name. */
internal fun ensureOpenCodeTemplateSessions(templateRoot: JSONObject, session: String): Int {
    var changed = 0
    for (key in templateRoot.keys().asSequence().toList()) {
        if (key.startsWith("_")) continue
        val entry = templateRoot.optJSONObject(key) ?: continue
        if (ensureOpenCodeSessionHeader(entry, session)) changed++
    }
    return changed
}
