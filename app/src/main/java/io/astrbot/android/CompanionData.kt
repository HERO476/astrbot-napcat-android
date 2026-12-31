package io.astrbot.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.runtime.DurableFiles
import io.astrbot.android.runtime.NapCatRepository
import io.astrbot.android.runtime.OPENCODE_SESSION_HEADER
import io.astrbot.android.runtime.OpenCodeSessionStore
import io.astrbot.android.runtime.PresetRepository
import io.astrbot.android.runtime.RuntimeService
import io.astrbot.android.runtime.RuntimeStore
import io.astrbot.android.runtime.ensureOpenCodeSessionHeader
import io.astrbot.android.runtime.ensureOpenCodeSessions
import io.astrbot.android.runtime.isOpenCodePresetSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM encrypted store backed by Android Keystore. No plaintext secret is written to disk or logs. */
class CompanionSecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("companion_secure", Context.MODE_PRIVATE)
    private val alias = "companion.secrets.v1"
    private fun enc(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun dec(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    @Synchronized
    fun put(name: String, value: String) {
        val map = readMap().toMutableMap()
        map[name] = value
        writeMap(map)
    }

    @Synchronized
    fun remove(name: String) {
        val map = readMap().toMutableMap()
        if (map.remove(name) != null) writeMap(map)
    }

    @Synchronized
    fun get(name: String): String? = readMap()[name]?.takeIf { it.isNotBlank() }

    @Synchronized
    fun contains(name: String): Boolean = readMap().containsKey(name) && readMap()[name]?.isNotBlank() == true

    @Synchronized
    fun clear() = prefs.edit().remove("blob").commit()

    private fun readMap(): Map<String, String> {
        val raw = prefs.getString("blob", null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val key = encryptionKey(create = false) ?: return emptyMap()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, dec(obj.getString("iv"))))
            cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(dec(obj.getString("data"))).toString(Charsets.UTF_8)
            val source = JSONObject(plain)
            source.keys().asSequence().associateWith { source.optString(it) }
        }.getOrDefault(emptyMap())
    }

    private fun writeMap(map: Map<String, String>) {
        val plain = JSONObject().apply { map.forEach { (k, v) -> put(k, v) } }.toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(create = true)!!)
        cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
        val blob = JSONObject()
            .put("version", 1)
            .put("iv", enc(cipher.iv))
            .put("data", enc(cipher.doFinal(plain.toByteArray(Charsets.UTF_8))))
            .toString()
        check(prefs.edit().putString("blob", blob).commit()) { "无法保存加密凭据" }
    }

    private fun encryptionKey(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }
}

internal class SavedRestartFailure(cause: Throwable) : IllegalStateException(
    "更改已保存，AstrBot 未确认启动。请检查运行状态或重试启动。", cause
)

internal val Result<*>.writeCommitted: Boolean
    get() = isSuccess || exceptionOrNull() is SavedRestartFailure

internal object CompanionRuntimeControl {
    // Shared by the model, persona and thinking settings. RuntimeService has its
    // own command lock, which must remain available while we await its commands.
    private val edits = Mutex()
    private val warning = MutableStateFlow<String?>(null)
    val restartWarning = warning.asStateFlow()
    fun dismissWarning() { warning.value = null }

    private suspend fun stopAstrBotIfRunning(context: Context): Boolean {
        val status = RuntimeStore.state.value.services[ServiceId.ASTRBOT]
        if (status == null || (!status.desiredRunning && status.process == ProcessState.STOPPED)) return false
        val request = RuntimeService.command(context, "stop", ServiceId.ASTRBOT)
        val done = withTimeoutOrNull(60_000) {
            RuntimeStore.state.first { it.completedOperation == request || request !in it.pendingRequests }
        } ?: error("等待 AstrBot 停止超时，已中止写入")
        check(done.error == null) { "AstrBot 停止失败，已中止写入" }
        val stopped = withTimeoutOrNull(8_000) {
            RuntimeStore.state.first {
                val s = it.services[ServiceId.ASTRBOT]
                s?.process == ProcessState.STOPPED && !s.desiredRunning && !it.busy
            }
        }
        check(stopped != null) { "AstrBot 未能停止，已中止写入" }
        return true
    }

    private suspend fun startAstrBot(context: Context) {
        val request = RuntimeService.command(context, "start", ServiceId.ASTRBOT)
        val done = withTimeoutOrNull(60_000) {
            RuntimeStore.state.first { it.completedOperation == request || request !in it.pendingRequests }
        } ?: error("等待 AstrBot 启动超时")
        check(done.error == null) { done.error ?: "AstrBot 启动失败" }
        val ready = withTimeoutOrNull(8_000) {
            RuntimeStore.state.first {
                val service = it.services[ServiceId.ASTRBOT]
                it.error != null || service?.process == ProcessState.RUNNING ||
                    service?.process == ProcessState.CRASHED || service?.desiredRunning != true
            }
        }
        val service = ready?.services?.get(ServiceId.ASTRBOT)
        check(ready?.error == null && service?.desiredRunning == true && service.process == ProcessState.RUNNING) {
            "未检测到 AstrBot 正在运行"
        }
        warning.value = null
    }

    suspend fun retryStart(context: Context): Result<Unit> = edits.withLock {
        runCatching {
            if (RuntimeStore.state.value.services[ServiceId.ASTRBOT]?.process != ProcessState.RUNNING) {
                startAstrBot(context)
            }
            warning.value = null
        }.onFailure { warning.value = "AstrBot 仍未启动，请回首页查看日志后重试。" }
    }

    suspend fun <T> withAstrBotStopped(context: Context, block: suspend () -> T): T = edits.withLock {
        // A screen change must not cancel the restart after the stop has been requested.
        withContext(kotlinx.coroutines.NonCancellable) {
            val wasRunning = stopAstrBotIfRunning(context)
            // Keep a private rollback point before changing model, security, or
            // persona data. The snapshot is created while AstrBot is stopped so
            // SQLite and JSON files are internally consistent.
            runCatching { MutationSafety.createConfigSnapshot(context, "编辑机器人配置") }
                .onFailure {
                    warning.value = "无法创建自动备份，已取消本次写入。请检查剩余空间后重试。"
                    if (wasRunning) runCatching { startAstrBot(context) }
                    throw it
                }
            val write = runCatching { block() }
            if (wasRunning) {
                val failure = runCatching { startAstrBot(context) }.exceptionOrNull()
                if (failure != null) {
                    if (write.isSuccess) {
                        val saved = SavedRestartFailure(failure)
                        warning.value = saved.message
                        throw saved
                    }
                    warning.value = "写入失败，AstrBot 也未能恢复运行。可以只重试启动。"
                    write.exceptionOrNull()?.addSuppressed(failure)
                }
            }
            write.getOrThrow()
        }
    }
}

data class ProviderSourceItem(
    val id: String,
    val provider: String,
    val type: String,
    val apiBase: String,
    val timeout: Int,
    val proxy: String,
    val preset: Boolean,
    val extra: JSONObject,
)

data class ProviderModelItem(
    val id: String,
    val sourceId: String,
    val model: String,
    val enable: Boolean,
    val preset: Boolean,
    val extra: JSONObject,
)

data class ProviderSnapshot(
    val sources: List<ProviderSourceItem> = emptyList(),
    val models: List<ProviderModelItem> = emptyList(),
    val configReady: Boolean = false,
    val keyConfigured: Set<String> = emptySet(),
    val testResults: Map<String, ProviderTestResult> = emptyMap(),
    val addedModelIds: Set<String> = emptySet(),
    val error: String? = null,
)

data class ProviderTestResult(
    val ok: Boolean,
    val message: String,
    val latencyMs: Long? = null,
    val networkUnavailable: Boolean = false,
)

internal fun encodeProviderTestResults(results: Map<String, ProviderTestResult>): String {
    val root = JSONObject()
    results.toSortedMap().forEach { (id, result) ->
        val item = JSONObject()
            .put("ok", result.ok)
            .put("message", result.message)
            .put("networkUnavailable", result.networkUnavailable)
        result.latencyMs?.let { item.put("latencyMs", it) }
        root.put(id, item)
    }
    return root.toString()
}

internal fun decodeProviderTestResults(raw: String?): Map<String, ProviderTestResult> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        val root = JSONObject(raw)
        val out = linkedMapOf<String, ProviderTestResult>()
        for (key in root.keys()) {
            val id = key.takeIf { it.isNotBlank() } ?: continue
            val item = root.optJSONObject(key) ?: continue
            val latency = if (item.has("latencyMs") && !item.isNull("latencyMs")) item.optLong("latencyMs") else null
            out[id] = ProviderTestResult(
                ok = item.optBoolean("ok", false),
                message = item.optString("message"),
                latencyMs = latency,
                networkUnavailable = item.optBoolean("networkUnavailable", false),
            )
        }
        out
    }.getOrDefault(emptyMap())
}

class CompanionProviderRepository(private val context: Context) {
    val secrets = CompanionSecretStore(context)
    private val mutex = Mutex()
    private val testMutex = Mutex()
    private val testResultLock = Any()
    private val addedLock = Any()
    private val addedModels = mutableSetOf<String>()
    private val testPrefs = context.getSharedPreferences("companion_provider_tests", Context.MODE_PRIVATE)
    private val providerUiPrefs = context.getSharedPreferences("companion_provider_ui", Context.MODE_PRIVATE)
    private val dataDir = File(context.filesDir, "persistent/astrbot/data")
    private val configFile = File(dataDir, "cmd_config.json")
    private val presetFile by lazy {
        JSONObject(context.assets.open("runtime/presets/provider-presets.json").bufferedReader().use { it.readText() })
    }
    private val presetSourceIds: Set<String>
        get() = (0 until (presetFile.optJSONArray("provider_sources")?.length() ?: 0))
            .mapNotNull { presetFile.optJSONArray("provider_sources")?.optJSONObject(it)?.optString("id") }
            .filter { it.isNotBlank() }.toSet()
    private val presetModelIds: Set<String>
        get() = (0 until (presetFile.optJSONArray("provider")?.length() ?: 0))
            .mapNotNull { presetFile.optJSONArray("provider")?.optJSONObject(it)?.optString("id") }
            .filter { it.isNotBlank() }.toSet()
    private val testResults = mutableMapOf<String, ProviderTestResult>()
    private val mutableSnapshot = MutableStateFlow(ProviderSnapshot())
    val snapshot: StateFlow<ProviderSnapshot> = mutableSnapshot.asStateFlow()
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoStarted = AtomicBoolean(false)
    private val mutableAutoProgress = MutableStateFlow(AiModelAutoTestProgress())
    val autoTestProgress: StateFlow<AiModelAutoTestProgress> = mutableAutoProgress.asStateFlow()
    private val autoTester = AiModelAutoTester(
        testOne = { model -> testConnectionForBackground(model.id) },
        // Manual "自动测试" always records results (including disabled/network-unavailable models).
        testOneManual = { model -> testConnection(model.id) },
        labelOf = { model ->
            val sourceName = snapshot.value.sources.firstOrNull { it.id == model.sourceId }
                ?.provider?.takeIf { it.isNotBlank() } ?: model.sourceId
            "$sourceName · ${model.model.ifBlank { model.id }}"
        },
        onProgress = { progress -> mutableAutoProgress.value = progress },
    )

    init {
        decodeProviderTestResults(runCatching { testPrefs.getString(KEY_PROVIDER_TEST_RESULTS, null) }.getOrNull())
            .forEach { (id, result) -> testResults[id] = result }
        decodeAddedModelIds(runCatching { providerUiPrefs.getString(KEY_ADDED_MODEL_IDS, null) }.getOrNull())
            .forEach { id -> addedModels.add(id) }
    }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun keyName(sourceId: String) = "provider_key:$sourceId"

    /**
     * App-level entry (called from Application.onCreate): runs one shared repository instance and
     * starts background serial auto-testing of enabled untested models even if the AI page is never opened.
     */
    fun ensureBackgroundAutoTestStarted() {
        if (!autoStarted.compareAndSet(false, true)) return
        autoScope.launch {
            runCatching { refresh() }
            snapshot.collect { current ->
                autoTester.runAuto(current.models, current.testResults.keys)
            }
        }
    }

    suspend fun runManualAutoTest(): Int {
        val visible = visibleAiModels(snapshot.value)
        return autoTester.runManual(visible)
    }

    suspend fun refresh() = mutex.withLock { refreshLocked() }

    private suspend fun refreshLocked() {
        val config = withContext(Dispatchers.IO) {
            if (!configFile.isFile) null else runCatching {
                JSONObject(configFile.readText().removePrefix("\uFEFF"))
            }.getOrNull()
        }
        val fromConfig = config != null && (config.has("provider_sources") || config.has("provider"))
        val sourceArray = if (fromConfig) config!!.optJSONArray("provider_sources") else presetFile.optJSONArray("provider_sources")
        val modelArray = if (fromConfig) config!!.optJSONArray("provider") else presetFile.optJSONArray("provider")
        val openCodeSession = withContext(Dispatchers.IO) { OpenCodeSessionStore.get(context) }
        val sources = mutableListOf<ProviderSourceItem>()
        for (i in 0 until (sourceArray?.length() ?: 0)) {
            val o = sourceArray?.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            // Migrate existing plaintext key from AstrBot config into encrypted storage once.
            val existingKey = o.optJSONArray("key")?.optString(0).orEmpty()
            if (existingKey.isNotBlank() && secrets.get(keyName(id)) == null) {
                withContext(Dispatchers.IO) { runCatching { secrets.put(keyName(id), existingKey) } }
            }
            val sourceObject = JSONObject(o.toString())
            if (isOpenCodePresetSource(id)) ensureOpenCodeSessionHeader(sourceObject, openCodeSession)
            sources += ProviderSourceItem(
                id = id,
                provider = o.optString("provider", id),
                type = o.optString("type", "openai_chat_completion"),
                apiBase = o.optString("api_base"),
                timeout = o.optInt("timeout", 120),
                proxy = o.optString("proxy"),
                preset = id in presetSourceIds,
                extra = sourceObject,
            )
        }
        val models = mutableListOf<ProviderModelItem>()
        for (i in 0 until (modelArray?.length() ?: 0)) {
            val o = modelArray?.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            models += ProviderModelItem(
                id = id,
                sourceId = o.optString("provider_source_id"),
                model = o.optString("model"),
                enable = o.optBoolean("enable", false),
                preset = id in presetModelIds,
                extra = o,
            )
        }
        val keyMap = sources.associate { it.id to keyFor(it.id) }
        val keys = keyMap.filterValues { !it.isNullOrBlank() }.keys
        val sourceById = sources.associateBy { it.id }
        val currentFingerprints = models.associate { model ->
            model.id to modelConfigFingerprint(
                model = model,
                source = sourceById[model.sourceId],
                keyFingerprint = providerKeyFingerprint(keyMap[model.sourceId]),
            )
        }
        val previousFingerprints = withContext(Dispatchers.IO) {
            decodeModelFingerprints(runCatching { providerUiPrefs.getString(KEY_MODEL_FINGERPRINTS, null) }.getOrNull())
        }
        withContext(Dispatchers.IO) { migrateLegacyVisibleModels(models, keys) }
        val changed = changedModelFingerprints(previousFingerprints, currentFingerprints)
        if (changed.isNotEmpty()) {
            clearTestResults(changed)
        }
        if (previousFingerprints != currentFingerprints) {
            withContext(Dispatchers.IO) {
                runCatching {
                    providerUiPrefs.edit()
                        .putString(KEY_MODEL_FINGERPRINTS, encodeModelFingerprints(currentFingerprints))
                        .commit()
                }
            }
        }
        mutableSnapshot.value = ProviderSnapshot(
            sources = sources,
            models = models,
            configReady = configFile.isFile,
            keyConfigured = keys,
            testResults = synchronized(testResultLock) { testResults.toMap() },
            addedModelIds = synchronized(addedLock) { addedModels.toSet() },
        )
    }

    /**
     * One-time upgrade migration: previously visible enabled models and all models of providers
     * that already had a configured Key become explicit addedModelIds. Key presence alone never
     * exposes preset models after this migration (fresh installs also mark done with empty set).
     */
    private fun migrateLegacyVisibleModels(models: List<ProviderModelItem>, keys: Set<String>) {
        if (providerUiPrefs.getBoolean(KEY_VISIBILITY_MIGRATION_DONE, false)) return
        val migrateIds = legacyVisibleModelIdsToMigrate(models, keys)
        synchronized(addedLock) {
            addedModels.addAll(migrateIds)
            runCatching {
                providerUiPrefs.edit()
                    .putString(KEY_ADDED_MODEL_IDS, encodeAddedModelIds(addedModels))
                    .putBoolean(KEY_VISIBILITY_MIGRATION_DONE, true)
                    .commit()
            }
        }
    }

    internal fun clearTestResults(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(testResultLock) {
            var removed = false
            ids.forEach { id -> if (testResults.remove(id) != null) removed = true }
            if (removed) {
                runCatching {
                    testPrefs.edit()
                        .putString(KEY_PROVIDER_TEST_RESULTS, encodeProviderTestResults(testResults))
                        .commit()
                }
            }
            mutableSnapshot.value = mutableSnapshot.value.copy(testResults = testResults.toMap())
        }
        autoTester.forgetAttempted(ids)
    }

    internal fun markModelAdded(modelId: String) {
        val id = modelId.trim()
        if (id.isEmpty()) return
        synchronized(addedLock) {
            if (addedModels.add(id)) {
                runCatching {
                    providerUiPrefs.edit().putString(KEY_ADDED_MODEL_IDS, encodeAddedModelIds(addedModels)).commit()
                }
            }
            mutableSnapshot.value = mutableSnapshot.value.copy(addedModelIds = addedModels.toSet())
        }
    }

    internal fun catalogProviders(): List<ProviderCatalogEntry> =
        providerCatalogFrom(runCatching { presetFile }.getOrNull(), snapshot.value)

    /**
     * Adds a model chosen in the provider/model flow without creating a duplicate config entry if
     * the same provider+model already exists (e.g. a hidden preset model); marks it as added so it
     * shows on the main page and joins the untested auto-test queue.
     */
    suspend fun ensureModelAdded(sourceId: String, model: String, enable: Boolean = false): Result<String> {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("模型 ID 不能为空"))
        val existing = snapshot.value.models.firstOrNull {
            it.sourceId == sourceId && it.model.trim() == trimmed
        }
        if (existing != null) {
            // Re-adding a previously hidden preset updates desired enable state first, then clears
            // the old result and marks it added so it joins the untested queue when enabled.
            val source = snapshot.value.sources.firstOrNull { it.id == existing.sourceId }
            return applyExistingModelAdd(
                existing = existing,
                source = source,
                requestedEnable = enable,
                updateEnabled = { resolvedSource, model, requested ->
                    saveModelEdit(
                        model.sourceId,
                        model.id,
                        model.model,
                        resolvedSource.apiBase,
                        resolvedSource.timeout,
                        resolvedSource.proxy,
                        requested,
                        null,
                    )
                },
                clearTestResults = { ids -> clearTestResults(ids) },
                markAdded = { id -> markModelAdded(id) },
            )
        }
        return addModel(sourceId, trimmed, enable)
    }

    /** Writes one connectivity result back into the snapshot and persists it immediately. */
    internal fun recordTestResult(providerId: String, result: ProviderTestResult) {
        synchronized(testResultLock) {
            testResults[providerId] = result
            val encoded = encodeProviderTestResults(testResults)
            runCatching { testPrefs.edit().putString(KEY_PROVIDER_TEST_RESULTS, encoded).commit() }
            mutableSnapshot.value = mutableSnapshot.value.copy(testResults = testResults.toMap())
        }
    }

    fun keyFor(sourceId: String): String? = secrets.get(keyName(sourceId))
        ?: runCatching {
            val doc = if (configFile.isFile) JSONObject(configFile.readText().removePrefix("\uFEFF")) else return@runCatching null
            val arr = doc.optJSONArray("provider_sources") ?: return@runCatching null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == sourceId) return@runCatching o.optJSONArray("key")?.optString(0)?.takeIf { it.isNotBlank() }
            }
            null
        }.getOrNull()

    fun maskedKey(sourceId: String): String {
        val key = keyFor(sourceId) ?: return "未配置"
        return if (key.length <= 4) "已配置" else "已配置 · 尾号 ${key.takeLast(4)}"
    }

    suspend fun saveKey(sourceId: String, key: String): Result<Unit> = mutex.withLock {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return@withLock Result.failure(IllegalArgumentException("API Key 不能为空"))
        runCatching {
            withContext(Dispatchers.IO) { secrets.put(keyName(sourceId), trimmed) }
        }.mapCatching { refreshLocked() }
    }

    suspend fun saveKeyAndApply(sourceId: String, key: String): Result<Unit> = mutex.withLock {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return@withLock Result.failure(IllegalArgumentException("API Key 不能为空"))
        runCatching { withContext(Dispatchers.IO) { secrets.put(keyName(sourceId), trimmed) } }
            .getOrElse { return@withLock Result.failure(it) }
        if (configFile.isFile) {
            mutateConfig(sourceId) { }
        } else {
            refreshLocked()
            Result.success(Unit)
        }
    }

    suspend fun removeKey(sourceId: String): Result<Unit> = mutex.withLock {
        runCatching { withContext(Dispatchers.IO) { secrets.remove(keyName(sourceId)) } }
            .getOrElse { return@withLock Result.failure(it) }
        if (configFile.isFile) {
            mutateConfig { doc ->
                val arr = doc.optJSONArray("provider_sources")
                for (i in 0 until (arr?.length() ?: 0)) {
                    val o = arr?.optJSONObject(i) ?: continue
                    if (o.optString("id") == sourceId) o.put("key", JSONArray())
                }
            }
        } else {
            refreshLocked()
            Result.success(Unit)
        }
    }

    private suspend fun mutateConfig(syncSource: String? = null, mutate: (JSONObject) -> Unit): Result<Unit> {
        if (!configFile.isFile) {
            return Result.failure(IllegalStateException("尚未生成 AstrBot 配置，请先完成一键准备并启动一次 AstrBot"))
        }
        val result = runCatching {
            CompanionRuntimeControl.withAstrBotStopped(context) {
                withContext(Dispatchers.IO) {
                    // AstrBot may flush its own changes during shutdown. Read only after it stops.
                    val latest = configFile.readText()
                    val document = JSONObject(latest.removePrefix("\uFEFF"))
                    mutate(document)
                    ensureOpenCodeSessions(document, OpenCodeSessionStore.get(context))
                    if (syncSource != null) {
                        val sources = document.optJSONArray("provider_sources")
                        val source = (0 until (sources?.length() ?: 0)).mapNotNull { sources?.optJSONObject(it) }
                            .firstOrNull { it.optString("id") == syncSource }
                            ?: error("来源不存在，请刷新模型列表")
                        val key = keyFor(syncSource)
                        if (!key.isNullOrBlank()) source.put("key", JSONArray().put(key))
                    }
                    check(configFile.readText() == latest) { "配置已被其他操作修改，请刷新后重试" }
                    DurableFiles.write(configFile, document)
                    val back = JSONObject(configFile.readText().removePrefix("\uFEFF"))
                    check(back.has("provider_sources") || back.has("provider")) { "配置读回校验失败" }
                }
            }
        }
        if (result.writeCommitted) refreshLocked()
        return result
    }

    suspend fun saveModelEdit(
        sourceId: String,
        providerId: String,
        model: String,
        apiBase: String,
        timeout: Int,
        proxy: String,
        enabled: Boolean,
        newKey: String?,
        supportsImage: Boolean? = null,
    ): Result<Unit> = mutex.withLock {
        val trimmedModel = model.trim()
        val trimmedBase = apiBase.trim()
        if (trimmedModel.isEmpty()) return@withLock Result.failure(IllegalArgumentException("模型 ID 不能为空"))
        if (!trimmedBase.startsWith("https://")) return@withLock Result.failure(IllegalArgumentException("Base URL 必须使用 HTTPS"))
        if (timeout !in 1..300) return@withLock Result.failure(IllegalArgumentException("超时必须为 1–300 秒"))
        if (!newKey.isNullOrBlank()) {
            runCatching { withContext(Dispatchers.IO) { secrets.put(keyName(sourceId), newKey.trim()) } }
                .getOrElse { return@withLock Result.failure(it) }
        }
        val key = keyFor(sourceId)
        if (enabled && key.isNullOrBlank()) {
            return@withLock Result.failure(IllegalArgumentException("请先填写 API Key 再启用该模型"))
        }
        // Compare against the form's baseline, then patch only edited fields in
        // the document read after shutdown. The provider can be shared by models.
        val before = snapshot.value
        val source = before.sources.firstOrNull { it.id == sourceId }
        val previous = before.models.firstOrNull { it.id == providerId }
        val previousVision = previous?.let { modelVisionCapability(it) }
        val syncKey = !newKey.isNullOrBlank() || (enabled && previous?.enable != true)
        mutateConfig(if (syncKey) sourceId else null) { doc ->
            val sources = doc.getJSONArray("provider_sources")
            val currentSource = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
                .firstOrNull { it.optString("id") == sourceId } ?: error("来源已变更，请刷新后重试")
            if (source?.apiBase != trimmedBase) currentSource.put("api_base", trimmedBase)
            if (source?.timeout != timeout) currentSource.put("timeout", timeout)
            if (source?.proxy != proxy.trim()) currentSource.put("proxy", proxy.trim())
            val models = doc.getJSONArray("provider")
            val current = (0 until models.length()).mapNotNull { models.optJSONObject(it) }
                .firstOrNull { it.optString("id") == providerId } ?: error("未找到模型 $providerId")
            check(current.optString("provider_source_id") == sourceId) { "模型来源已变更，请刷新后重试" }
            if (previous?.model != trimmedModel) current.put("model", trimmedModel)
            if (previous?.enable != enabled) current.put("enable", enabled)
            if (supportsImage != null && (previousVision == null || previousVision == ModelVisionCapability.UNDECLARED ||
                    supportsImage != (previousVision == ModelVisionCapability.SUPPORTED))) {
                current.put("modalities", updatedModalities(current.optJSONArray("modalities"), supportsImage))
            }
        }
    }

    suspend fun addModel(sourceId: String, model: String, enable: Boolean, supportsImage: Boolean = false): Result<String> = mutex.withLock {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) return@withLock Result.failure(IllegalArgumentException("模型 ID 不能为空"))
        var createdId = ""
        val result = mutateConfig(if (enable) sourceId else null) { doc ->
            val sources = doc.optJSONArray("provider_sources") ?: JSONArray().also { doc.put("provider_sources", it) }
            val source = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }.firstOrNull { it.optString("id") == sourceId }
                ?: error("来源不存在: $sourceId")
            val models = doc.optJSONArray("provider") ?: JSONArray().also { doc.put("provider", it) }
            val existing = (0 until models.length()).mapNotNull { models.optJSONObject(it)?.optString("id") }.toSet()
            val baseId = "$sourceId-${trimmed.replace(Regex("[^A-Za-z0-9._-]"), "-")}"
            createdId = baseId
            var suffix = 2
            while (createdId in existing) createdId = "$baseId-${suffix++}"
            if (enable && keyFor(sourceId).isNullOrBlank()) error("请先填写 API Key 再启用该模型")
            models.put(
                JSONObject()
                    .put("id", createdId)
                    .put("provider_source_id", sourceId)
                    .put("type", source.optString("type", "openai_chat_completion"))
                    .put("provider_type", source.optString("provider_type", "chat_completion"))
                    .put("model", trimmed)
                    .put("enable", enable)
                    .put("modalities", updatedModalities(null, supportsImage)),
            )
        }
        if (result.writeCommitted) markModelAdded(createdId)
        result.map { createdId }
    }

    suspend fun addSource(id: String, type: String, apiBase: String): Result<Unit> = mutex.withLock {
        val trimmedId = id.trim()
        val trimmedBase = apiBase.trim()
        if (!trimmedId.matches(Regex("[A-Za-z0-9._-]{2,48}"))) return@withLock Result.failure(IllegalArgumentException("来源 ID 仅支持 2–48 位字母数字._-"))
        if (!trimmedBase.startsWith("https://")) return@withLock Result.failure(IllegalArgumentException("Base URL 必须使用 HTTPS"))
        mutateConfig { doc ->
            val sources = doc.optJSONArray("provider_sources") ?: JSONArray().also { doc.put("provider_sources", it) }
            if ((0 until sources.length()).any { sources.optJSONObject(it)?.optString("id") == trimmedId }) error("来源 ID 已存在")
            sources.put(
                JSONObject()
                    .put("id", trimmedId)
                    .put("provider", trimmedId)
                    .put("type", type)
                    .put("provider_type", "chat_completion")
                    .put("api_base", trimmedBase)
                    .put("key", JSONArray())
                    .put("timeout", 120)
                    .put("proxy", "")
                    .put("custom_headers", JSONObject()),
            )
        }
    }

    suspend fun deleteModel(providerId: String): Result<Unit> = mutex.withLock {
        // Preset ids stay in the PresetRepository ledger; removing them here prevents resurrection.
        mutateConfig { doc ->
            val models = doc.optJSONArray("provider") ?: error("模型列表不存在，请刷新后重试")
            val remaining = JSONArray()
            var removed = false
            for (i in 0 until models.length()) {
                val o = models.optJSONObject(i) ?: continue
                if (o.optString("id") == providerId) removed = true else remaining.put(o)
            }
            check(removed) { "未找到模型 $providerId" }
            doc.put("provider", remaining)
        }.also { if (it.writeCommitted) clearTestResults(setOf(providerId)) }
    }

    private suspend fun runConnectionTest(providerId: String): ProviderTestResult = withContext(Dispatchers.IO) {
        val snap = snapshot.value
        val model = snap.models.firstOrNull { it.id == providerId }
            ?: return@withContext ProviderTestResult(false, "未找到模型")
        val source = snap.sources.firstOrNull { it.id == model.sourceId }
            ?: return@withContext ProviderTestResult(false, "未找到来源")
        val key = keyFor(source.id)
        if (key.isNullOrBlank()) {
            return@withContext ProviderTestResult(false, "请先填写 API Key")
        }
        if (!source.apiBase.startsWith("https://") || model.model.isBlank()) {
            return@withContext ProviderTestResult(false, "Base URL 或模型 ID 无效")
        }
        val started = System.currentTimeMillis()
        val customHeaders = source.extra.optJSONObject("custom_headers")?.let { JSONObject(it.toString()) } ?: JSONObject()
        if (isOpenCodePresetSource(source.id) && customHeaders.optString(OPENCODE_SESSION_HEADER).isBlank()) {
            customHeaders.put(OPENCODE_SESSION_HEADER, withContext(Dispatchers.IO) { OpenCodeSessionStore.get(context) })
        }
        val inference = buildProviderInferenceRequest(source.type, source.apiBase, model.model, key, customHeaders)
        try {
            val requestBuilder = Request.Builder().url(inference.url)
            inference.headers.forEach { (name, value) -> requestBuilder.header(name, value) }
            val request = requestBuilder.post(inference.body.toRequestBody("application/json".toMediaType())).build()
            client.newCall(request).execute().use { response ->
                val code = response.code
                val body = response.body?.string().orEmpty()
                val latency = System.currentTimeMillis() - started
                providerTestResultForResponse(code, body, latency)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (timeout: java.net.SocketTimeoutException) {
            ProviderTestResult(false, "连接超时（8 秒）", System.currentTimeMillis() - started, networkUnavailable = true)
        } catch (io: java.io.IOException) {
            ProviderTestResult(false, "网络不可达：${io.message ?: "连接失败"}", System.currentTimeMillis() - started, networkUnavailable = true)
        } catch (t: Throwable) {
            ProviderTestResult(false, "连通测试失败：${t.message ?: t.javaClass.simpleName}", System.currentTimeMillis() - started)
        }
    }

    /** Manual/single-model test: serialized and always records its result. */
    suspend fun testConnection(providerId: String): ProviderTestResult = testMutex.withLock {
        val result = runConnectionTest(providerId)
        recordTestResult(providerId, result)
        result
    }

    /**
     * Background auto test: enabled models only; transient network unavailability is not persisted
     * as a failure (model stays untested for next startup/manual retry); stale results from a model
     * changed during the request are discarded and requeued.
     */
    internal suspend fun testConnectionForBackground(providerId: String): ProviderTestResult {
        val before = snapshot.value
        val beforeModel = before.models.firstOrNull { it.id == providerId }
        if (beforeModel == null || !beforeModel.enable) {
            return ProviderTestResult(false, "模型已停用，跳过自动测试", networkUnavailable = true)
        }
        val beforeSignature = testSignature(before, providerId)
        val result = testMutex.withLock {
            val current = snapshot.value
            val model = current.models.firstOrNull { it.id == providerId }
            if (model == null || !model.enable) {
                return@withLock ProviderTestResult(false, "模型已停用，跳过自动测试", networkUnavailable = true)
            }
            runConnectionTest(providerId)
        }
        val after = snapshot.value
        val afterModel = after.models.firstOrNull { it.id == providerId }
        val signatureUnchanged = testSignature(after, providerId) == beforeSignature
        if (afterModel == null || !afterModel.enable || !signatureUnchanged) {
            autoTester.forgetAttempted(setOf(providerId))
            return result
        }
        if (!shouldPersistAutoTestResult(result, enabled = true, signatureUnchanged = true)) {
            // Network unavailable / timeout: do not mark failed; retry on next startup or manual action.
            return result
        }
        recordTestResult(providerId, result)
        return result
    }

    private fun testSignature(snap: ProviderSnapshot, providerId: String): String? {
        val model = snap.models.firstOrNull { it.id == providerId } ?: return null
        val source = snap.sources.firstOrNull { it.id == model.sourceId } ?: return null
        return modelConfigFingerprint(model, source, providerKeyFingerprint(keyFor(source.id)))
    }

    companion object {
        @Volatile private var sharedInstance: CompanionProviderRepository? = null

        /** App-wide repository shared by ManagerApplication background testing and the AI page. */
        fun shared(context: Context): CompanionProviderRepository {
            val app = context.applicationContext
            val instance = sharedInstance ?: synchronized(this) {
                sharedInstance ?: CompanionProviderRepository(app).also { sharedInstance = it }
            }
            instance.ensureBackgroundAutoTestStarted()
            return instance
        }

        fun initialize(context: Context) {
            shared(context)
        }

        private const val KEY_PROVIDER_TEST_RESULTS = "provider_test_results"
        private const val KEY_ADDED_MODEL_IDS = "added_model_ids"
        private const val KEY_MODEL_FINGERPRINTS = "model_fingerprints"
        private const val KEY_VISIBILITY_MIGRATION_DONE = "visibility_migration_done_v1"
    }
}
