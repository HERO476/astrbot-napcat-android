package io.astrbot.android

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

data class AiProviderGroup(
    val source: ProviderSourceItem,
    val models: List<ProviderModelItem>,
    val keyConfigured: Boolean,
)

data class ProviderCatalogEntry(
    val id: String,
    val provider: String,
    val type: String,
    val apiBase: String,
    val models: List<String>,
    val preset: Boolean,
)

data class AiHomeConnectivitySummary(
    val text: String,
    val good: Boolean,
    val enabledCount: Int,
    val successCount: Int,
    val failedCount: Int,
    val untestedCount: Int,
)

/**
 * Home AI provider card connectivity summary:
 * - only enabled models (enable=true) participate;
 * - disabled models' historical results/errors never enter the summary;
 * - all enabled models successful -> 连通成功 (with count/latency);
 * - any enabled failure -> only enabled-model failure details;
 * - no enabled models -> 未启用模型; enabled but untested -> 尚未测试.
 */
internal fun aiHomeConnectivitySummary(provider: ProviderSnapshot): AiHomeConnectivitySummary {
    val enabled = provider.models.filter { it.enable }
    if (enabled.isEmpty()) {
        return AiHomeConnectivitySummary(
            text = "未启用模型",
            good = false,
            enabledCount = 0,
            successCount = 0,
            failedCount = 0,
            untestedCount = 0,
        )
    }
    val entries = enabled.map { model -> model to provider.testResults[model.id] }
    val successes = entries.filter { it.second?.ok == true }
    val failures = entries.filter { it.second?.ok == false }
    val untested = entries.filter { it.second == null }
    if (failures.isNotEmpty()) {
        val (model, result) = failures.first()
        val label = model.model.ifBlank { model.id }
        val detail = result!!.message.take(80)
        val extra = if (failures.size > 1) " 等 ${failures.size} 项" else ""
        return AiHomeConnectivitySummary(
            text = "已启用模型连通失败：$label · $detail$extra",
            good = false,
            enabledCount = enabled.size,
            successCount = successes.size,
            failedCount = failures.size,
            untestedCount = untested.size,
        )
    }
    if (untested.isNotEmpty()) {
        val text = if (successes.isNotEmpty()) {
            "已连通 ${successes.size}/${enabled.size}，尚有 ${untested.size} 个未测试"
        } else {
            "尚未测试"
        }
        return AiHomeConnectivitySummary(
            text = text,
            good = false,
            enabledCount = enabled.size,
            successCount = successes.size,
            failedCount = 0,
            untestedCount = untested.size,
        )
    }
    val latencies = successes.mapNotNull { it.second?.latencyMs }.filter { it >= 0L }
    val avgLatency = if (latencies.isNotEmpty()) latencies.average().roundToLong() else null
    return AiHomeConnectivitySummary(
        text = "连通成功 · ${successes.size}/${enabled.size}" + (avgLatency?.let { " · $it ms" } ?: ""),
        good = true,
        enabledCount = enabled.size,
        successCount = successes.size,
        failedCount = 0,
        untestedCount = 0,
    )
}

/**
 * Main AI page only shows added/configured providers and models:
 * - explicitly added via the add-model flow (persisted addedModelIds);
 * - enabled, tested, custom (non-preset) models/sources.
 * Provider Key presence alone does NOT expose all preset models; existing installs migrate
 * previously enabled/key-configured models into addedModelIds once during upgrade.
 * Auto-tested queue uses the same visibility, and only enabled models auto-test.
 */
internal fun isAiModelVisible(
    model: ProviderModelItem,
    source: ProviderSourceItem,
    snapshot: ProviderSnapshot,
): Boolean {
    if (model.id in snapshot.addedModelIds) return true
    if (model.enable) return true
    if (snapshot.testResults.containsKey(model.id)) return true
    if (!model.preset || !source.preset) return true
    return false
}

/** First-upgrade migration: preserve previously visible enabled models and models of keyed providers. */
internal fun legacyVisibleModelIdsToMigrate(
    models: List<ProviderModelItem>,
    keyConfiguredSourceIds: Set<String>,
): Set<String> = models
    .filter { it.enable || it.sourceId in keyConfiguredSourceIds }
    .map { it.id }
    .filter { it.isNotBlank() }
    .toSet()

internal fun visibleAiGroups(snapshot: ProviderSnapshot): List<AiProviderGroup> {
    val result = mutableListOf<AiProviderGroup>()
    for (source in snapshot.sources) {
        val models = snapshot.models.filter { model ->
            model.sourceId == source.id && isAiModelVisible(model, source, snapshot)
        }
        if (models.isNotEmpty()) {
            result += AiProviderGroup(
                source = source,
                models = models,
                keyConfigured = source.id in snapshot.keyConfigured,
            )
        }
    }
    return result
}

internal fun visibleAiModels(snapshot: ProviderSnapshot): List<ProviderModelItem> =
    visibleAiGroups(snapshot).flatMap { it.models }

internal fun providerCatalogFrom(preset: JSONObject?, snapshot: ProviderSnapshot): List<ProviderCatalogEntry> {
    val entries = linkedMapOf<String, ProviderCatalogEntry>()
    val capabilityModels = linkedMapOf<String, MutableList<String>>()
    val modelArray = preset?.optJSONArray("provider")
    for (i in 0 until (modelArray?.length() ?: 0)) {
        val m = modelArray?.optJSONObject(i) ?: continue
        val sourceId = m.optString("provider_source_id")
        val modelName = m.optString("model").takeIf { it.isNotBlank() } ?: continue
        if (sourceId.isBlank()) continue
        capabilityModels.getOrPut(sourceId) { mutableListOf() }.add(modelName)
    }
    val sourceArray = preset?.optJSONArray("provider_sources")
    for (i in 0 until (sourceArray?.length() ?: 0)) {
        val s = sourceArray?.optJSONObject(i) ?: continue
        val id = s.optString("id").takeIf { it.isNotBlank() } ?: continue
        entries[id] = ProviderCatalogEntry(
            id = id,
            provider = s.optString("provider").takeIf { it.isNotBlank() } ?: id,
            type = s.optString("type"),
            apiBase = s.optString("api_base"),
            models = capabilityModels[id].orEmpty().distinct(),
            preset = true,
        )
    }
    // Keep custom/existing providers available as add targets without duplicating preset entries.
    for (source in snapshot.sources) {
        if (source.id in entries) continue
        val existingModels = snapshot.models.filter { it.sourceId == source.id }.map { it.model }.filter { it.isNotBlank() }
        entries[source.id] = ProviderCatalogEntry(
            id = source.id,
            provider = source.provider.takeIf { it.isNotBlank() } ?: source.id,
            type = source.type,
            apiBase = source.apiBase,
            models = existingModels.distinct(),
            preset = source.preset,
        )
    }
    return entries.values.toList()
}

internal fun filterProviderCatalog(entries: List<ProviderCatalogEntry>, query: String): List<ProviderCatalogEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return entries
    return entries.filter { entry ->
        entry.provider.lowercase().contains(q) ||
            entry.id.lowercase().contains(q) ||
            entry.type.lowercase().contains(q) ||
            entry.apiBase.lowercase().contains(q) ||
            entry.models.any { it.lowercase().contains(q) }
    }
}

/** Model choices for a provider: catalog models + any hidden config models, minus already-visible ones. */
internal fun catalogModelChoices(
    entry: ProviderCatalogEntry,
    snapshot: ProviderSnapshot,
    visibleModels: List<ProviderModelItem>,
): List<String> {
    val visibleNames = visibleModels.filter { it.sourceId == entry.id }.map { it.model }.toSet()
    val configuredNames = snapshot.models.filter { it.sourceId == entry.id }.map { it.model }
    return (entry.models + configuredNames)
        .map { it.trim() }
        .filter { it.isNotEmpty() && it !in visibleNames }
        .distinct()
}

internal fun filterModelChoices(choices: List<String>, query: String): List<String> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return choices
    return choices.filter { it.lowercase().contains(q) }
}

internal fun encodeAddedModelIds(ids: Set<String>): String =
    org.json.JSONArray(ids.toSortedSet().toList()).toString()

internal fun decodeAddedModelIds(raw: String?): Set<String> {
    if (raw.isNullOrBlank()) return emptySet()
    return runCatching {
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { id -> id.isNotBlank() } }.toSet()
    }.getOrDefault(emptySet())
}

internal fun providerTypeLabel(type: String): String = when (type) {
    "anthropic_chat_completion" -> "Anthropic"
    "openai_chat_completion" -> "OpenAI 兼容"
    else -> type.ifBlank { "OpenAI 兼容" }
}

internal fun providerKeyFingerprint(key: String?): String =
    if (key.isNullOrBlank()) "none" else sha256Hex("key:$key")

private val MODEL_EXTRA_SINGLE_FIELDS = setOf(
    "enable",
    "id",
    "model",
    "provider_source_id",
    "provider",
    "type",
    "provider_type",
    "api_base",
    "timeout",
    "proxy",
    "custom_headers",
    "key",
)

/** Normalizes model extra for fingerprinting: excludes enable and fields already single-listed. */
internal fun normalizeModelExtra(extra: JSONObject?): String {
    if (extra == null) return ""
    val clean = JSONObject()
    extra.keys().asSequence()
        .filter { it !in MODEL_EXTRA_SINGLE_FIELDS }
        .sorted()
        .forEach { key ->
            val value = extra.opt(key)
            if (value != null && value != JSONObject.NULL) clean.put(key, canonicalJsonValue(value))
        }
    return clean.toString()
}

private fun canonicalJsonValue(value: Any?): Any? = when (value) {
    is JSONObject -> JSONObject().apply {
        value.keys().asSequence().sorted().forEach { key ->
            val child = value.opt(key)
            if (child != null && child != JSONObject.NULL) put(key, canonicalJsonValue(child))
        }
    }
    is JSONArray -> JSONArray().apply {
        for (index in 0 until value.length()) put(canonicalJsonValue(value.opt(index)))
    }
    else -> value
}

internal fun modelConfigFingerprint(
    model: ProviderModelItem,
    source: ProviderSourceItem?,
    keyFingerprint: String,
): String = sha256Hex(
    listOf(
        source?.id.orEmpty(),
        source?.provider.orEmpty(),
        source?.type.orEmpty(),
        source?.apiBase.orEmpty(),
        source?.timeout?.toString().orEmpty(),
        source?.proxy.orEmpty(),
        source?.extra?.optString("provider_type").orEmpty(),
        source?.extra?.optJSONObject("custom_headers")?.let { canonicalJsonValue(it).toString() }.orEmpty(),
        model.id,
        model.model,
        model.sourceId,
        normalizeModelExtra(model.extra),
        keyFingerprint,
    ).joinToString("|"),
)

internal fun changedModelFingerprints(
    previous: Map<String, String>,
    current: Map<String, String>,
): Set<String> {
    if (previous.isEmpty()) return emptySet()
    return previous.keys.filterTo(linkedSetOf()) { id ->
        val now = current[id]
        now != null && now != previous[id]
    }
}

internal fun encodeModelFingerprints(fingerprints: Map<String, String>): String {
    val root = JSONObject()
    fingerprints.toSortedMap().forEach { (id, fingerprint) -> root.put(id, fingerprint) }
    return root.toString()
}

internal fun decodeModelFingerprints(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        val root = JSONObject(raw)
        val out = linkedMapOf<String, String>()
        for (key in root.keys()) {
            if (key.isBlank()) continue
            val value = root.optString(key)
            if (value.isNotBlank()) out[key] = value
        }
        out
    }.getOrDefault(emptyMap())
}

internal fun shouldPersistAutoTestResult(
    result: ProviderTestResult,
    enabled: Boolean,
    signatureUnchanged: Boolean,
): Boolean = enabled && signatureUnchanged && !result.networkUnavailable

/**
 * Shared existing-model add path: when a preset model already exists but its enabled flag differs
 * from the requested enable, update it through saveModelEdit first; only on success clear the old
 * result, mark it added and return its id.
 */
internal suspend fun applyExistingModelAdd(
    existing: ProviderModelItem,
    source: ProviderSourceItem?,
    requestedEnable: Boolean,
    updateEnabled: suspend (ProviderSourceItem, ProviderModelItem, Boolean) -> Result<Unit>,
    clearTestResults: (Set<String>) -> Unit,
    markAdded: (String) -> Unit,
): Result<String> {
    if (existing.enable != requestedEnable) {
        val resolvedSource = source
            ?: return Result.failure(IllegalStateException("未找到来源: ${existing.sourceId}"))
        val edit = updateEnabled(resolvedSource, existing, requestedEnable)
        if (edit.isFailure) {
            return Result.failure(edit.exceptionOrNull() ?: IllegalStateException("保存启用状态失败"))
        }
    }
    clearTestResults(setOf(existing.id))
    markAdded(existing.id)
    return Result.success(existing.id)
}

private fun sha256Hex(text: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
