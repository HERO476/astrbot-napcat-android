package io.astrbot.android.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.astrbot.android.BuildConfig
import io.astrbot.android.CompanionSecretStore
import io.astrbot.android.CompanionUpdateRepository
import io.astrbot.android.CompanionUpdateResult
import io.astrbot.android.core.CompanionUpdateNormalizer
import io.astrbot.android.core.LegacyUpdateTokenMigration
import io.astrbot.android.core.UpdateCheckRunner
import io.astrbot.android.core.UpdateCheckSchedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

data class CompanionUpdateUiState(
    val autoCheckEnabled: Boolean = true,
    val checking: Boolean = false,
    val result: CompanionUpdateResult? = null,
    val lastAttemptAtMillis: Long = 0L,
    val lastCheckedAtMillis: Long = 0L,
    val hasUpdate: Boolean = false,
)

/**
 * Persists auto-check preference + last check result, throttles background checks to 24h,
 * and coordinates manual/automatic checks through one in-flight mutex. Never downloads or installs.
 */
object CompanionUpdateRuntime {
    private const val PREFS = "companion_update_checks"
    private const val KEY_AUTO = "auto_enabled"
    private const val KEY_ATTEMPT = "last_attempt_at"
    private const val KEY_CHECKED = "last_checked_at"
    private const val KEY_STATE = "result_state"
    private const val KEY_MESSAGE = "result_message"
    private const val KEY_HAS_UPDATE = "result_has_update"
    private const val KEY_LATEST_VERSION = "result_latest_version"
    private const val KEY_LATEST_NAME = "result_latest_name"
    private const val KEY_NOTES = "result_notes"
    private const val KEY_RELEASE_URL = "result_release_url"
    private const val KEY_DOWNLOAD_URL = "result_download_url"
    private const val KEY_DOWNLOAD_NAME = "result_download_name"
    private const val KEY_DOWNLOAD_SIZE = "result_download_size"
    private const val KEY_SHA256 = "result_expected_sha256"
    private const val KEY_HTTP_CODE = "result_http_code"
    private const val KEY_RATE_LIMITED = "result_rate_limited"
    private const val KEY_PATCH_BASE_VERSION = "result_patch_base_version"
    private const val KEY_PATCH_URL = "result_patch_url"
    private const val KEY_PATCH_ASSET_NAME = "result_patch_asset_name"
    private const val KEY_PATCH_SHA256 = "result_patch_sha256"
    private const val KEY_PATCH_SIZE = "result_patch_size"
    private const val KEY_PATCH_TARGET_SHA256 = "result_patch_target_sha256"
    private const val KEY_TOKEN_MIGRATION_DONE = "legacy_github_token_cleared"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val started = AtomicBoolean(false)
    private val _state = MutableStateFlow(CompanionUpdateUiState())
    val state: StateFlow<CompanionUpdateUiState> = _state
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var sharedRepository: CompanionUpdateRepository? = null

    /** Called from Application.onCreate; loads persisted state and starts a non-blocking due check. */
    fun initialize(context: Context) {
        val app = context.applicationContext
        // Remove the legacy update GitHub Token once on startup; failures never affect startup.
        runCatching { migrateLegacyUpdateToken(app) }
        synchronized(lock) {
            if (appContext == null) {
                appContext = app
                load(app)
            }
        }
        if (!started.compareAndSet(false, true)) return
        scope.launch { runCatching { checkIfDue(app, auto = true) } }
    }

    private fun migrateLegacyUpdateToken(app: Context) {
        val p = prefs(app)
        LegacyUpdateTokenMigration.runOnce(
            isDone = { p.getBoolean(KEY_TOKEN_MIGRATION_DONE, false) },
            markDone = { p.edit().putBoolean(KEY_TOKEN_MIGRATION_DONE, true).commit() },
            remove = { CompanionSecretStore(app).remove(LegacyUpdateTokenMigration.LEGACY_GITHUB_TOKEN_KEY) },
        )
    }

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        prefs(app).edit().putBoolean(KEY_AUTO, enabled).apply()
        _state.update { it.copy(autoCheckEnabled = enabled) }
        if (enabled) scope.launch { runCatching { checkIfDue(app, auto = true) } }
    }

    /** Manual checks always run, bypassing the 24h throttle, and never leave checking stuck on cancel. */
    suspend fun manualCheck(context: Context): CompanionUpdateResult = mutex.withLock {
        val app = context.applicationContext
        UpdateCheckRunner.run(
            onChecking = { checking -> _state.update { it.copy(checking = checking) } },
            perform = { performCheck(app) },
            commit = { result -> persistResult(app, result, System.currentTimeMillis()) },
        )
    }

    /** Background/day throttle; returns null when disabled or within 24 hours of the last attempt. */
    suspend fun checkIfDue(context: Context, auto: Boolean = true): CompanionUpdateResult? = mutex.withLock {
        val app = context.applicationContext
        if (appContext == null) synchronized(lock) { if (appContext == null) { appContext = app; load(app) } }
        val current = _state.value
        val now = System.currentTimeMillis()
        if (auto && !current.autoCheckEnabled) return@withLock null
        val needsShaRefresh = UpdateCheckSchedule.needsShaRefresh(
            current.hasUpdate,
            current.result?.expectedSha256.orEmpty(),
        )
        if (auto && !needsShaRefresh && !UpdateCheckSchedule.isDue(current.lastAttemptAtMillis, now, current.autoCheckEnabled)) {
            return@withLock null
        }
        UpdateCheckRunner.run(
            onChecking = { checking -> _state.update { it.copy(checking = checking) } },
            perform = { performCheck(app) },
            commit = { result -> persistResult(app, result, System.currentTimeMillis()) },
        )
    }

    fun releaseUrl(context: Context, preferred: String? = null): String =
        preferred?.takeIf { it.isNotBlank() } ?: _state.value.result?.releaseUrl?.takeIf { it.isNotBlank() }
        ?: repository(context.applicationContext).releasePageUrl()

    fun openReleasePage(context: Context, preferred: String? = null): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(releaseUrl(context, preferred))).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.applicationContext.startActivity(intent)
    }.isSuccess

    internal fun repository(context: Context): CompanionUpdateRepository {
        val app = context.applicationContext
        return sharedRepository ?: synchronized(lock) {
            sharedRepository ?: CompanionUpdateRepository(app).also { sharedRepository = it }
        }
    }

    private suspend fun performCheck(app: Context): CompanionUpdateResult {
        return try {
            repository(app).check()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            CompanionUpdateResult(
                state = "error",
                message = "检查更新失败：${t.message ?: t.javaClass.simpleName}",
                releaseUrl = repository(app).releasePageUrl(),
                checkedAtMillis = System.currentTimeMillis(),
            )
        }
    }

    private fun persistResult(app: Context, result: CompanionUpdateResult, now: Long) {
        val stored = result.copy(checkedAtMillis = if (result.checkedAtMillis > 0L) result.checkedAtMillis else now)
        prefs(app).edit()
            .putLong(KEY_ATTEMPT, now)
            .putLong(KEY_CHECKED, now)
            .putString(KEY_STATE, stored.state)
            .putString(KEY_MESSAGE, stored.message)
            .putBoolean(KEY_HAS_UPDATE, stored.hasUpdate)
            .putString(KEY_LATEST_VERSION, stored.latestVersion)
            .putString(KEY_LATEST_NAME, stored.latestName)
            .putString(KEY_NOTES, stored.notes)
            .putString(KEY_RELEASE_URL, stored.releaseUrl)
            .putString(KEY_DOWNLOAD_URL, stored.downloadUrl)
            .putString(KEY_DOWNLOAD_NAME, stored.downloadName)
            .putLong(KEY_DOWNLOAD_SIZE, stored.downloadSize)
            .putString(KEY_SHA256, stored.expectedSha256)
            .putInt(KEY_HTTP_CODE, stored.httpCode ?: -1)
            .putBoolean(KEY_RATE_LIMITED, stored.rateLimited)
            .putString(KEY_PATCH_BASE_VERSION, stored.patchBaseVersion)
            .putString(KEY_PATCH_URL, stored.patchUrl)
            .putString(KEY_PATCH_ASSET_NAME, stored.patchAssetName)
            .putString(KEY_PATCH_SHA256, stored.patchSha256)
            .putLong(KEY_PATCH_SIZE, stored.patchSize)
            .putString(KEY_PATCH_TARGET_SHA256, stored.patchTargetSha256)
            .apply()
        _state.update {
            it.copy(
                checking = false,
                result = stored,
                lastAttemptAtMillis = now,
                lastCheckedAtMillis = now,
                hasUpdate = stored.hasUpdate,
            )
        }
    }

    private fun load(app: Context) {
        val p = prefs(app)
        val lastAttempt = p.getLong(KEY_ATTEMPT, 0L)
        val lastChecked = p.getLong(KEY_CHECKED, 0L)
        val stateValue = p.getString(KEY_STATE, null)
        val latestVersion = p.getString(KEY_LATEST_VERSION, null)
        val result = if (stateValue != null) {
            val storedMessage = p.getString(KEY_MESSAGE, "").orEmpty()
            val record = CompanionUpdateNormalizer.normalizeRecord(
                storedState = stateValue,
                storedMessage = storedMessage,
                latestVersion = latestVersion,
                currentVersion = BuildConfig.VERSION_NAME,
                storedNotes = p.getString(KEY_NOTES, null),
                storedReleaseUrl = p.getString(KEY_RELEASE_URL, null),
            )
            if (record?.changed == true) {
                // Refresh stale state/message and drop old notes/release URL on the first and every
                // subsequent up_to_date launch so update details cannot come back after an upgrade.
                val editor = p.edit()
                    .putString(KEY_STATE, record.state)
                    .putString(KEY_MESSAGE, record.message)
                    .putBoolean(KEY_HAS_UPDATE, record.hasUpdate)
                if (record.notes == null) editor.remove(KEY_NOTES) else editor.putString(KEY_NOTES, record.notes)
                if (record.releaseUrl.isBlank()) editor.remove(KEY_RELEASE_URL) else editor.putString(KEY_RELEASE_URL, record.releaseUrl)
                if (!record.hasUpdate) {
                    editor.remove(KEY_DOWNLOAD_URL).remove(KEY_DOWNLOAD_NAME).remove(KEY_DOWNLOAD_SIZE).remove(KEY_SHA256)
                        .remove(KEY_PATCH_BASE_VERSION).remove(KEY_PATCH_URL).remove(KEY_PATCH_ASSET_NAME)
                        .remove(KEY_PATCH_SHA256).remove(KEY_PATCH_SIZE).remove(KEY_PATCH_TARGET_SHA256)
                }
                editor.apply()
            }
            val http = p.getInt(KEY_HTTP_CODE, -1).takeIf { it > 0 }
            val stillHasUpdate = record?.hasUpdate == true
            CompanionUpdateResult(
                state = record?.state ?: stateValue,
                message = record?.message ?: storedMessage,
                hasUpdate = stillHasUpdate,
                latestVersion = latestVersion,
                latestName = p.getString(KEY_LATEST_NAME, null),
                notes = record?.notes,
                releaseUrl = record?.releaseUrl.orEmpty(),
                downloadUrl = if (stillHasUpdate) p.getString(KEY_DOWNLOAD_URL, "").orEmpty() else "",
                downloadName = if (stillHasUpdate) p.getString(KEY_DOWNLOAD_NAME, "").orEmpty() else "",
                downloadSize = if (stillHasUpdate) p.getLong(KEY_DOWNLOAD_SIZE, 0L) else 0L,
                expectedSha256 = if (stillHasUpdate) p.getString(KEY_SHA256, "").orEmpty() else "",
                checkedAtMillis = lastChecked,
                httpCode = http,
                rateLimited = p.getBoolean(KEY_RATE_LIMITED, false),
                patchBaseVersion = if (stillHasUpdate) p.getString(KEY_PATCH_BASE_VERSION, "").orEmpty() else "",
                patchUrl = if (stillHasUpdate) p.getString(KEY_PATCH_URL, "").orEmpty() else "",
                patchAssetName = if (stillHasUpdate) p.getString(KEY_PATCH_ASSET_NAME, "").orEmpty() else "",
                patchSha256 = if (stillHasUpdate) p.getString(KEY_PATCH_SHA256, "").orEmpty() else "",
                patchSize = if (stillHasUpdate) p.getLong(KEY_PATCH_SIZE, 0L) else 0L,
                patchTargetSha256 = if (stillHasUpdate) p.getString(KEY_PATCH_TARGET_SHA256, "").orEmpty() else "",
            )
        } else null
        _state.value = CompanionUpdateUiState(
            autoCheckEnabled = p.getBoolean(KEY_AUTO, true),
            checking = false,
            result = result,
            lastAttemptAtMillis = lastAttempt,
            lastCheckedAtMillis = lastChecked,
            hasUpdate = result?.hasUpdate == true,
        )
    }

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
