package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.CompanionRuntimeControl
import io.astrbot.android.core.AiThinkingStrength
import io.astrbot.android.core.ThinkingStrengthPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Applies default-deny AI hardening and global thinking-strength mappings to cmd_config.json. */
internal object AiSecurityPolicy {
    private const val PREFS = "companion_ai_settings"
    private const val KEY_THINKING = "thinking_strength"

    fun thinkingStrength(context: Context): AiThinkingStrength =
        AiThinkingStrength.fromStorage(prefs(context).getString(KEY_THINKING, null))

    fun saveThinkingStrength(context: Context, strength: AiThinkingStrength) {
        prefs(context).edit().putString(KEY_THINKING, strength.storage).apply()
    }

    private fun putIfAbsent(obj: JSONObject, key: String, value: Any) {
        if (!obj.has(key) || obj.isNull(key)) obj.put(key, value)
    }

    /**
     * Adds safe defaults only for missing/empty fields. Existing user values (even if dangerous)
     * are never overwritten silently: the AstrBot safety plugin enforces the default-deny tool
     * policy at runtime, and the App AI 安全 page explains the effective policy.
     */
    fun applyHardening(document: JSONObject): Boolean {
        val before = document.toString()
        val providerSettings = document.optJSONObject("provider_settings")
            ?: JSONObject().also { document.put("provider_settings", it) }
        putIfAbsent(providerSettings, "computer_use_runtime", "none")
        val localPerms = providerSettings.optJSONObject("computer_use_local_permissions")
            ?: JSONObject().also { providerSettings.put("computer_use_local_permissions", it) }
        for (role in listOf("member", "admin")) {
            val entry = localPerms.optJSONObject(role) ?: JSONObject().also { localPerms.put(role, it) }
            putIfAbsent(entry, "allow_execution", false)
            putIfAbsent(entry, "allow_network", false)
            putIfAbsent(entry, "filesystem_scope", "workspace")
        }
        putIfAbsent(providerSettings, "computer_use_require_admin", true)
        putIfAbsent(providerSettings, "use_file_service", false)
        val fileExtract = providerSettings.optJSONObject("file_extract")
            ?: JSONObject().also { providerSettings.put("file_extract", it) }
        putIfAbsent(fileExtract, "enable", false)
        val proactive = providerSettings.optJSONObject("proactive_capability")
            ?: JSONObject().also { providerSettings.put("proactive_capability", it) }
        putIfAbsent(proactive, "add_cron_tools", false)
        val sandbox = providerSettings.optJSONObject("sandbox")
            ?: JSONObject().also { providerSettings.put("sandbox", it) }
        for (key in listOf(
            "shipyard_endpoint", "shipyard_access_token", "shipyard_neo_endpoint",
            "shipyard_neo_access_token", "cua_api_key",
        )) {
            putIfAbsent(sandbox, key, "")
        }
        // Conversation memory isolation default: groups share context within the same UMO only.
        // Preserve an existing user choice if unique_session was already set.
        val platformSettings = document.optJSONObject("platform_settings")
            ?: JSONObject().also { document.put("platform_settings", it) }
        putIfAbsent(platformSettings, "unique_session", false)
        putIfAbsent(document, "t2i_use_file_service", false)
        document.optJSONObject("provider_tts_settings")?.let { putIfAbsent(it, "use_file_service", false) }
        document.optJSONObject("provider_ltm_settings")?.optJSONObject("active_reply")?.let {
            putIfAbsent(it, "enable", false)
        }
        return document.toString() != before
    }

    /**
     * Applies the selected strength to every chat provider model using capability-aware mapping.
     * Startup migration passes [preserveExisting]=true so existing non-empty user values win;
     * an explicit user save passes false so the newly chosen strength takes effect.
     */
    fun applyThinkingStrength(
        document: JSONObject,
        strength: AiThinkingStrength,
        preserveExisting: Boolean = true,
    ): Boolean {
        val before = document.toString()
        val providers = document.optJSONArray("provider") ?: return false
        val sources = mutableMapOf<String, JSONObject>()
        val sourceArray = document.optJSONArray("provider_sources") ?: JSONArray()
        for (index in 0 until sourceArray.length()) {
            val source = sourceArray.optJSONObject(index) ?: continue
            val id = source.optString("id")
            if (id.isNotBlank()) sources[id] = source
        }
        for (index in 0 until providers.length()) {
            val provider = providers.optJSONObject(index) ?: continue
            applyToProviderModel(provider, sources, strength, preserveExisting)
        }
        return document.toString() != before
    }

    fun apply(document: JSONObject, strength: AiThinkingStrength, preserveExisting: Boolean = true): Boolean {
        val hardened = applyHardening(document)
        val thinking = applyThinkingStrength(document, strength, preserveExisting)
        return hardened || thinking
    }

    private fun applyToProviderModel(
        modelEntry: JSONObject,
        sources: Map<String, JSONObject>,
        strength: AiThinkingStrength,
        preserveExisting: Boolean,
    ) {
        val providerType = modelEntry.optString("provider_type", "chat_completion")
        if (providerType.isNotBlank() && providerType != "chat_completion") return
        val source = sources[modelEntry.optString("provider_source_id")]
        val type = modelEntry.optString("type").ifBlank { source?.optString("type").orEmpty() }
        val provider = modelEntry.optString("provider").ifBlank { source?.optString("provider").orEmpty() }
        val apiBase = modelEntry.optString("api_base").ifBlank { source?.optString("api_base").orEmpty() }
        val model = modelEntry.optString("model")
        val patch = ThinkingStrengthPolicy.evaluate(type, provider, apiBase, model, strength)
        if (!patch.supported) return
        patch.ollamaDisableThinking?.let { value ->
            if (!preserveExisting || !modelEntry.has("ollama_disable_thinking") || modelEntry.isNull("ollama_disable_thinking")) {
                modelEntry.put("ollama_disable_thinking", value)
            }
        }
        if (patch.openAiReasoningEffort != null || patch.removeOpenAiReasoningEffort) {
            val base = source?.optJSONObject("custom_extra_body")?.let { JSONObject(it.toString()) }
            val extra = modelEntry.optJSONObject("custom_extra_body") ?: base ?: JSONObject()
            val existing = extra.optString("reasoning_effort").trim()
            if (!preserveExisting || existing.isBlank()) {
                if (patch.removeOpenAiReasoningEffort) extra.remove("reasoning_effort")
                else extra.put("reasoning_effort", patch.openAiReasoningEffort)
                modelEntry.put("custom_extra_body", extra)
            }
        }
        patch.anthropic?.let { a ->
            val base = source?.optJSONObject("anth_thinking_config")?.let { JSONObject(it.toString()) }
            val existing = modelEntry.optJSONObject("anth_thinking_config") ?: base
            val hasExisting = existing != null && (
                existing.optString("type").isNotBlank() || existing.optString("effort").isNotBlank() ||
                    existing.optInt("budget", 0) > 0
                )
            if (!preserveExisting || !hasExisting) {
                val cfg = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
                cfg.put("type", a.type).put("effort", a.effort).put("budget", a.budget)
                modelEntry.put("anth_thinking_config", cfg)
            }
        }
        patch.geminiBudget?.let { budget ->
            val base = source?.optJSONObject("gm_thinking_config")?.let { JSONObject(it.toString()) }
            val existing = modelEntry.optJSONObject("gm_thinking_config") ?: base
            val hasExisting = existing != null && existing.has("budget") && !existing.isNull("budget")
            if (!preserveExisting || !hasExisting) {
                val cfg = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
                cfg.put("budget", budget)
                modelEntry.put("gm_thinking_config", cfg)
            }
        }
        patch.geminiLevel?.let { level ->
            val base = source?.optJSONObject("gm_thinking_config")?.let { JSONObject(it.toString()) }
            val existing = modelEntry.optJSONObject("gm_thinking_config") ?: base
            if (!preserveExisting || existing == null || existing.optString("level").isBlank()) {
                val cfg = existing?.let { JSONObject(it.toString()) } ?: JSONObject()
                if (!cfg.has("budget")) cfg.put("budget", 0)
                cfg.put("level", level)
                modelEntry.put("gm_thinking_config", cfg)
            }
        }
    }

    fun modelThinkingNotes(document: JSONObject, strength: AiThinkingStrength): List<String> {
        val providers = document.optJSONArray("provider") ?: return emptyList()
        val sources = mutableMapOf<String, JSONObject>()
        val sourceArray = document.optJSONArray("provider_sources") ?: JSONArray()
        for (index in 0 until sourceArray.length()) {
            val source = sourceArray.optJSONObject(index) ?: continue
            val id = source.optString("id")
            if (id.isNotBlank()) sources[id] = source
        }
        val notes = mutableListOf<String>()
        for (index in 0 until providers.length()) {
            val entry = providers.optJSONObject(index) ?: continue
            if (entry.optString("provider_type", "chat_completion") != "chat_completion") continue
            val source = sources[entry.optString("provider_source_id")]
            val type = entry.optString("type").ifBlank { source?.optString("type").orEmpty() }
            val provider = entry.optString("provider").ifBlank { source?.optString("provider").orEmpty() }
            val apiBase = entry.optString("api_base").ifBlank { source?.optString("api_base").orEmpty() }
            val model = entry.optString("model")
            val patch = ThinkingStrengthPolicy.evaluate(type, provider, apiBase, model, strength)
            val status = when {
                !patch.supported -> "该模型不支持思考强度"
                patch.downgraded -> "已降级：${patch.note}"
                else -> patch.note
            }
            notes += "${model.ifBlank { entry.optString("id") }}：$status"
        }
        return notes
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

internal data class ThinkingStrengthSyncResult(val changed: Boolean, val backedUp: Boolean)

/**
 * Ordered update: stop AstrBot -> read/apply candidate config -> verify backup succeeded ->
 * write config -> save SharedPreferences. Reading the candidate only after AstrBot stopped avoids
 * overwriting concurrent AstrBot writes made during the stop window.
 * Backup failure throws and leaves both the original config and the stored preference untouched.
 */
internal suspend fun syncThinkingStrengthConfig(
    config: File,
    backup: File,
    strength: AiThinkingStrength,
    withStopped: suspend (suspend () -> Unit) -> Unit,
    savePreference: () -> Unit,
    writeConfig: (File, JSONObject) -> Unit,
): ThinkingStrengthSyncResult {
    var result: ThinkingStrengthSyncResult? = null
    withStopped {
        val originalText = config.readText().removePrefix("\uFEFF")
        val candidate = JSONObject(originalText)
        val changed = AiSecurityPolicy.apply(candidate, strength, preserveExisting = false)
        if (!changed) {
            savePreference()
            result = ThinkingStrengthSyncResult(changed = false, backedUp = false)
            return@withStopped
        }
        val backupOk = runCatching {
            backup.parentFile?.mkdirs()
            check(backup.parentFile?.isDirectory == true)
            check(!backup.exists() || backup.isFile) { "backup path is not a regular file" }
            config.copyTo(backup, overwrite = true)
            backup.isFile && backup.length() == config.length()
        }.getOrDefault(false)
        if (!backupOk) {
            if (backup.isFile) runCatching { backup.delete() }
            throw IllegalStateException("备份原配置失败，已中止写入，原配置保持不变")
        }
        try {
            writeConfig(config, candidate)
        } catch (failure: Throwable) {
            runCatching { backup.copyTo(config, overwrite = true) }
            throw IllegalStateException("写入配置失败，已恢复原配置：${failure.message ?: failure.javaClass.simpleName}")
        }
        savePreference()
        result = ThinkingStrengthSyncResult(changed = true, backedUp = true)
    }
    return result ?: ThinkingStrengthSyncResult(changed = true, backedUp = true)
}

internal class AiSecurityRepository(private val context: Context) {
    private val data = File(context.filesDir, "persistent/astrbot/data")
    private val config = File(data, "cmd_config.json")

    fun strength(): AiThinkingStrength = AiSecurityPolicy.thinkingStrength(context)

    fun modelNotes(strength: AiThinkingStrength = strength()): List<String> {
        val document = runCatching { if (config.isFile) JSONObject(config.readText().removePrefix("\uFEFF")) else null }.getOrNull()
            ?: return emptyList()
        return AiSecurityPolicy.modelThinkingNotes(document, strength)
    }

    /** Persists the choice; config requires AstrBot restart and is handled automatically. */
    suspend fun setThinkingStrength(strength: AiThinkingStrength): Result<String> = runCatching {
        if (!config.isFile) {
            AiSecurityPolicy.saveThinkingStrength(context, strength)
            return@runCatching "已保存为「${strength.label}」；尚未生成 AstrBot 配置，将在首次启动时生效。"
        }
        val status = RuntimeStore.state.value.services[io.astrbot.android.core.ServiceId.ASTRBOT]
        val wasRunning = status != null && (status.desiredRunning || status.process != io.astrbot.android.core.ProcessState.STOPPED)
        val sync = syncThinkingStrengthConfig(
            config = config,
            backup = File(data, "cmd_config.pre-thinking.bak"),
            strength = strength,
            withStopped = { block -> CompanionRuntimeControl.withAstrBotStopped(context) { block() } },
            savePreference = { AiSecurityPolicy.saveThinkingStrength(context, strength) },
            writeConfig = { file, document -> DurableFiles.write(file, document) },
        )
        val document = JSONObject(config.readText().removePrefix("\uFEFF"))
        val supported = AiSecurityPolicy.modelThinkingNotes(document, strength).count { !it.contains("不支持思考强度") }
        "已保存「${strength.label}」，已映射 $supported 个模型${if (sync.backedUp) "；原配置已备份为 cmd_config.pre-thinking.bak" else ""}；${if (wasRunning) "AstrBot 已自动重启使配置生效" else "AstrBot 未运行，将在下次启动生效"}。"
    }

    /** Called before AstrBot starts; idempotent. */
    fun applyStartupPolicy() {
        if (!config.isFile) return
        runCatching {
            val document = JSONObject(config.readText().removePrefix("\uFEFF"))
            if (AiSecurityPolicy.apply(document, strength(), preserveExisting = true)) DurableFiles.write(config, document)
        }
    }
}
