package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.core.ChatKind
import io.astrbot.android.core.ChatSessionItem
import io.astrbot.android.core.ChatSessionListMerger
import io.astrbot.android.core.GroupParticipationRule
import io.astrbot.android.core.GroupReplyMode
import io.astrbot.android.core.SecretRedactor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ProviderOption(val id: String, val label: String)

internal data class ChatSettingsCatalog(
    val items: List<ChatSessionItem>,
    val personas: List<String>,
    val providers: List<ProviderOption>,
    val groupRules: Map<String, GroupParticipationRule>,
)

internal data class BatchOutcome(
    val success: Int,
    val failed: Int,
    val failures: List<String> = emptyList(),
    val detail: String = "",
) {
    fun summary(action: String): String = buildString {
        append("$action：成功 $success 个")
        if (failed > 0) {
            append("，失败 $failed 个")
            if (failures.isNotEmpty()) append("（${failures.take(3).joinToString("；")}）")
        }
        if (detail.isNotBlank()) append("；$detail")
    }
}

/**
 * Chat settings backed by AstrBot 4.29.3's official session APIs and a small local file consumed by
 * the bundled group-participation plugin. Never logs tokens, API keys, passwords or full configs.
 */
internal class ChatSettingsRepository internal constructor(private val filesDir: File) {
    constructor(context: Context) : this(context.filesDir)
    private val config = File(filesDir, "persistent/astrbot/data/cmd_config.json")
    private val groupFile = File(filesDir, "persistent/manager/group-participation.json")
    private val localRulesFile = File(filesDir, "persistent/manager/chat-settings-local-rules.json")

    fun napCatPlatformId(): String = runCatching {
        val platforms = JSONObject(config.readText().removePrefix("\uFEFF")).optJSONArray("platform")
        var found = ""
        if (platforms != null) {
            for (i in 0 until platforms.length()) {
                val p = platforms.optJSONObject(i) ?: continue
                if (p.optString("type") == "aiocqhttp" && p.optBoolean("enable", false)) {
                    found = p.optString("id").trim()
                    if (found.isNotBlank()) break
                }
            }
        }
        found.ifBlank { "napcat" }
    }.getOrDefault("napcat")

    fun groupRules(): Map<String, GroupParticipationRule> {
        val doc = readGroupFile()
        val groups = doc.optJSONObject("groups") ?: return emptyMap()
        val result = linkedMapOf<String, GroupParticipationRule>()
        val keys = groups.keys()
        while (keys.hasNext()) {
            val umo = keys.next()
            val o = groups.optJSONObject(umo) ?: continue
            result[umo] = GroupParticipationRule.normalize(
                if (o.has("mode")) o.optString("mode") else null,
                if (o.has("hourly_limit")) o.optInt("hourly_limit") else null,
                if (o.has("cooldown_seconds")) o.optInt("cooldown_seconds") else null,
            )
        }
        return result
    }

    fun groupRule(umo: String): GroupParticipationRule = groupRules()[umo] ?: GroupParticipationRule()

    fun saveGroupRule(umo: String, rule: GroupParticipationRule) {
        saveGroupRules(mapOf(umo to rule))
    }

    private fun saveGroupRules(changes: Map<String, GroupParticipationRule>) {
        val doc = readGroupFile()
        doc.put("schema", 1)
        val groups = doc.optJSONObject("groups") ?: JSONObject().also { doc.put("groups", it) }
        for ((umo, rule) in changes) {
            groups.put(umo, JSONObject()
                .put("mode", rule.mode.storage)
                .put("hourly_limit", rule.hourlyLimit)
                .put("cooldown_seconds", rule.cooldownSeconds))
        }
        writeJsonAtomic(groupFile, doc)
    }

    private fun writeJsonAtomic(file: File, document: JSONObject) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(document.toString())
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun readGroupFile(): JSONObject = runCatching {
        if (groupFile.isFile && groupFile.length() <= 2 * 1024 * 1024) {
            JSONObject(groupFile.readText().removePrefix("\uFEFF"))
        } else {
            JSONObject()
        }
    }.getOrElse { JSONObject() }

    fun defaultGroupRulesFor(groups: List<ChatSessionItem>): Map<String, GroupParticipationRule> {
        val stored = groupRules()
        return groups.filter { it.kind == ChatKind.GROUP }.associate { it.umo to (stored[it.umo] ?: GroupParticipationRule()) }
    }

    private fun readLocalRules(): MutableMap<String, JSONObject> {
        val result = linkedMapOf<String, JSONObject>()
        runCatching {
            if (!localRulesFile.isFile || localRulesFile.length() > 2 * 1024 * 1024) return@runCatching
            val root = JSONObject(localRulesFile.readText().removePrefix("\uFEFF"))
            val rules = root.optJSONObject("rules") ?: return@runCatching
            val keys = rules.keys()
            while (keys.hasNext()) {
                val umo = keys.next()
                val rule = rules.optJSONObject(umo) ?: continue
                if (umo.isNotBlank()) result[umo] = rule
            }
        }
        return result
    }

    private fun writeLocalRules(all: Map<String, JSONObject>) {
        runCatching {
            localRulesFile.parentFile?.mkdirs()
            val rules = JSONObject()
            for ((umo, value) in all) rules.put(umo, value)
            val document = JSONObject().put("schema", 1).put("rules", rules)
            val tmp = File(localRulesFile.parentFile, localRulesFile.name + ".tmp")
            tmp.writeText(document.toString())
            if (!tmp.renameTo(localRulesFile)) {
                tmp.copyTo(localRulesFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun updateLocalRules(umos: List<String>, transform: (JSONObject) -> Unit) {
        if (umos.isEmpty()) return
        val all = readLocalRules()
        for (umo in umos) {
            if (umo.isBlank()) continue
            val rule = all[umo]?.let { JSONObject(it.toString()) } ?: JSONObject()
            val svc = rule.optJSONObject("session_service_config") ?: JSONObject().also { rule.put("session_service_config", it) }
            transform(rule)
            rule.put("session_service_config", svc)
            all[umo] = rule
        }
        writeLocalRules(all)
    }

    private fun localRulesSnapshot(
        sessionEnabled: Boolean,
        llmEnabled: Boolean,
        personaId: String?,
        providerId: String?,
        customName: String,
    ): JSONObject {
        val svc = JSONObject()
            .put("session_enabled", sessionEnabled)
            .put("llm_enabled", llmEnabled)
        if (!personaId.isNullOrBlank()) svc.put("persona_id", personaId)
        if (customName.isNotBlank()) svc.put("custom_name", customName.trim().take(255))
        return JSONObject()
            .put("session_service_config", svc)
            .apply { if (!providerId.isNullOrBlank()) put("provider_perf_chat_completion", providerId) }
    }

    private fun applyRules(item: ChatSessionItem, rules: JSONObject?): ChatSessionItem {
        if (rules == null) return item
        val svc = rules.optJSONObject("session_service_config")
        val provider = rules.optString("provider_perf_chat_completion").trim().takeIf { it.isNotBlank() }
        if (svc == null && provider == null) return item
        return item.copy(
            sessionEnabled = when {
                svc != null && svc.has("session_enabled") -> svc.optBoolean("session_enabled", true)
                else -> item.sessionEnabled
            },
            llmEnabled = when {
                svc != null && svc.has("llm_enabled") -> svc.optBoolean("llm_enabled", true)
                else -> item.llmEnabled
            },
            personaId = svc?.optString("persona_id")?.takeIf { it.isNotBlank() } ?: item.personaId,
            customName = item.customName.ifBlank { svc?.optString("custom_name").orEmpty() },
            chatProviderId = provider ?: item.chatProviderId,
        )
    }

    suspend fun loadCatalog(client: PlatformDashboardClient, contacts: List<NapCatContact>): ChatSettingsCatalog {
        val sessions = mutableListOf<JSONObject>()
        var page = 1
        var total = Int.MAX_VALUE
        var providers: List<ProviderOption> = emptyList()
        while (sessions.size < total && page <= 20) {
            val data = client.apiGet("/api/v1/sessions", mapOf(
                "page" to page.toString(),
                "page_size" to "100",
                "search" to "",
                "message_type" to "all",
                "platform" to "",
            ))
            val array = data.optJSONArray("sessions") ?: JSONArray()
            for (i in 0 until array.length()) array.optJSONObject(i)?.let { sessions += it }
            total = data.optInt("total", sessions.size)
            providers = parseAvailableProviders(data.optJSONArray("available_chat_providers")) ?: providers
            if (array.length() < 100) break
            page++
        }
        // Start from locally saved rules so contacts without AstrBot history still echo saved settings;
        // server rules replace local entries whenever AstrBot returns them.
        val rulesByUmo = readLocalRules()
        val personas = mutableListOf<String>()
        page = 1
        var rulesTotal = Int.MAX_VALUE
        var fetchedRules = 0
        while (fetchedRules < rulesTotal && page <= 20) {
            val data = client.apiGet("/api/v1/sessions/rules", mapOf(
                "page" to page.toString(),
                "page_size" to "100",
                "search" to "",
            ))
            val array = data.optJSONArray("rules") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val umo = item.optString("umo")
                val rules = item.optJSONObject("rules")
                if (umo.isNotBlank() && rules != null) rulesByUmo[umo] = rules
                fetchedRules++
            }
            rulesTotal = data.optInt("total", fetchedRules)
            if (personas.isEmpty()) {
                personas += parseAvailablePersonas(data.optJSONArray("available_personas"))
            }
            providers = providers.ifEmpty { parseAvailableProviders(data.optJSONArray("available_chat_providers")).orEmpty() }
            if (array.length() < 100) break
            page++
        }
        val astrBotItems = sessions.mapNotNull { item ->
            val umo = item.optString("umo").trim()
            if (umo.isBlank()) return@mapNotNull null
            val rules = rulesByUmo[umo]
            val svc = rules?.optJSONObject("session_service_config")
            val kind = ChatSessionListMerger.kindOf(item.optString("message_type"))
            ChatSessionItem(
                umo = umo,
                kind = kind,
                platform = item.optString("platform"),
                sessionId = item.optString("session_id"),
                displayName = item.optString("display_name").ifBlank { item.optString("auto_name") },
                customName = item.optString("custom_name").ifBlank { svc?.optString("custom_name").orEmpty() },
                autoName = item.optString("auto_name"),
                sessionEnabled = item.optBoolean("session_enabled", true),
                llmEnabled = item.optBoolean("llm_enabled", true),
                ttsEnabled = item.optBoolean("tts_enabled", true),
                personaId = svc?.optString("persona_id")?.takeIf { it.isNotBlank() },
                chatProviderId = item.optString("chat_provider").takeIf { it.isNotBlank() }
                    ?: rules?.optString("provider_perf_chat_completion")?.takeIf { it.isNotBlank() },
                hasHistory = true,
                fromAstrBot = true,
            )
        }
        val friends = contacts.filterNot { it.group }.map { it.id to it.name }
        val groups = contacts.filter { it.group }.map { it.id to it.name }
        val merged = ChatSessionListMerger.merge(napCatPlatformId(), friends, groups, astrBotItems)
            .map { item -> applyRules(item, rulesByUmo[item.umo]) }
        return ChatSettingsCatalog(merged, personas.ifEmpty { listOf("可爱") }, providers, groupRules())
    }

    private suspend fun serviceConfig(client: PlatformDashboardClient, umo: String): JSONObject {
        val data = client.apiGet("/api/v1/sessions/rules", mapOf(
            "page" to "1", "page_size" to "100", "search" to umo,
        ))
        val array = data.optJSONArray("rules") ?: return JSONObject()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("umo") != umo) continue
            val cfg = item.optJSONObject("rules")?.optJSONObject("session_service_config")
            return if (cfg != null) JSONObject(cfg.toString()) else JSONObject()
        }
        return JSONObject()
    }

    private suspend fun saveServiceConfig(client: PlatformDashboardClient, umo: String, cfg: JSONObject) {
        client.apiSend("POST", "/api/v1/sessions/rules", JSONObject()
            .put("umo", umo)
            .put("rule_key", "session_service_config")
            .put("rule_value", cfg))
    }

    private fun putState(cfg: JSONObject, key: String, value: Boolean, defaultValue: Boolean) {
        if (cfg.has(key) || value != defaultValue) cfg.put(key, value) else cfg.remove(key)
    }

    suspend fun saveSingle(
        client: PlatformDashboardClient,
        item: ChatSessionItem,
        sessionEnabled: Boolean,
        llmEnabled: Boolean,
        personaId: String?,
        providerId: String?,
        customName: String,
        groupRule: GroupParticipationRule?,
    ) {
        val cfg = serviceConfig(client, item.umo)
        putState(cfg, "session_enabled", sessionEnabled, true)
        putState(cfg, "llm_enabled", llmEnabled, true)
        if (personaId.isNullOrBlank()) cfg.remove("persona_id") else cfg.put("persona_id", personaId)
        val remark = customName.trim().take(255)
        if (remark.isBlank()) cfg.remove("custom_name") else cfg.put("custom_name", remark)
        saveServiceConfig(client, item.umo, cfg)
        if (providerId.isNullOrBlank()) {
            if (!item.chatProviderId.isNullOrBlank()) {
                client.apiSend("POST", "/api/v1/sessions/rules/delete", JSONObject()
                    .put("umo", item.umo).put("rule_key", "provider_perf_chat_completion"))
            }
        } else {
            val data = client.apiSend("PATCH", "/api/v1/sessions/provider", JSONObject()
                .put("umos", JSONArray().put(item.umo))
                .put("provider_type", "chat_completion")
                .put("provider_id", providerId))
            val failed = data.optInt("failed_count", 0)
            if (failed > 0 || data.optInt("success_count", 1) < 1) {
                throw IllegalStateException(redact(data.optString("message").ifBlank { "模型设置失败" }))
            }
        }
        if (item.kind == ChatKind.GROUP && groupRule != null) saveGroupRule(item.umo, groupRule)
        val all = readLocalRules()
        all[item.umo] = localRulesSnapshot(sessionEnabled, llmEnabled, personaId, providerId, remark)
        writeLocalRules(all)
    }

    suspend fun batchService(
        client: PlatformDashboardClient,
        umos: List<String>,
        sessionEnabled: Boolean? = null,
        llmEnabled: Boolean? = null,
    ): BatchOutcome {
        if (umos.isEmpty()) return BatchOutcome(0, 0)
        val payload = JSONObject().put("umos", JSONArray(umos))
        if (sessionEnabled != null) payload.put("session_enabled", sessionEnabled)
        if (llmEnabled != null) payload.put("llm_enabled", llmEnabled)
        val data = client.apiSend("PATCH", "/api/v1/sessions/service", payload)
        val result = outcome(data, "会话设置失败")
        if (result.failed == 0) {
            updateLocalRules(umos) { rule ->
                val svc = rule.optJSONObject("session_service_config")
                    ?: JSONObject().also { rule.put("session_service_config", it) }
                if (sessionEnabled != null) svc.put("session_enabled", sessionEnabled)
                if (llmEnabled != null) svc.put("llm_enabled", llmEnabled)
            }
        }
        return result
    }

    suspend fun batchPersona(
        client: PlatformDashboardClient,
        umos: List<String>,
        personaId: String?,
    ): BatchOutcome {
        var success = 0
        val succeeded = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (umo in umos) {
            try {
                val cfg = serviceConfig(client, umo)
                if (personaId.isNullOrBlank()) cfg.remove("persona_id") else cfg.put("persona_id", personaId)
                saveServiceConfig(client, umo, cfg)
                success++
                succeeded += umo
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failures += "${shortUmo(umo)}: ${redact(e.message ?: "人格设置失败")}"
            }
        }
        updateLocalRules(succeeded) { rule ->
            val svc = rule.optJSONObject("session_service_config")
                ?: JSONObject().also { rule.put("session_service_config", it) }
            if (personaId.isNullOrBlank()) svc.remove("persona_id") else svc.put("persona_id", personaId)
        }
        return BatchOutcome(success, failures.size, failures)
    }

    suspend fun batchProvider(
        client: PlatformDashboardClient,
        umos: List<String>,
        providerId: String?,
    ): BatchOutcome {
        if (umos.isEmpty()) return BatchOutcome(0, 0)
        if (!providerId.isNullOrBlank()) {
            val data = client.apiSend("PATCH", "/api/v1/sessions/provider", JSONObject()
                .put("umos", JSONArray(umos))
                .put("provider_type", "chat_completion")
                .put("provider_id", providerId))
            val result = outcome(data, "模型设置失败")
            if (result.failed == 0) {
                updateLocalRules(umos) { rule -> rule.put("provider_perf_chat_completion", providerId) }
            }
            return result
        }
        var success = 0
        val succeeded = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (umo in umos) {
            try {
                client.apiSend("POST", "/api/v1/sessions/rules/delete", JSONObject()
                    .put("umo", umo).put("rule_key", "provider_perf_chat_completion"))
                success++
                succeeded += umo
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failures += "${shortUmo(umo)}: ${redact(e.message ?: "恢复全局模型失败")}"
            }
        }
        updateLocalRules(succeeded) { rule -> rule.remove("provider_perf_chat_completion") }
        return BatchOutcome(success, failures.size, failures)
    }

    suspend fun batchCustomName(
        client: PlatformDashboardClient,
        umos: List<String>,
        customName: String,
    ): BatchOutcome {
        if (umos.isEmpty()) return BatchOutcome(0, 0)
        val remark = customName.trim().take(255)
        var success = 0
        val succeeded = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (umo in umos) {
            try {
                val cfg = serviceConfig(client, umo)
                if (remark.isBlank()) cfg.remove("custom_name") else cfg.put("custom_name", remark)
                saveServiceConfig(client, umo, cfg)
                success++
                succeeded += umo
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failures += "${shortUmo(umo)}: ${redact(e.message ?: "备注名设置失败")}"
            }
        }
        updateLocalRules(succeeded) { rule ->
            val svc = rule.optJSONObject("session_service_config")
                ?: JSONObject().also { rule.put("session_service_config", it) }
            if (remark.isBlank()) svc.remove("custom_name") else svc.put("custom_name", remark)
        }
        return BatchOutcome(success, failures.size, failures)
    }

    fun batchGroupRules(
        umos: List<String>,
        mode: GroupReplyMode? = null,
        hourlyLimit: Int? = null,
        cooldownSeconds: Int? = null,
    ): BatchOutcome {
        val current = groupRules().toMutableMap()
        val changes = linkedMapOf<String, GroupParticipationRule>()
        for (umo in umos) {
            val base = current[umo] ?: GroupParticipationRule()
            changes[umo] = base.copy(
                mode = mode ?: base.mode,
                hourlyLimit = hourlyLimit ?: base.hourlyLimit,
                cooldownSeconds = cooldownSeconds ?: base.cooldownSeconds,
            )
        }
        return runCatching {
            saveGroupRules(changes)
            BatchOutcome(changes.size, 0)
        }.getOrElse { BatchOutcome(0, changes.size, listOf("保存群聊智能参与设置失败")) }
    }

    /**
     * Deletes all conversations belonging to exactly one UMO through AstrBot's authenticated
     * conversations API. Other UMOs are filtered out before deletion so memory isolation holds.
     */
    suspend fun clearConversation(client: PlatformDashboardClient, umo: String): Int {
        val cids = linkedSetOf<String>()
        var page = 1
        var total = Int.MAX_VALUE
        while (cids.size < total && page <= 20) {
            val data = client.apiGet("/api/v1/conversations", mapOf(
                "page" to page.toString(),
                "page_size" to "100",
                "umo" to umo,
                "include_history" to "false",
                "sort_by" to "updated_at",
                "sort_order" to "desc",
            ))
            val array = data.optJSONArray("conversations") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val itemUmo = item.optString("user_id").ifBlank {
                    item.optJSONObject("umo_info")?.optString("umo").orEmpty()
                }
                if (itemUmo != umo) continue
                val cid = item.optString("cid").trim()
                if (cid.isNotBlank()) cids += cid
            }
            total = data.optJSONObject("pagination")?.optInt("total", cids.size) ?: cids.size
            if (array.length() < 100) break
            page++
        }
        var cleared = 0
        for (cid in cids) {
            val segment = java.net.URLEncoder.encode(cid, "UTF-8").replace("+", "%20")
            client.apiDelete("/api/v1/conversations/$segment", mapOf("user_id" to umo))
            cleared++
        }
        return cleared
    }

    suspend fun batchClearMemory(client: PlatformDashboardClient, umos: List<String>): BatchOutcome {
        var success = 0
        var cleared = 0
        val failures = mutableListOf<String>()
        for (umo in umos) {
            try {
                cleared += clearConversation(client, umo)
                success++
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failures += "${shortUmo(umo)}: ${redact(e.message ?: "清空记忆失败")}"
            }
        }
        return BatchOutcome(success, failures.size, failures, detail = "共删除 $cleared 条会话历史")
    }

    private fun outcome(data: JSONObject, fallback: String): BatchOutcome {
        val success = data.optInt("success_count", 0)
        val failed = data.optInt("failed_count", 0)
        val failures = mutableListOf<String>()
        val failedUmos = data.optJSONArray("failed_umos")
        if (failedUmos != null) {
            for (i in 0 until minOf(failedUmos.length(), 5)) {
                val umo = failedUmos.optString(i)
                if (umo.isNotBlank()) failures += shortUmo(umo)
            }
        }
        if (failed > 0 && failures.isEmpty()) failures += redact(data.optString("message").ifBlank { fallback })
        return BatchOutcome(success, failed, failures)
    }

    private fun shortUmo(umo: String): String = umo.take(48)

    private fun redact(value: String): String = SecretRedactor.redact(value).trim().take(160)
}

/** Accepts both object arrays and plain string arrays from AstrBot 4.29.3 API responses. */
internal fun parseAvailablePersonas(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    val result = linkedSetOf<String>()
    for (i in 0 until array.length()) {
        when (val raw = array.opt(i)) {
            is String -> raw.trim().takeIf { it.isNotBlank() }?.let { result += it }
            is JSONObject -> {
                val name = listOf("name", "persona_id", "id").firstNotNullOfOrNull { key ->
                    raw.optString(key).trim().takeIf { it.isNotBlank() }
                }
                if (name != null) result += name
            }
        }
    }
    return result.toList()
}

internal fun parseAvailableProviders(array: JSONArray?): List<ProviderOption>? {
    if (array == null) return null
    val result = linkedMapOf<String, ProviderOption>()
    for (i in 0 until array.length()) {
        when (val raw = array.opt(i)) {
            is String -> {
                val id = raw.trim()
                if (id.isNotBlank()) result.putIfAbsent(id, ProviderOption(id, id))
            }
            is JSONObject -> {
                val id = raw.optString("id").trim().ifBlank { raw.optString("name").trim() }
                if (id.isBlank()) continue
                val model = raw.optString("model").trim().ifBlank { raw.optString("model_name").trim() }
                result[id] = ProviderOption(id, if (model.isNotBlank() && model != id) "$id（$model）" else id)
            }
        }
    }
    return result.values.toList()
}
