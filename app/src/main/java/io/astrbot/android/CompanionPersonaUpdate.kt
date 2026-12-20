package io.astrbot.android

import io.astrbot.android.core.CompanionVersion
import io.astrbot.android.core.CompanionReleaseCandidate
import io.astrbot.android.core.CompanionReleasePager
import io.astrbot.android.core.CompanionReleaseSelector
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.astrbot.android.runtime.DurableFiles
import io.astrbot.android.runtime.RuntimeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class CompanionPersona(
    val id: String,
    val prompt: String,
    val beginDialogs: List<String>,
    val inDb: Boolean,
    val preset: Boolean,
    val sortOrder: Int,
    val title: String = "",
    val summary: String = "",
    val category: String = "",
    val groupId: String = "legacy",
    val groupName: String = "经典日常",
    val groupOrder: Int = 10,
    val tags: List<String> = emptyList(),
) {
    val displayName: String get() = title.ifBlank { id }
    val summaryOrFallback: String get() = summary.ifBlank {
        prompt.lineSequence().firstOrNull()?.take(90).orEmpty().ifBlank { "（空提示词）" }
    }
}

internal data class PersonaGroup(val id: String, val name: String, val order: Int)
internal val LegacyPersonaGroup = PersonaGroup("legacy", "经典日常", 10)

data class CompanionPersonaSnapshot(
    val presets: List<CompanionPersona> = emptyList(),
    val custom: List<CompanionPersona> = emptyList(),
    val defaultId: String? = null,
    val dbReady: Boolean = false,
    val error: String? = null,
)

class CompanionPersonaRepository(private val context: Context) {
    private val dataDir = File(context.filesDir, "persistent/astrbot/data")
    private val dbFile = File(dataDir, "data_v4.db")
    private val configFile = File(dataDir, "cmd_config.json")
    private val stateFile = File(dataDir, "persona_preset_state.json")
    private val presetJson by lazy {
        JSONObject(context.assets.open("runtime/presets/personas/plugin/personas.json").bufferedReader().use { it.readText() })
    }
    private val presetItems: List<JSONObject>
        get() = (0 until (presetJson.optJSONArray("personas")?.length() ?: 0))
            .mapNotNull { presetJson.optJSONArray("personas")?.optJSONObject(it) }
    private val presetIds: Set<String> get() = presetItems.mapNotNull { it.optString("persona_id").takeIf { id -> id.isNotBlank() } }.toSet()
    private val presetGroups: List<PersonaGroup> by lazy {
        val arr = presetJson.optJSONArray("ui_groups") ?: JSONArray()
        (0 until arr.length()).mapNotNull { index ->
            val o = arr.optJSONObject(index) ?: return@mapNotNull null
            PersonaGroup(o.optString("id"), o.optString("name"), o.optInt("order", 100))
        }.sortedBy { it.order }
    }
    private val personaGroupMap: Map<String, PersonaGroup> by lazy {
        val result = mutableMapOf<String, PersonaGroup>()
        val arr = presetJson.optJSONArray("ui_groups") ?: JSONArray()
        presetGroups.forEach { group ->
            val def = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.firstOrNull { it.optString("id") == group.id }
            val ids = def?.optJSONArray("personas") ?: JSONArray()
            (0 until ids.length()).forEach { index -> ids.optString(index).takeIf { it.isNotBlank() }?.let { result[it] = group } }
        }
        result
    }

    private fun personaTags(o: JSONObject): List<String> {
        val arr = o.optJSONArray("tags") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { tag -> tag.isNotBlank() } }
    }

    fun load(): CompanionPersonaSnapshot {
        val presetDefs = presetItems
        val db = openReadOnlyOrNull()
        val rows = mutableMapOf<String, CompanionPersona>()
        var dbReady = false
        try {
            if (db != null && hasPersonaTable(db)) {
                dbReady = true
                val columns = columns(db)
                val order = if ("sort_order" in columns) "sort_order, persona_id" else "persona_id"
                db.rawQuery("SELECT * FROM personas ORDER BY $order", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.stringOrNull("persona_id") ?: continue
                        val prompt = c.stringOrNull("system_prompt").orEmpty()
                        val dialogs = parseDialogs(c.stringOrNull("begin_dialogs"))
                        val sort = if ("sort_order" in columns) c.getInt(c.getColumnIndexOrThrow("sort_order")) else 0
                        rows[id] = CompanionPersona(id, prompt, dialogs, inDb = true, preset = id in presetIds, sortOrder = sort)
                    }
                }
            }
        } finally {
            runCatching { db?.close() }
        }
        val presets = presetDefs.map { o ->
            val id = o.optString("persona_id")
            val row = rows[id]
            val group = personaGroupMap[id] ?: LegacyPersonaGroup
            val meta = CompanionPersona(
                id = id,
                prompt = o.optString("system_prompt"),
                beginDialogs = parseDialogs(o.optJSONArray("begin_dialogs")),
                inDb = row != null,
                preset = true,
                sortOrder = o.optInt("sort_order", 0),
                title = o.optString("name").ifBlank { id },
                summary = o.optString("summary"),
                category = o.optString("category"),
                groupId = group.id,
                groupName = group.name,
                groupOrder = group.order,
                tags = personaTags(o),
            )
            // Overlay file-side metadata/category; keep the user's DB prompt/dialogs untouched.
            row?.copy(preset = true, sortOrder = o.optInt("sort_order", row.sortOrder),
                title = meta.title, summary = meta.summary, category = meta.category,
                groupId = meta.groupId, groupName = meta.groupName, groupOrder = meta.groupOrder, tags = meta.tags)
                ?: meta
        }.sortedBy { it.sortOrder }
        val custom = rows.values.filter { it.id !in presetIds }.sortedBy { it.sortOrder }
        return CompanionPersonaSnapshot(
            presets = presets,
            custom = custom,
            defaultId = readDefaultId(),
            dbReady = dbReady,
            error = if (!dbFile.isFile) "尚未生成人格数据库：请先一键准备并启动一次 AstrBot" else if (!dbReady) "数据库中尚无 personas 表" else null,
        )
    }

    private fun openReadOnlyOrNull(): SQLiteDatabase? = runCatching {
        if (!dbFile.isFile) return null
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }.getOrNull()

    private fun openWritable(): SQLiteDatabase {
        check(dbFile.isFile) { "尚未生成人格数据库：请先一键准备并启动一次 AstrBot" }
        return SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }

    private fun hasPersonaTable(db: SQLiteDatabase): Boolean {
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='personas'", null).use { c ->
            return c.moveToFirst()
        }
    }

    private fun columns(db: SQLiteDatabase): Set<String> {
        val result = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(personas)", null).use { c ->
            while (c.moveToNext()) result += c.getString(c.getColumnIndexOrThrow("name"))
        }
        return result
    }

    private fun android.database.Cursor.stringOrNull(name: String): String? {
        val index = getColumnIndex(name)
        if (index < 0 || isNull(index)) return null
        return getString(index)
    }

    private fun parseDialogs(raw: String?): List<String> {
        if (raw.isNullOrBlank() || raw == "null") return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { value -> value.isNotBlank() } }
        }.getOrDefault(if (raw == "[]") emptyList() else listOf(raw))
    }

    private fun parseDialogs(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { value -> value.isNotBlank() } }
    }

    private fun readDefaultId(): String? = runCatching {
        if (!configFile.isFile) return null
        val doc = JSONObject(configFile.readText().removePrefix("\uFEFF"))
        val runner = doc.optJSONObject("agent_runner") ?: return null
        val cfg = runner.optJSONObject("config") ?: return null
        val holder = if (runner.optString("runner_type") == "local") cfg.optJSONObject("persona") else cfg
        holder?.optString("persona_id")?.takeIf { it.isNotBlank() && it != "default" }
    }.getOrNull()

    private fun markHandled(id: String) {
        runCatching {
            val state = runCatching { DurableFiles.read(stateFile) }.getOrNull() ?: JSONObject()
            val handled = state.optJSONArray("handled") ?: JSONArray()
            val set = (0 until handled.length()).mapNotNull { handled.optString(it).takeIf { v -> v.isNotBlank() } }.toMutableSet()
            set += id
            state.put("handled", JSONArray(set.sorted()))
            if (!state.has("default_applied")) state.put("default_applied", false)
            DurableFiles.write(stateFile, state)
        }
    }

    private fun markDefaultApplied() {
        runCatching {
            val state = runCatching { DurableFiles.read(stateFile) }.getOrNull() ?: JSONObject()
            state.put("default_applied", true)
            if (!state.has("handled")) state.put("handled", JSONArray())
            DurableFiles.write(stateFile, state)
        }
    }

    suspend fun savePersona(id: String, prompt: String, dialogs: List<String>): Result<Unit> {
        if (prompt.isBlank()) return Result.failure(IllegalArgumentException("人格提示词不能为空"))
        return runCatching {
            CompanionRuntimeControl.withAstrBotStopped(context) {
                withContext(Dispatchers.IO) {
                    openWritable().use { db ->
                        val columns = columns(db)
                        val values = android.content.ContentValues()
                        values.put("system_prompt", prompt)
                        values.put("begin_dialogs", JSONArray(dialogs).toString())
                        if ("updated_at" in columns) values.put("updated_at", nowStamp())
                        val rows = db.update("personas", values, "persona_id = ?", arrayOf(id))
                        check(rows == 1) { "未找到人格「$id」" }
                        db.rawQuery("SELECT system_prompt FROM personas WHERE persona_id = ?", arrayOf(id)).use { c ->
                            check(c.moveToFirst() && c.getString(0) == prompt) { "人格写入读回校验失败" }
                        }
                    }
                }
            }
        }
    }

    suspend fun deletePersona(id: String): Result<Unit> {
        if (id == "default") return Result.failure(IllegalArgumentException("系统默认人格不可删除"))
        if (readDefaultId() == id) return Result.failure(IllegalStateException("请先把默认人格切换到其他人格再删除"))
        return runCatching {
            CompanionRuntimeControl.withAstrBotStopped(context) {
                withContext(Dispatchers.IO) {
                    openWritable().use { db ->
                        val deleted = db.delete("personas", "persona_id = ?", arrayOf(id))
                        check(deleted > 0) { "未找到人格「$id」" }
                    }
                    markHandled(id)
                }
            }
        }
    }

    suspend fun restoreDefault(id: String): Result<Unit> {
        val preset = presetItems.firstOrNull { it.optString("persona_id") == id }
            ?: return Result.failure(IllegalArgumentException("不是可恢复的预置人格"))
        return runCatching {
            CompanionRuntimeControl.withAstrBotStopped(context) {
                withContext(Dispatchers.IO) {
                    openWritable().use { db ->
                        val columns = columns(db)
                        val now = nowStamp()
                        val values = android.content.ContentValues()
                        values.put("persona_id", id)
                        values.put("system_prompt", preset.optString("system_prompt"))
                        values.put("begin_dialogs", JSONArray(preset.optJSONArray("begin_dialogs") ?: JSONArray()).toString())
                        putJsonColumn(values, "tools", preset, columns)
                        putJsonColumn(values, "skills", preset, columns)
                        putNullableString(values, "custom_error_message", preset.optString("custom_error_message").takeIf { it.isNotBlank() && it != "null" }, columns)
                        putNullableString(values, "folder_id", preset.optString("folder_id").takeIf { it.isNotBlank() && it != "null" }, columns)
                        if ("sort_order" in columns) values.put("sort_order", preset.optInt("sort_order", 0))
                        if ("updated_at" in columns) values.put("updated_at", now)
                        val exists = db.rawQuery("SELECT 1 FROM personas WHERE persona_id = ?", arrayOf(id)).use { it.moveToFirst() }
                        if (exists) {
                            db.update("personas", values, "persona_id = ?", arrayOf(id))
                        } else {
                            if ("created_at" in columns) values.put("created_at", now)
                            db.insertOrThrow("personas", null, values)
                        }
                        db.rawQuery("SELECT system_prompt FROM personas WHERE persona_id = ?", arrayOf(id)).use { c ->
                            check(c.moveToFirst() && c.getString(0) == preset.optString("system_prompt")) { "人格恢复读回校验失败" }
                        }
                    }
                }
            }
        }
    }

    suspend fun setDefault(id: String): Result<Unit> = runCatching {
        CompanionRuntimeControl.withAstrBotStopped(context) {
            withContext(Dispatchers.IO) {
                check(configFile.isFile) { "尚未生成 AstrBot 配置：请先一键准备并启动一次 AstrBot" }
                val doc = JSONObject(configFile.readText().removePrefix("\uFEFF"))
                val runner = doc.optJSONObject("agent_runner") ?: JSONObject().also { doc.put("agent_runner", it) }
                val cfg = runner.optJSONObject("config") ?: JSONObject().also { runner.put("config", it) }
                if (runner.optString("runner_type") == "local") {
                    val persona = cfg.optJSONObject("persona") ?: JSONObject().also { cfg.put("persona", it) }
                    persona.put("persona_id", id)
                } else {
                    cfg.put("persona_id", id)
                }
                DurableFiles.write(configFile, doc)
                val back = JSONObject(configFile.readText().removePrefix("\uFEFF"))
                val rr = back.optJSONObject("agent_runner")?.optJSONObject("config")
                val holder = if (back.optJSONObject("agent_runner")?.optString("runner_type") == "local") rr?.optJSONObject("persona") else rr
                check(holder?.optString("persona_id") == id) { "默认人格写入读回校验失败" }
                markDefaultApplied()
            }
        }
    }

    private fun putJsonColumn(values: android.content.ContentValues, name: String, preset: JSONObject, columns: Set<String>) {
        if (name !in columns) return
        val value = preset.opt(name)
        if (value == null || value == JSONObject.NULL) values.putNull(name) else values.put(name, value.toString())
    }

    private fun putNullableString(values: android.content.ContentValues, name: String, value: String?, columns: Set<String>) {
        if (name !in columns) return
        if (value == null) values.putNull(name) else values.put(name, value)
    }

    private fun nowStamp(): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }
}

data class CompanionUpdateResult(
    val state: String,
    val message: String,
    val hasUpdate: Boolean = false,
    val latestVersion: String? = null,
    val latestName: String? = null,
    val notes: String? = null,
    val releaseUrl: String = "",
    val downloadUrl: String = "",
    val downloadName: String = "",
    val downloadSize: Long = 0L,
    val expectedSha256: String = "",
    val checkedAtMillis: Long = 0L,
    val httpCode: Int? = null,
    val rateLimited: Boolean = false,
)

class CompanionUpdateRepository(private val context: Context) {
    val secrets = CompanionSecretStore(context)
    private val clientDelegate = lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    private val client by clientDelegate
    private val releasePage = "https://github.com/HERO476/astrbot-napcat-android/releases"
    private val releasesUrl = "https://api.github.com/repos/HERO476/astrbot-napcat-android/releases?per_page=100"

    /** Optional token: public repositories work anonymously; a token raises limits / reads private Releases. */
    fun token(): String? = secrets.get("github_token")
    fun tokenConfigured(): Boolean = token() != null
    fun saveToken(token: String): Result<Unit> = runCatching {
        val value = token.trim()
        check(value.isNotBlank()) { "Token 不能为空" }
        secrets.put("github_token", value)
    }
    fun clearToken() = secrets.remove("github_token")
    fun releasePageUrl(): String = releasePage
    /** Optional cleanup for callers that do not keep a process-lifetime repository instance. */
    fun close() {
        if (!clientDelegate.isInitialized()) return
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }

    suspend fun check(): CompanionUpdateResult = withContext(Dispatchers.IO) {
        val fetcher = CompanionReleaseFetcher(
            client = client,
            releasesUrl = releasesUrl,
            releasePage = releasePage,
            currentVersion = BuildConfig.VERSION_NAME,
            userAgent = "Companion/${BuildConfig.VERSION_NAME}",
        )
        try {
            val token = token()?.trim()?.takeIf { it.isNotBlank() }
            val first = fetcher.fetch(token)
            if (token != null && first.httpCode == 401) {
                // A stale token must not block public update checks; fall back to anonymous once.
                val anonymous = fetcher.fetch(null)
                anonymous.copy(
                    message = if (anonymous.state == "error") {
                        "GitHub Token 无效（HTTP 401），已尝试匿名检查但仍失败：${anonymous.message}"
                    } else {
                        "GitHub Token 无效（HTTP 401），已改为匿名检查：${anonymous.message}"
                    },
                )
            } else {
                first
            }
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (timeout: java.net.SocketTimeoutException) {
            errorResult("检查更新失败：请求超时（${timeout.message ?: "超过 20 秒"}），请检查网络后重试")
        } catch (io: IOException) {
            errorResult("检查更新失败：网络不可用或超时（${io.message ?: "网络不可用"}）")
        } catch (t: Throwable) {
            errorResult("检查更新失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun errorResult(message: String) = CompanionUpdateResult(
        state = "error",
        message = message,
        releaseUrl = releasePage,
        checkedAtMillis = System.currentTimeMillis(),
    )
}
