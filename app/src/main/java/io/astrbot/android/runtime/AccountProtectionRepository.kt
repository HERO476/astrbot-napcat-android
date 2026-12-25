package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.core.AccountProtectionLimits
import io.astrbot.android.core.AccountProtectionMode
import io.astrbot.android.core.AccountProtectionPolicy
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

internal data class AccountProtectionConfig(
    val mode: AccountProtectionMode = AccountProtectionMode.CONSERVATIVE,
    val limits: AccountProtectionLimits = AccountProtectionLimits.conservative(),
)

internal data class AccountProtectionStateSummary(
    val sentToday: Int = 0,
    val todayLimit: Int = 0,
    val sentMinute: Int = 0,
    val minuteLimit: Int = 0,
    val sentHour: Int = 0,
    val hourLimit: Int = 0,
    val newAccountDay: Int = 1,
    val newAccountFactor: Double = 1.0,
    val updatedAtMillis: Long = 0L,
)

internal data class AccountGuardState(
    val abnormal: Boolean = false,
    val reason: String = "",
    val cooldownUntilMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
)

/**
 * Shared account-protection settings/state files consumed by astrbot_plugin_account_protection.
 * Settings are written by the App; stats are written by the plugin; the guard file is written by
 * the App when NapCat reports LOGGED_OUT/login failure. Every write is atomic and never logs keys.
 */
internal class AccountProtectionRepository internal constructor(private val filesDir: File) {
    constructor(context: Context) : this(context.filesDir)

    private val lock = Any()
    private val settingsFile = File(filesDir, "persistent/manager/account-protection.json")
    private val stateFile = File(filesDir, "persistent/manager/account-protection-state.json")
    private val guardFile = File(filesDir, "persistent/manager/account-guard.json")

    fun loadConfig(): AccountProtectionConfig = synchronized(lock) {
        val root = readJson(settingsFile)
        val mode = AccountProtectionMode.fromStorage(root.optString("mode"))
        val rawLimits = root.optJSONObject("limits")
        val custom = limitsFromJson(rawLimits)
        AccountProtectionConfig(mode, AccountProtectionLimits.forMode(mode, custom))
    }

    fun saveConfig(mode: AccountProtectionMode, limits: AccountProtectionLimits) {
        synchronized(lock) {
            val normalized = AccountProtectionLimits.normalize(
                if (mode == AccountProtectionMode.CUSTOM) limits else AccountProtectionLimits.forMode(mode, limits),
            )
            val document = JSONObject()
                .put("schema", 1)
                .put("mode", mode.storage)
                .put("limits", limitsToJson(normalized))
                .put("updatedAt", System.currentTimeMillis())
            writeJson(settingsFile, document)
        }
    }

    fun loadState(nowSeconds: Long = System.currentTimeMillis() / 1000L): AccountProtectionStateSummary {
        val config = loadConfig()
        val root = synchronized(lock) { readJson(stateFile) }
        if (root.length() == 0) {
            return AccountProtectionStateSummary(
                todayLimit = config.limits.dayLimit,
                minuteLimit = config.limits.minuteLimit,
                hourLimit = config.limits.hourLimit,
            )
        }
        val today = LocalDate.now().toString()
        val sameDay = root.optString("day_key") == today
        val firstUsed = root.optLong("first_used_at", 0L)
        val factor = root.optDouble("new_account_factor", 1.0).takeIf { !it.isNaN() } ?: 1.0
        val day = root.optInt("new_account_day", AccountProtectionPolicy.newAccountDay(firstUsed, nowSeconds))
        return AccountProtectionStateSummary(
            sentToday = if (sameDay) root.optInt("sent_today", 0) else 0,
            todayLimit = root.optInt("today_limit", config.limits.dayLimit),
            sentMinute = if (sameDay) root.optInt("sent_minute", 0) else 0,
            minuteLimit = root.optInt("minute_limit", config.limits.minuteLimit),
            sentHour = if (sameDay) root.optInt("sent_hour", 0) else 0,
            hourLimit = root.optInt("hour_limit", config.limits.hourLimit),
            newAccountDay = day.coerceAtLeast(1),
            newAccountFactor = factor,
            updatedAtMillis = root.optLong("updated_at", 0L) * 1000L,
        )
    }

    fun loadGuard(): AccountGuardState = synchronized(lock) {
        val root = readJson(guardFile)
        AccountGuardState(
            abnormal = root.optString("status").equals("abnormal", ignoreCase = true),
            reason = root.optString("reason").trim(),
            cooldownUntilMillis = root.optLong("cooldown_until_ms", 0L),
            updatedAtMillis = root.optLong("updated_at", 0L),
        )
    }

    fun reportAbnormal(reason: String, cooldownSeconds: Int = AccountProtectionLimits.DEFAULT_ABNORMAL_COOLDOWN_SECONDS) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val existing = readJson(guardFile)
            val until = maxOf(existing.optLong("cooldown_until_ms", 0L), now + cooldownSeconds.coerceAtLeast(0) * 1000L)
            val document = JSONObject()
                .put("schema", 1)
                .put("status", "abnormal")
                .put("reason", reason.take(80))
                .put("cooldown_until_ms", until)
                .put("updated_at", now)
            writeJson(guardFile, document)
        }
    }

    fun reportOk() {
        synchronized(lock) {
            val existing = readJson(guardFile)
            if (existing.optString("status").equals("ok", ignoreCase = true)) return
            if (existing.length() == 0) return
            val document = JSONObject()
                .put("schema", 1)
                .put("status", "ok")
                .put("reason", "")
                .put("cooldown_until_ms", 0L)
                .put("updated_at", System.currentTimeMillis())
            writeJson(guardFile, document)
        }
    }

    fun isAutoReconnectPaused(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val guard = loadGuard()
        if (!guard.abnormal) return false
        return guard.cooldownUntilMillis <= 0L || nowMillis < guard.cooldownUntilMillis
    }

    fun remainingCooldownSeconds(nowMillis: Long = System.currentTimeMillis()): Long {
        val guard = loadGuard()
        if (!guard.abnormal) return 0L
        if (guard.cooldownUntilMillis <= 0L) return Long.MAX_VALUE
        return ((guard.cooldownUntilMillis - nowMillis) / 1000L).coerceAtLeast(0L)
    }

    fun summaryText(): String {
        val config = loadConfig()
        val state = loadState()
        val guard = loadGuard()
        return buildString {
            append("${config.mode.label}档")
            append(" · 今日 ${state.sentToday}/${state.todayLimit}")
            if (guard.abnormal) append(" · 账号异常冷却中")
        }
    }

    private fun limitsToJson(limits: AccountProtectionLimits): JSONObject = JSONObject()
        .put("send_delay_min_seconds", limits.sendDelayMinSeconds)
        .put("send_delay_max_seconds", limits.sendDelayMaxSeconds)
        .put("session_min_interval_seconds", limits.sessionMinIntervalSeconds)
        .put("minute_limit", limits.minuteLimit)
        .put("hour_limit", limits.hourLimit)
        .put("day_limit", limits.dayLimit)
        .put("group_hour_limit", limits.groupHourLimit)
        .put("group_day_limit", limits.groupDayLimit)
        .put("private_recent_days", limits.privateRecentDays)
        .put("stranger_cooldown_seconds", limits.strangerCooldownSeconds)
        .put("max_reply_chars", limits.maxReplyChars)
        .put("quiet_start_hour", limits.quietStartHour)
        .put("quiet_end_hour", limits.quietEndHour)
        .put("new_account_mode", limits.newAccountMode)
        .put("block_links", limits.blockLinks)
        .put("block_qr", limits.blockQr)
        .put("block_phone", limits.blockPhone)
        .put("block_duplicate", limits.blockDuplicate)
        .put("block_media", limits.blockMedia)
        .put("no_reply_window_seconds", limits.noReplyWindowSeconds)
        .put("proactive_stop_after", limits.proactiveStopAfter)
        .put("proactive_pause_seconds", limits.proactivePauseSeconds)
        .put("abnormal_cooldown_seconds", limits.abnormalCooldownSeconds)

    private fun limitsFromJson(raw: JSONObject?): AccountProtectionLimits {
        if (raw == null) return AccountProtectionLimits.conservative()
        val defaults = AccountProtectionLimits.conservative()
        fun int(key: String, fallback: Int): Int = if (raw.has(key)) raw.optInt(key, fallback) else fallback
        fun bool(key: String, fallback: Boolean): Boolean = if (raw.has(key)) raw.optBoolean(key, fallback) else fallback
        return AccountProtectionLimits.normalize(
            AccountProtectionLimits(
                sendDelayMinSeconds = int("send_delay_min_seconds", defaults.sendDelayMinSeconds),
                sendDelayMaxSeconds = int("send_delay_max_seconds", defaults.sendDelayMaxSeconds),
                sessionMinIntervalSeconds = int("session_min_interval_seconds", defaults.sessionMinIntervalSeconds),
                minuteLimit = int("minute_limit", defaults.minuteLimit),
                hourLimit = int("hour_limit", defaults.hourLimit),
                dayLimit = int("day_limit", defaults.dayLimit),
                groupHourLimit = int("group_hour_limit", defaults.groupHourLimit),
                groupDayLimit = int("group_day_limit", defaults.groupDayLimit),
                privateRecentDays = int("private_recent_days", defaults.privateRecentDays),
                strangerCooldownSeconds = int("stranger_cooldown_seconds", defaults.strangerCooldownSeconds),
                maxReplyChars = int("max_reply_chars", defaults.maxReplyChars),
                quietStartHour = int("quiet_start_hour", defaults.quietStartHour),
                quietEndHour = int("quiet_end_hour", defaults.quietEndHour),
                newAccountMode = bool("new_account_mode", defaults.newAccountMode),
                blockLinks = bool("block_links", defaults.blockLinks),
                blockQr = bool("block_qr", defaults.blockQr),
                blockPhone = bool("block_phone", defaults.blockPhone),
                blockDuplicate = bool("block_duplicate", defaults.blockDuplicate),
                blockMedia = bool("block_media", defaults.blockMedia),
                noReplyWindowSeconds = int("no_reply_window_seconds", defaults.noReplyWindowSeconds),
                proactiveStopAfter = int("proactive_stop_after", defaults.proactiveStopAfter),
                proactivePauseSeconds = int("proactive_pause_seconds", defaults.proactivePauseSeconds),
                abnormalCooldownSeconds = int("abnormal_cooldown_seconds", defaults.abnormalCooldownSeconds),
            ),
        )
    }

    private fun readJson(file: File): JSONObject {
        if (!file.isFile || file.length() > 2 * 1024 * 1024) return JSONObject()
        return runCatching { JSONObject(file.readText().removePrefix("\uFEFF")) }.getOrElse { JSONObject() }
    }

    private fun writeJson(file: File, document: JSONObject) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(document.toString())
        runCatching { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            .onFailure {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
    }
}
