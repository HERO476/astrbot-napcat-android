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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

internal object CompanionRuntimeControl {
    suspend fun stopAstrBotIfRunning(context: Context): Boolean {
        val status = RuntimeStore.state.value.services[ServiceId.ASTRBOT]
        val active = status != null && (status.desiredRunning || status.process != ProcessState.STOPPED)
        if (!active) return false
        val request = RuntimeService.command(context, "stop", ServiceId.ASTRBOT)
        withTimeoutOrNull(60_000) { RuntimeStore.state.first { it.completedOperation == request } }
        withTimeoutOrNull(8_000) {
            RuntimeStore.state.first {
                val s = it.services[ServiceId.ASTRBOT]
                s?.process == ProcessState.STOPPED && s.desiredRunning == false && !it.busy
            }
        }
        val now = RuntimeStore.state.value.services[ServiceId.ASTRBOT]
        check(now?.process == ProcessState.STOPPED) { "AstrBot 未能停止，已中止写入" }
        return true
    }

    suspend fun startAstrBot(context: Context) {
        val request = RuntimeService.command(context, "start", ServiceId.ASTRBOT)
        withTimeoutOrNull(12_000) {
            RuntimeStore.state.first {
                it.completedOperation == request ||
                    it.services[ServiceId.ASTRBOT]?.let { s -> s.desiredRunning && s.process != ProcessState.STOPPED } == true
            }
        }
    }

    suspend fun <T> withAstrBotStopped(context: Context, block: suspend () -> T): T {
        val wasRunning = stopAstrBotIfRunning(context)
        try {
            return block()
        } finally {
            if (wasRunning) runCatching { startAstrBot(context) }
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
    val error: String? = null,
)

data class ProviderTestResult(
    val ok: Boolean,
    val message: String,
    val latencyMs: Long? = null,
)

internal fun encodeProviderTestResults(results: Map<String, ProviderTestResult>): String {
    val root = JSONObject()
    results.toSortedMap().forEach { (id, result) ->
        val item = JSONObject()
            .put("ok", result.ok)
            .put("message", result.message)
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
    private val testPrefs = context.getSharedPreferences("companion_provider_tests", Context.MODE_PRIVATE)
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

    init {
        decodeProviderTestResults(runCatching { testPrefs.getString(KEY_PROVIDER_TEST_RESULTS, null) }.getOrNull())
            .forEach { (id, result) -> testResults[id] = result }
    }
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun keyName(sourceId: String) = "provider_key:$sourceId"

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
        val keys = sources.map { it.id }.filter { secrets.get(keyName(it)) != null }.toSet()
        mutableSnapshot.value = ProviderSnapshot(
            sources = sources,
            models = models,
            configReady = configFile.isFile,
            keyConfigured = keys,
            testResults = synchronized(testResultLock) { testResults.toMap() },
        )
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
            mutateConfig("provider-key") { }
        } else {
            refreshLocked()
            Result.success(Unit)
        }
    }

    suspend fun removeKey(sourceId: String): Result<Unit> = mutex.withLock {
        runCatching {
            withContext(Dispatchers.IO) { secrets.remove(keyName(sourceId)) }
            if (configFile.isFile) {
                CompanionRuntimeControl.withAstrBotStopped(context) {
                    val doc = JSONObject(configFile.readText().removePrefix("\uFEFF"))
                    val arr = doc.optJSONArray("provider_sources")
                    for (i in 0 until (arr?.length() ?: 0)) {
                        val o = arr?.optJSONObject(i) ?: continue
                        if (o.optString("id") == sourceId) o.put("key", JSONArray())
                    }
                    DurableFiles.write(configFile, doc)
                }
            }
            refreshLocked()
        }
    }

    private suspend fun mutateConfig(tag: String, mutate: (JSONObject) -> Unit): Result<Unit> {
        if (!configFile.isFile) {
            return Result.failure(IllegalStateException("尚未生成 AstrBot 配置，请先完成一键准备并启动一次 AstrBot"))
        }
        return runCatching {
            val oldText = withContext(Dispatchers.IO) { configFile.readText() }
            val openCodeSession = withContext(Dispatchers.IO) { OpenCodeSessionStore.get(context) }
            val document = JSONObject(oldText.removePrefix("\uFEFF"))
            mutate(document)
            // Always keep the stable OpenCode session header present for new and migrated sources.
            ensureOpenCodeSessions(document, openCodeSession)
            // Sync keys from encrypted storage into AstrBot config.
            val sources = document.optJSONArray("provider_sources")
            for (i in 0 until (sources?.length() ?: 0)) {
                val o = sources?.optJSONObject(i) ?: continue
                val key = secrets.get(keyName(o.optString("id")))
                if (key != null && key.isNotBlank()) o.put("key", JSONArray().put(key))
            }
            CompanionRuntimeControl.withAstrBotStopped(context) {
                withContext(Dispatchers.IO) {
                    DurableFiles.write(configFile, document)
                    // Read back and validate the write before reporting success.
                    val back = JSONObject(configFile.readText().removePrefix("\uFEFF"))
                    check(back.has("provider_sources") || back.has("provider")) { "配置读回校验失败" }
                }
            }
            refreshLocked()
        }.onFailure { err ->
            runCatching {
                if (configFile.isFile) {
                    // Ensure the old config remains readable; DurableFiles keeps .bak on atomic replacement failures.
                    JSONObject(configFile.readText().removePrefix("\uFEFF"))
                }
            }
            err
        }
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
    ): Result<Unit> = mutex.withLock {
        val trimmedModel = model.trim()
        val trimmedBase = apiBase.trim()
        if (trimmedModel.isEmpty()) return@withLock Result.failure(IllegalArgumentException("模型 ID 不能为空"))
        if (!trimmedBase.startsWith("https://")) return@withLock Result.failure(IllegalArgumentException("Base URL 必须使用 HTTPS"))
        if (timeout !in 1..300) return@withLock Result.failure(IllegalArgumentException("超时必须为 1–300 秒"))
        if (!newKey.isNullOrBlank()) {
            withContext(Dispatchers.IO) { runCatching { secrets.put(keyName(sourceId), newKey.trim()) } }
        }
        val key = keyFor(sourceId)
        if (enabled && key.isNullOrBlank()) {
            return@withLock Result.failure(IllegalArgumentException("请先填写 API Key 再启用该模型"))
        }
        mutateConfig("save") { doc ->
            val sources = doc.optJSONArray("provider_sources") ?: JSONArray().also { doc.put("provider_sources", it) }
            for (i in 0 until sources.length()) {
                val o = sources.optJSONObject(i) ?: continue
                if (o.optString("id") == sourceId) {
                    o.put("api_base", trimmedBase)
                    o.put("timeout", timeout)
                    o.put("proxy", proxy.trim())
                }
            }
            val models = doc.optJSONArray("provider") ?: JSONArray().also { doc.put("provider", it) }
            var found = false
            for (i in 0 until models.length()) {
                val o = models.optJSONObject(i) ?: continue
                if (o.optString("id") == providerId) {
                    o.put("model", trimmedModel)
                    o.put("enable", enabled)
                    found = true
                }
            }
            check(found) { "未找到模型 $providerId" }
        }
    }

    suspend fun addModel(sourceId: String, model: String, enable: Boolean): Result<String> = mutex.withLock {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) return@withLock Result.failure(IllegalArgumentException("模型 ID 不能为空"))
        var createdId = ""
        val result = mutateConfig("add") { doc ->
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
                    .put("enable", enable),
            )
        }
        result.map { createdId }
    }

    suspend fun addSource(id: String, type: String, apiBase: String): Result<Unit> = mutex.withLock {
        val trimmedId = id.trim()
        val trimmedBase = apiBase.trim()
        if (!trimmedId.matches(Regex("[A-Za-z0-9._-]{2,48}"))) return@withLock Result.failure(IllegalArgumentException("来源 ID 仅支持 2–48 位字母数字._-"))
        if (!trimmedBase.startsWith("https://")) return@withLock Result.failure(IllegalArgumentException("Base URL 必须使用 HTTPS"))
        mutateConfig("add-source") { doc ->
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
        mutateConfig("delete") { doc ->
            val models = doc.optJSONArray("provider") ?: return@mutateConfig
            val remaining = JSONArray()
            var removed = false
            for (i in 0 until models.length()) {
                val o = models.optJSONObject(i) ?: continue
                if (o.optString("id") == providerId) removed = true else remaining.put(o)
            }
            check(removed) { "未找到模型 $providerId" }
            doc.put("provider", remaining)
        }
    }

    suspend fun testConnection(providerId: String): ProviderTestResult = testMutex.withLock {
        withContext(Dispatchers.IO) {
            val snap = snapshot.value
            val model = snap.models.firstOrNull { it.id == providerId }
                ?: return@withContext ProviderTestResult(false, "未找到模型").also { recordTestResult(providerId, it) }
            val source = snap.sources.firstOrNull { it.id == model.sourceId }
                ?: return@withContext ProviderTestResult(false, "未找到来源").also { recordTestResult(providerId, it) }
            val key = keyFor(source.id)
            if (key.isNullOrBlank()) {
                return@withContext ProviderTestResult(false, "请先填写 API Key").also { recordTestResult(providerId, it) }
            }
            if (!source.apiBase.startsWith("https://") || model.model.isBlank()) {
                return@withContext ProviderTestResult(false, "Base URL 或模型 ID 无效").also { recordTestResult(providerId, it) }
            }
            val started = System.currentTimeMillis()
            val customHeaders = source.extra.optJSONObject("custom_headers")?.let { JSONObject(it.toString()) } ?: JSONObject()
            if (isOpenCodePresetSource(source.id) && customHeaders.optString(OPENCODE_SESSION_HEADER).isBlank()) {
                customHeaders.put(OPENCODE_SESSION_HEADER, withContext(Dispatchers.IO) { OpenCodeSessionStore.get(context) })
            }
            val inference = buildProviderInferenceRequest(source.type, source.apiBase, model.model, key, customHeaders)
            val result = try {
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
                ProviderTestResult(false, "连接超时（8 秒）", System.currentTimeMillis() - started)
            } catch (io: java.io.IOException) {
                ProviderTestResult(false, "网络不可达：${io.message ?: "连接失败"}", System.currentTimeMillis() - started)
            } catch (t: Throwable) {
                ProviderTestResult(false, "连通测试失败：${t.message ?: t.javaClass.simpleName}", System.currentTimeMillis() - started)
            }
            recordTestResult(providerId, result)
            result
        }
    }

    companion object {
        private const val KEY_PROVIDER_TEST_RESULTS = "provider_test_results"
    }
}
