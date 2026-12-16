package io.github.hero476.astrbot.core.config

import io.github.hero476.astrbot.core.storage.AtomicFiles
import org.json.JSONObject
import java.io.File

data class AppConfig(
    val schemaVersion: Int = 1,
    val logLevel: String = "info",
    val lastKnownState: String = "STOPPED",
    val lastRunAtMillis: Long = 0L,
) {
    fun toJson(): String = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("logLevel", logLevel)
        .put("lastKnownState", lastKnownState)
        .put("lastRunAtMillis", lastRunAtMillis)
        .toString(2)

    companion object {
        fun fromJson(raw: String): AppConfig {
            val json = JSONObject(raw)
            return AppConfig(
                schemaVersion = json.optInt("schemaVersion", 1),
                logLevel = json.optString("logLevel", "info"),
                lastKnownState = json.optString("lastKnownState", "STOPPED"),
                lastRunAtMillis = json.optLong("lastRunAtMillis", 0L),
            )
        }
    }
}

class ConfigStore(private val directory: File) {
    private val file = File(directory, "config.json")
    private val backup = File(directory, "config.json.bak")

    fun load(): AppConfig {
        val candidates = listOf(file, backup)
        for (candidate in candidates) {
            val raw = AtomicFiles.readText(candidate) ?: continue
            val parsed = runCatching { AppConfig.fromJson(raw) }.getOrNull()
            if (parsed != null) return parsed
            quarantine(candidate, raw)
        }
        return AppConfig()
    }

    fun save(config: AppConfig) {
        directory.mkdirs()
        val raw = config.toJson()
        AtomicFiles.writeText(file, raw)
        AtomicFiles.writeText(backup, raw)
    }

    private fun quarantine(source: File, raw: String) {
        runCatching {
            AtomicFiles.writeText(File(directory, "${source.name}.corrupt-${System.currentTimeMillis()}"), raw)
        }
        source.delete()
    }
}
