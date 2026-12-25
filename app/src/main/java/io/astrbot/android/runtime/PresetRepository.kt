package io.astrbot.android.runtime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * First-run presets for AstrBot: provider entries (OpenCode / CommandCode), the eight Chinese
 * personas, and auto-approve for friend requests. Everything is additive and every step fails on
 * its own; nothing here may abort startup.
 *
 * Deletion is remembered: once a preset id is confirmed in the written config it stays in the
 * marker ledger, so a source or model the user removed is not brought back. Personas are seeded by
 * the bundled plugin only (it keeps its own handled ledger) — this class never writes SQLite.
 */
data class PresetReport(
    val providers: String = "skipped",
    val plugins: String = "skipped",
    val templates: String = "skipped",
    val friendDefaults: String = "skipped",
    val security: String = "skipped",
    val detail: String? = null,
) {
    val summary: String get() = "providers=$providers plugins=$plugins templates=$templates friend=$friendDefaults security=$security"
}

/** One bundled plugin: guest directory, asset directory and the files copied on install. */
private data class BundledPlugin(val name: String, val assets: String, val files: List<String>)

class PresetRepository(private val context: Context) {
    private val runtime = BootstrapRuntime(context)
    val directory = File(context.filesDir, "manager/extensions/presets")
    private val data = File(context.filesDir, "persistent/astrbot/data")
    private val config = File(data, "cmd_config.json")
    private val marker = File(runtime.rootfs, "var/lib/astrbot-manager/presets.json")
    private val markerBackup = File(marker.path + ".bak")
    private val pluginManifest = File(data, "plugins/.astrbot-manager-presets.json")
    private val coreConfig = File(runtime.rootfs, "opt/astrbot/astrbot/core/config/default.py")
    private val personaFiles = listOf("main.py", "metadata.yaml", "personas.json")
    private val supportFiles = listOf("provider-presets.json", "config-template-snippet.json",
        "patch_provider_templates.py", "verify_provider_templates.py")
    private val plugins = listOf(
        BundledPlugin("astrbot_plugin_preset_personas", "runtime/presets/personas/plugin", personaFiles),
        BundledPlugin("astrbot_plugin_auto_friend_request",
            "runtime/presets/plugins/astrbot_plugin_auto_friend_request",
            listOf("main.py", "metadata.yaml", "_conf_schema.json")),
        BundledPlugin("astrbot_plugin_group_participation",
            "runtime/presets/plugins/astrbot_plugin_group_participation",
            listOf("main.py", "metadata.yaml")),
        BundledPlugin("astrbot_plugin_ai_safety_guard",
            "runtime/presets/plugins/astrbot_plugin_ai_safety_guard",
            listOf("main.py", "metadata.yaml")),
        BundledPlugin("astrbot_plugin_chat_style",
            "runtime/presets/plugins/astrbot_plugin_chat_style",
            listOf("main.py", "metadata.yaml")),
        BundledPlugin("astrbot_plugin_vision_guard",
            "runtime/presets/plugins/astrbot_plugin_vision_guard",
            listOf("main.py", "metadata.yaml")),
        BundledPlugin("astrbot_plugin_video_vision",
            "runtime/presets/plugins/astrbot_plugin_video_vision",
            listOf("main.py", "metadata.yaml")),
        BundledPlugin("astrbot_plugin_account_protection",
            "runtime/presets/plugins/astrbot_plugin_account_protection",
            listOf("main.py", "metadata.yaml")),
    )

    /** Reason of the last template verification failure, for logs and the marker file. */
    @Volatile private var lastDetail: String? = null

    /** Set when the ledger cannot be read and no backup exists: only append, never judge deletions. */
    @Volatile private var ledgerUnusable = false

    fun prepareAssets() {
        directory.mkdirs()
        val session = OpenCodeSessionStore.get(context)
        for (name in supportFiles) {
            val bytes = when (name) {
                "provider-presets.json" -> JSONObject(asset(name))
                    .also { ensureOpenCodeSessions(it, session) }
                    .toString(2).plus("\n").toByteArray(Charsets.UTF_8)
                "config-template-snippet.json" -> JSONObject(asset(name))
                    .also { ensureOpenCodeTemplateSessions(it, session) }
                    .toString(2).plus("\n").toByteArray(Charsets.UTF_8)
                else -> context.assets.open("runtime/presets/$name").use { it.readBytes() }
            }
            val target = File(directory, name)
            if (!target.isFile || !target.readBytes().contentEquals(bytes)) target.writeBytes(bytes)
        }
    }

    /**
     * Idempotent; safe to call on every service start and bounded by the caller's timeout.
     * [astrBotRunning] defers the two config writes because AstrBot rewrites those files from its
     * own in-memory copy while it runs.
     */
    suspend fun apply(astrBotRunning: Boolean): PresetReport = withContext(Dispatchers.IO) {
        if (!File(runtime.rootfs, "opt/astrbot/main.py").isFile) return@withContext PresetReport(templates = "runtime-missing")
        lastDetail = null
        val previous = loadMarker()
        val state = JSONObject(previous.toString())
        runCatching { prepareAssets() }.onFailure { lastDetail = "assets: ${it.message.orEmpty().take(60)}" }
        val providers = if (astrBotRunning) "deferred:astrbot-running" else
            runCatching { mergeProviders(state) }.getOrElse { failure(it) }
        val pluginsState = runCatching { installPlugins() }.getOrElse { failure(it) }
        val friendDefaults = if (astrBotRunning) "deferred:astrbot-running" else
            runCatching { ensureFriendDefaults() }.getOrElse { failure(it) }
        val security = if (astrBotRunning) "deferred:astrbot-running" else runCatching {
            AiSecurityRepository(context).applyStartupPolicy()
            "applied"
        }.getOrElse { failure(it) }
        var templates = runCatching { patchTemplates(previous, state) }.getOrElse { failure(it) }
        if (templates == "applied" && previous.optString("templates") in setOf("applied", "applied-unverified")) {
            templates = "reapplied"
        }
        if (templates == "applied" || templates == "reapplied") state.put("patchAttempts", 0)
        val report = PresetReport(providers = providers, plugins = pluginsState, templates = templates,
            friendDefaults = friendDefaults, security = security, detail = lastDetail)
        state.put("schemaVersion", 2)
            .put("providers", providers)
            .put("plugins", pluginsState)
            .put("templates", templates)
            .put("friendDefaults", friendDefaults)
            .put("security", security)
            .put("summary", report.summary)
        lastDetail?.let { state.put("detail", it) } ?: state.remove("detail")
        saveMarker(state)
        val changed = report.summary != previous.optString("summary")
        val bad = providers.startsWith("failed") || pluginsState.startsWith("failed") ||
            friendDefaults.startsWith("failed") || security.startsWith("failed") ||
            templates.startsWith("failed") || templates == "rolled-back"
        if (changed || bad) {
            RuntimeStore.log(context, LogCategory.ASTRBOT).append("[presets] ${report.summary}${lastDetail?.let { " ($it)" } ?: ""}")
        }
        report
    }

    private fun failure(error: Throwable): String =
        "failed:" + (error.message ?: error.javaClass.simpleName).take(80)

    /**
     * Appends only ids that were never written before. An id that is gone from the config but is
     * present in the ledger was deleted by the user, so it is skipped — unless the ledger itself is
     * unreadable, in which case nothing is treated as a deletion.
     */
    private fun mergeProviders(state: JSONObject): String {
        if (!config.isFile) return "waiting-for-astrbot"
        val presets = runCatching { JSONObject(asset("provider-presets.json")) }.getOrElse { return "presets-invalid" }
        val document = runCatching { JSONObject(config.readText()) }.getOrElse { return "config-invalid" }
        val session = OpenCodeSessionStore.get(context)
        var added = 0
        var migrated = 0
        var removed = 0
        for ((key, ledger) in listOf("provider_sources" to "appliedSources", "provider" to "appliedProviders")) {
            val incoming = presets.optJSONArray(key) ?: continue
            val existing = document.optJSONArray(key) ?: JSONArray().also { document.put(key, it) }
            val present = (0 until existing.length())
                .mapNotNull { existing.optJSONObject(it)?.optString("id") }.toMutableSet()
            val seen = stringSet(state, ledger)
            for (index in 0 until incoming.length()) {
                val item = incoming.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                if (id in present) {
                    if (key == "provider_sources") {
                        val current = (0 until existing.length()).mapNotNull { existing.optJSONObject(it) }
                            .firstOrNull { it.optString("id") == id }
                        if (current != null && ensureOpenCodeSessionHeader(current, session)) migrated++
                    }
                    continue
                }
                if (id in seen && !ledgerUnusable) { removed++; continue }
                val copy = JSONObject(item.toString())
                if (key == "provider_sources") ensureOpenCodeSessionHeader(copy, session)
                existing.put(copy)
                added++
            }
        }
        if (added > 0 || migrated > 0) {
            val backup = File(data, "cmd_config.json.presets-backup")
            if (!backup.isFile) config.copyTo(backup)
            config.writeText(document.toString(2) + "\n")
        }
        // The ledger only records ids that really survived on disk; a failed readback leaves it alone.
        val readback = runCatching { JSONObject(config.readText()) }.getOrNull()
            ?: return if (added > 0 || migrated > 0) "write-unverified" else "config-unreadable"
        for ((ledger, ids) in readbackIds(readback, presets)) {
            val current = stringSet(state, ledger)
            current += ids
            state.put(ledger, JSONArray(current.sorted()))
        }
        if (added == 0) {
            return when {
                migrated > 0 && removed > 0 -> "migrated:$migrated,user-removed:$removed"
                migrated > 0 -> "migrated:$migrated"
                removed > 0 -> "already:user-removed:$removed"
                else -> "already"
            }
        }
        return if (migrated > 0) "added:$added,migrated:$migrated" else "added:$added"
    }

    /** Ids from the preset pack that are actually present in the given config document. */
    private fun readbackIds(document: JSONObject, presets: JSONObject): List<Pair<String, Set<String>>> =
        listOf("provider_sources" to "appliedSources", "provider" to "appliedProviders").map { (key, ledger) ->
            val wanted = (0 until (presets.optJSONArray(key)?.length() ?: 0))
                .mapNotNull { presets.optJSONArray(key)?.optJSONObject(it)?.optString("id") }.toSet()
            val present = (0 until (document.optJSONArray(key)?.length() ?: 0))
                .mapNotNull { document.optJSONArray(key)?.optJSONObject(it)?.optString("id") }.toSet()
            ledger to (present intersect wanted)
        }

    private fun stringSet(state: JSONObject, key: String): MutableSet<String> {
        val array = state.optJSONArray(key) ?: return mutableSetOf()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf { id -> id.isNotBlank() } }
            .toMutableSet()
    }

    /**
     * Copies bundled plugin files, but never overwrites a file the user edited. The installation
     * manifest stores the digest of what we wrote, so "unmodified by us" can be told apart.
     */
    private fun installPlugins(): String {
        if (!data.isDirectory) return "waiting-for-astrbot"
        val manifest = runCatching { JSONObject(pluginManifest.readText()) }.getOrElse { JSONObject() }
        var installed = 0
        var updated = 0
        var kept = 0
        for (plugin in plugins) {
            val target = File(data, "plugins/${plugin.name}")
            target.mkdirs()
            for (name in plugin.files) {
                val file = File(target, name)
                val bytes = context.assets.open("${plugin.assets}/$name").use { it.readBytes() }
                val key = "${plugin.name}/$name"
                val recorded = manifest.optString(key).takeIf { it.isNotBlank() }
                when {
                    !file.isFile -> { file.writeBytes(bytes); manifest.put(key, digest(bytes)); installed++ }
                    file.readBytes().contentEquals(bytes) -> manifest.put(key, digest(bytes))
                    recorded != null && digest(file.readBytes()) == recorded -> {
                        file.writeBytes(bytes); manifest.put(key, digest(bytes)); updated++
                    }
                    else -> {
                        // The user changed this file; keep it and leave a .new copy for reference.
                        val staged = File(target, "$name.new")
                        if (!staged.isFile) staged.writeBytes(bytes)
                        kept++
                    }
                }
            }
        }
        runCatching {
            pluginManifest.parentFile?.mkdirs()
            val staged = File(pluginManifest.path + ".new")
            staged.writeText(manifest.toString(2) + "\n")
            java.nio.file.Files.move(staged.toPath(), pluginManifest.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        if (kept > 0) {
            RuntimeStore.log(context, LogCategory.ASTRBOT).append("[presets] kept $kept user-edited plugin file(s); see .new next to them")
        }
        return when {
            installed > 0 -> "installed"
            updated > 0 -> "updated"
            kept > 0 -> "partial:kept-user:$kept"
            else -> "already"
        }
    }

    /**
     * Auto-approve defaults to on. The key is written only when it is absent or null, so an
     * explicit "false" from the user is never overridden.
     */
    private fun ensureFriendDefaults(): String {
        if (!data.isDirectory) return "waiting-for-astrbot"
        val document = runCatching { readFriendConfig() }.getOrElse { return "config-invalid" }
        if (document.has(FRIEND_KEY) && !document.isNull(FRIEND_KEY)) return "already"
        document.put(FRIEND_KEY, true)
        return if (writeFriendConfig(document)) "written" else "write-unverified"
    }

    /** UI toggle: reads the plugin config, defaulting to on. */
    fun autoApproveFriend(): Boolean =
        runCatching { readFriendConfig().optBoolean(FRIEND_KEY, true) }.getOrDefault(true)

    /** UI toggle: merges the value into the plugin config and confirms it on disk. */
    suspend fun setAutoApproveFriend(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val document = runCatching { readFriendConfig() }.getOrElse { return@withContext false }
        document.put(FRIEND_KEY, enabled)
        writeFriendConfig(document) && autoApproveFriend() == enabled
    }

    private fun readFriendConfig(): JSONObject {
        val file = File(data, "config/$FRIEND_CONFIG")
        return if (file.isFile) JSONObject(file.readText()) else JSONObject()
    }

    private fun writeFriendConfig(document: JSONObject): Boolean = runCatching {
        if (!data.isDirectory) return false
        val directory = File(data, "config").apply { mkdirs() }
        val file = File(directory, FRIEND_CONFIG)
        if (file.isFile) {
            val backup = File(directory, "$FRIEND_CONFIG.presets-backup")
            if (!backup.isFile) file.copyTo(backup)
        }
        file.writeText(document.toString(2) + "\n")
        true
    }.getOrDefault(false)

    /** Adds the brand entries to the dashboard dropdown; any doubt rolls the file back. */
    private suspend fun patchTemplates(previous: JSONObject, state: JSONObject): String {
        if (!coreConfig.isFile) return "core-missing"
        if (!File(directory, "patch_provider_templates.py").isFile) return "assets-missing"
        val patched = runCatching { coreConfig.readText().contains(PATCH_MARKER) }.getOrDefault(false)
        if (patched && previous.optString("templates") != "applied-unverified") return "already"
        // A rollback proved this runtime rejects the patch; do not spend the budget again on every
        // start. Two attempts are allowed, then it waits a day (an AstrBot upgrade changes the file
        // and clears the marker anyway).
        val attempts = previous.optInt("patchAttempts", 0)
        val lastAttempt = previous.optLong("patchAt", 0L)
        if (!patched && attempts >= 2 && System.currentTimeMillis() - lastAttempt < 24 * 60 * 60 * 1000) {
            return "deferred:recent-failure"
        }
        state.put("patchAttempts", attempts + 1).put("patchAt", System.currentTimeMillis())
        if (!patched) {
            val applied = runtime.execute("/usr/bin/python3", "$GUEST/patch_provider_templates.py",
                "--astrbot-root", "/opt/astrbot", timeoutSeconds = 60)
            if (applied.exitCode != 0) {
                lastDetail = applied.output.lineSequence().firstOrNull { it.startsWith("PRESET_RESULT ") }?.take(160)
                return "failed"
            }
        }
        // Verified (or re-verified after an earlier "applied-unverified") with the real runtime.
        val verify = runtime.execute("/opt/astrbot-venv/bin/python", "-I", "-B",
            "$GUEST/verify_provider_templates.py", timeoutSeconds = 90)
        if (verify.exitCode == 0) return "applied"
        // 3 means AstrBot cannot be imported here, so the edit stays (the patch script already
        // compiled the file). Anything else means the metadata is wrong and must be rolled back.
        if (verify.exitCode != 3) {
            lastDetail = verify.output.trim().take(160)
            runtime.execute("/usr/bin/python3", "$GUEST/patch_provider_templates.py",
                "--astrbot-root", "/opt/astrbot", "--restore", timeoutSeconds = 60)
            return "rolled-back"
        }
        return "applied-unverified"
    }

    /**
     * Reads the ledger and repairs it: a corrupt file is kept aside, the `.bak` copy is preferred,
     * and when neither can be parsed [ledgerUnusable] makes the merge append-only.
     */
    private fun loadMarker(): JSONObject {
        val current = runCatching { JSONObject(marker.readText()) }.getOrNull()
        if (current != null) {
            ledgerUnusable = false
            return current
        }
        if (marker.isFile) {
            runCatching {
                marker.copyTo(File(marker.path + ".corrupt-" + System.currentTimeMillis()), overwrite = true)
            }
            RuntimeStore.log(context, LogCategory.ASTRBOT).append("[presets] ledger unreadable, kept a .corrupt copy")
        }
        val backup = runCatching { JSONObject(markerBackup.readText()) }.getOrNull()
        if (backup != null) {
            ledgerUnusable = false
            RuntimeStore.log(context, LogCategory.ASTRBOT).append("[presets] ledger restored from .bak")
            return backup
        }
        ledgerUnusable = true
        return JSONObject()
    }

    private fun saveMarker(state: JSONObject) {
        runCatching {
            marker.parentFile?.mkdirs()
            state.put("updatedAt", java.time.Instant.now().toString())
            if (marker.isFile) marker.copyTo(markerBackup, overwrite = true)
            val staged = File(marker.path + ".new")
            staged.writeText(state.toString(2) + "\n")
            java.nio.file.Files.move(staged.toPath(), marker.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun asset(name: String): String =
        context.assets.open("runtime/presets/$name").bufferedReader().use { it.readText() }

    companion object {
        internal const val GUEST = "/manager/extensions/presets"
        private const val PATCH_MARKER = "# astrbot-presets:opencode-commandcode"
        private const val FRIEND_CONFIG = "astrbot_plugin_auto_friend_request_config.json"
        private const val FRIEND_KEY = "auto_approve_friend"
    }
}
