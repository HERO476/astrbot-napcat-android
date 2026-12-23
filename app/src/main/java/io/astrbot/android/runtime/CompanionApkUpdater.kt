package io.astrbot.android.runtime

import android.app.ActivityManager
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.astrbot.android.BuildConfig
import io.astrbot.android.CompanionUpdateResult
import io.astrbot.android.core.CompanionVersion
import io.astrbot.android.core.DeltaPatchCancelledException
import io.astrbot.android.core.DeltaPatchCodec
import io.astrbot.android.core.DeltaPatchDescriptor
import io.astrbot.android.core.DeltaPatchException
import io.astrbot.android.core.DeltaUpdatePolicy
import io.astrbot.android.core.PermissionFallbackPolicy
import io.astrbot.android.core.PermissionSettingsTarget
import io.astrbot.android.core.UpdateDownloadAccelerationPolicy
import io.astrbot.android.core.UpdateDownloadBackgroundPolicy
import io.astrbot.android.core.UpdateDownloadCandidate
import io.astrbot.android.core.UpdateDownloadSourceKind
import io.astrbot.android.core.UpdateMultiSourcePolicy
import io.astrbot.android.core.UpdateResumeLayout
import io.astrbot.android.core.UpdateResumeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ApkUpdatePhase { IDLE, PREPARING, NEED_PERMISSION, DOWNLOADING, VERIFYING, READY, FAILED }

data class ApkUpdateState(
    val phase: ApkUpdatePhase = ApkUpdatePhase.IDLE,
    val version: String = "",
    val message: String = "",
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadId: Long = -1L,
    val apkPath: String = "",
    val error: String = "",
    val expectedSha256: String = "",
    val expectedSha256Source: String = "",
    val packageSize: Long = 0L,
    val permissionGranted: Boolean = false,
    val permissionPromptNonce: Long = 0L,
    val permissionHint: String = "",
    val sourceLabel: String = "",
    val sourceNotice: String = "",
    val speedBytesPerSec: Long = 0L,
    val attemptId: String = "",
    val waitingNetwork: Boolean = false,
    val paused: Boolean = false,
    val deltaActive: Boolean = false,
    val deltaStageLabel: String = "",
    val deltaFallbackReason: String = "",
    val deltaPatchSize: Long = 0L,
    val deltaFullSize: Long = 0L,
    val deltaLowMemoryDevice: Boolean = false,
)

private data class DownloadSnapshot(
    val status: Int,
    val bytes: Long,
    val total: Long,
    val reason: Int,
    val localUri: String?,
)

/**
 * In-app APK update flow: asks for unknown-source install permission, downloads via DownloadManager
 * into the app's external files directory, verifies package/version/signature/checksum, then opens
 * the system installer through FileProvider. Installation always needs explicit user confirmation.
 *
 * All entry points only capture the application context and schedule work on [Dispatchers.IO].
 * Verification is single-flight and its result is cached (path + size + mtime + SHA) so the
 * installer never hashes the whole APK on the main thread or a second time.
 */
object CompanionApkUpdater {
    const val EXPECTED_PACKAGE = "io.github.hero476.astrbot"
    private const val PREFS = "companion_apk_update"
    private const val SETTINGS_PREFS = "companion_update_download"
    private const val KEY_VERSION = "version"
    private const val KEY_URL = "url"
    private const val KEY_NAME = "name"
    private const val KEY_SIZE = "size"
    private const val KEY_SHA256 = "sha256"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val KEY_APK_PATH = "apk_path"
    private const val KEY_READY = "ready"
    private const val KEY_VERIFIED_SIZE = "verified_size"
    private const val KEY_VERIFIED_MTIME = "verified_mtime"
    private const val KEY_VERIFIED_SHA = "verified_sha"
    private const val KEY_SELECTED_URL = "selected_url"
    private const val KEY_SOURCE_KIND = "source_kind"
    private const val KEY_SOURCE_LABEL = "source_label"
    private const val KEY_MIRROR_RETRY_DONE = "mirror_retry_done"
    private const val KEY_LAST_SPEED = "last_speed"
    private const val KEY_ATTEMPT_ID = "attempt_id"
    private const val KEY_SOURCES = "sources"
    private const val KEY_FAILED_SOURCE_URLS = "failed_source_urls"
    private const val KEY_SHA256_SOURCE = "sha256_source"
    private const val KEY_RESUME_OFFSET = "resume_offset"
    private const val KEY_RESUME_BASE_PATH = "resume_base_path"
    private const val KEY_RESUME_PART_PATH = "resume_part_path"
    private const val KEY_SOURCE_NOTICE = "source_notice"
    private const val KEY_RESUME_SOURCE_URL = "resume_source_url"
    private const val KEY_DOWNLOAD_KIND = "download_kind"
    private const val KEY_FULL_URL = "full_url"
    private const val KEY_FULL_NAME = "full_name"
    private const val KEY_FULL_SIZE = "full_size"
    private const val KEY_DELTA_BASE_VERSION = "delta_base_version"
    private const val KEY_DELTA_TARGET_SHA256 = "delta_target_sha256"
    private const val KEY_DELTA_FALLBACK_REASON = "delta_fallback_reason"
    private const val KEY_DELTA_FALLBACK_DONE = "delta_fallback_done"
    private const val KEY_DELTA_SYNTHESIZED = "delta_synthesized"
    private const val KEY_DELTA_LOW_MEMORY_DEVICE = "delta_low_memory_device"
    private const val KEY_ACCELERATE = "accelerate_download"
    private const val MIN_FREE_SPACE = 64L * 1024 * 1024
    private const val DELTA_STAGE_DOWNLOAD = "下载补丁"
    private const val DELTA_STAGE_APPLY = "合成"
    private const val DELTA_STAGE_VERIFY = "校验"
    private const val DELTA_STAGE_INSTALL = "安装"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ApkUpdateState())
    val state: StateFlow<ApkUpdateState> = _state.asStateFlow()
    private val lock = Any()
    private val flowLock = Any()
    private val receiverRegistered = AtomicBoolean(false)
    private val foregroundObserverStarted = AtomicBoolean(false)
    private val preparingRequest = AtomicBoolean(false)
    private val downloadScheduler = DownloadStartScheduler(scope)
    private val downloadAttemptCounter = AtomicLong(0L)
    private val permissionPromptCounter = AtomicLong(0L)
    private val consumedPermissionPromptNonce = AtomicLong(0L)
    private val verifying = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)
    @Volatile private var appContext: Context? = null
    @Volatile private var progressJob: Job? = null
    private var progressJobDownloadId: Long = -1L
    @Volatile private var deltaApplyCancelled: Boolean = false
    private var deltaWorkJob: Job? = null
    private val deltaWorkRunning = AtomicBoolean(false)
    private val deltaServiceStartLock = Any()
    private var deltaServiceStartedKey: String? = null
    private val serviceRecoveryLock = Any()
    private var serviceRecoveryKey: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            val app = context?.applicationContext ?: appContext ?: return
            val pendingResult = goAsync()
            scope.launch(Dispatchers.IO) {
                try {
                    handleDownloadBroadcast(app, id)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    /** Restores pending download/verified APK state after process restart and registers the receiver. */
    fun resume(context: Context) {
        val app = context.applicationContext
        synchronized(lock) { if (appContext == null) appContext = app }
        startForegroundObserver(app)
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            resumeInternal(app)
        }
    }

    /**
     * Called when the user taps 「立即更新到 vX」 on a release result card.
     * Immediately publishes PREPARING (state-driven UI + duplicate-click guard) and only persists
     * through the IO flow; the permission page is opened by UI observing NEED_PERMISSION state.
     */
    fun requestUpdate(context: Context, result: CompanionUpdateResult) {
        // Every explicit initiation/retry gets one fresh auto-scroll token (even if already active).
        UpdateScrollSignal.notifyUpdateInitiated()
        val app = context.applicationContext
        synchronized(lock) { if (appContext == null) appContext = app }
        startForegroundObserver(app)
        val version = result.latestVersion.orEmpty().trim()
        val current = _state.value
        if (current.version == version && current.phase in setOf(
                ApkUpdatePhase.PREPARING, ApkUpdatePhase.NEED_PERMISSION, ApkUpdatePhase.DOWNLOADING,
                ApkUpdatePhase.VERIFYING, ApkUpdatePhase.READY,
            )
        ) {
            // Retry must stay reachable even if an old phase was left behind without an active task.
            val orphanedDownloading = current.phase == ApkUpdatePhase.DOWNLOADING &&
                current.downloadId <= 0L &&
                !downloadScheduler.hasActiveAttempt(version, current.attemptId)
            val orphanedReady = current.phase == ApkUpdatePhase.READY &&
                (current.apkPath.isBlank() || !File(current.apkPath).isFile)
            if (!orphanedDownloading && !orphanedReady) return
        }
        if (!preparingRequest.compareAndSet(false, true)) return
        val attemptId = nextAttemptId()
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.PREPARING,
            version = version,
            message = "正在准备更新…",
            totalBytes = result.downloadSize.coerceAtLeast(0L),
            expectedSha256 = result.expectedSha256.trim().lowercase(),
            permissionPromptNonce = current.permissionPromptNonce,
            attemptId = attemptId,
        )
        scope.launch(Dispatchers.IO) {
            try {
                registerReceiver(app)
                requestUpdateInternal(app, result, attemptId)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                fail(
                    app,
                    "更新准备失败：${t.message ?: t.javaClass.simpleName}，请重试下载",
                    version,
                    result.expectedSha256.trim().lowercase(),
                    attemptId = attemptId,
                )
            } finally {
                preparingRequest.set(false)
            }
        }
    }

    /** Called after returning from the unknown-sources settings screen or on Activity resume. */
    fun onPermissionResult(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            onPermissionResultInternal(app)
        }
    }

    fun onResume(context: Context) {
        val app = context.applicationContext
        startForegroundObserver(app)
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            if (_state.value.phase == ApkUpdatePhase.NEED_PERMISSION) onPermissionResultInternal(app)
            else resumeInternal(app)
        }
    }

    /**
     * Marks a state-driven permission prompt nonce as consumed. Each nonce opens the settings page
     * at most once, so re-entering the update screen or configuration changes never auto-prompt
     * again; the explicit 「前往授权」/「继续下载」 buttons remain available.
     */
    fun consumePermissionPrompt(nonce: Long): Boolean {
        if (nonce <= 0L) return false
        while (true) {
            val previous = consumedPermissionPromptNonce.get()
            if (nonce <= previous) return false
            if (consumedPermissionPromptNonce.compareAndSet(previous, nonce)) return true
        }
    }

    /** State-driven request to open the unknown-sources settings page (increments prompt nonce). */
    fun requestPermissionPrompt(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            flow(app).requestPermissionPrompt()
        }
    }

    /** Explicit fallback button in NEED_PERMISSION: continue pending download/verify after granting. */
    fun continuePendingUpdate(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            onPermissionResultInternal(app)
        }
    }

    fun onPermissionLaunchFailed(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            flow(app).permissionLaunchFailed()
        }
    }

    /**
     * Ordered unknown-sources permission page intents:
     * ACTION_MANAGE_UNKNOWN_APP_SOURCES(package) -> without package ->
     * ACTION_APPLICATION_DETAILS_SETTINGS(package) -> ACTION_SECURITY_SETTINGS.
     * This list is not pre-filtered by resolveActivity: on Android 11+ package visibility can
     * hide these Settings handlers from resolveActivity even though startActivity succeeds, so the
     * caller tries each intent in order and falls back on ActivityNotFoundException/SecurityException.
     */
    fun permissionSettingsIntents(context: Context): List<Intent> {
        val app = context.applicationContext
        return PermissionFallbackPolicy.ORDER.map { target -> permissionSettingsIntentFor(app, target) }
    }

    private fun permissionSettingsIntentFor(app: Context, target: PermissionSettingsTarget): Intent {
        val action = when (target) {
            PermissionSettingsTarget.UNKNOWN_APP_SOURCES_PACKAGE,
            PermissionSettingsTarget.UNKNOWN_APP_SOURCES -> Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
            PermissionSettingsTarget.APPLICATION_DETAILS -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            PermissionSettingsTarget.SECURITY_SETTINGS -> Settings.ACTION_SECURITY_SETTINGS
        }
        return Intent(action).apply {
            if (target.withPackage) data = Uri.parse("package:${app.packageName}")
        }
    }

    /** Default on: probe GitHub direct + public mirrors before DownloadManager starts. */
    fun accelerationEnabled(context: Context): Boolean =
        settingsPrefs(context.applicationContext).getBoolean(KEY_ACCELERATE, true)

    fun setAccelerationEnabled(context: Context, enabled: Boolean) {
        settingsPrefs(context.applicationContext).edit().putBoolean(KEY_ACCELERATE, enabled).apply()
    }

    fun cancelDownload(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) { cancelDownloadInternal(app) }
    }

    /** Opens the system installer; reuses cached verification instead of hashing the full APK again. */
    fun install(context: Context) {
        val app = context.applicationContext
        if (!installing.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                installInternal(app)
            } finally {
                installing.set(false)
            }
        }
    }

    private fun resumeInternal(app: Context) {
        val record = readRecord(app)
        if (record == null || !CompanionVersion.isNewer(record.version, BuildConfig.VERSION_NAME)) {
            progressJob?.cancel()
            progressJobDownloadId = -1L
        }
        // Never unconditionally start the service from resume(); only start once per delta attempt.
        ensureDeltaServiceStarted(app, record)
        flow(app).resume(allowAutoInstall = false)
    }

    private fun deltaAttemptKey(record: PendingApkUpdate?): String =
        record?.let { "${it.version}|${it.attemptId}|${it.downloadId}" }.orEmpty()

    private fun ensureDeltaServiceStarted(app: Context, record: PendingApkUpdate?) {
        if (record == null || record.ready || !(record.isDeltaPatch || record.deltaSynthesized)) return
        val key = deltaAttemptKey(record)
        synchronized(deltaServiceStartLock) {
            if (deltaServiceStartedKey == key) return
            deltaServiceStartedKey = key
        }
        DeltaUpdateService.start(app)
    }

    /**
     * Called only by DeltaUpdateService on a START_STICKY null-intent restart. Deduplicated by
     * persisted attempt key so repeated restarts of the same attempt resume only once.
     */
    fun resumeForServiceRestart(context: Context) {
        val app = context.applicationContext
        val record = readRecord(app) ?: return
        if (!CompanionVersion.isNewer(record.version, BuildConfig.VERSION_NAME)) return
        val key = deltaAttemptKey(record)
        synchronized(serviceRecoveryLock) {
            if (serviceRecoveryKey == key) return
            serviceRecoveryKey = key
        }
        synchronized(lock) { if (appContext == null) appContext = app }
        startForegroundObserver(app)
        scope.launch(Dispatchers.IO) {
            registerReceiver(app)
            resumeInternal(app)
        }
    }

    private fun requestUpdateInternal(
        app: Context,
        result: CompanionUpdateResult,
        attemptId: String = nextAttemptId(),
    ) {
        val version = result.latestVersion.orEmpty().trim()
        val url = result.downloadUrl.trim()
        val name = result.downloadName.trim()
        val sha256 = result.expectedSha256.trim().lowercase()
        if (version.isBlank()) {
            fail(app, "缺少新版本号，无法更新", "", "", attemptId = attemptId)
            return
        }
        if (!url.startsWith("https://") || url.length > 4096 || !name.endsWith(".apk", ignoreCase = true)) {
            fail(app, "该 Release 未提供可用的 arm64-v8a APK 下载地址，请前往 GitHub 手动下载", version, sha256, attemptId = attemptId)
            return
        }
        if (!UpdateMultiSourcePolicy.isValidExpectedSha256(sha256)) {
            fail(
                app,
                "该 Release 缺少有效的 SHA-256 校验值（需 Release .sha256 或内置校验清单），已拒绝下载安装包",
                version,
                sha256,
                attemptId = attemptId,
            )
            return
        }
        val descriptor = if (result.patchUrl.isNotBlank() || result.patchAssetName.isNotBlank()) {
            DeltaPatchDescriptor(
                baseVersion = result.patchBaseVersion,
                patchAssetName = result.patchAssetName.trim(),
                patchUrl = result.patchUrl.trim(),
                patchSha256 = result.patchSha256.trim().lowercase(),
                patchSize = result.patchSize,
                targetApkSha256 = result.patchTargetSha256.trim().lowercase(),
            )
        } else null
        val baseApkSize = installedApkFile(app)?.takeIf { it.isFile }?.length() ?: 0L
        val availableBytes = runCatching { downloadDir(app).usableSpace }.getOrDefault(0L)
        val lowMemoryDevice = isLowMemoryDevice(app)
        val decision = DeltaUpdatePolicy.decide(
            descriptor = descriptor,
            currentVersion = BuildConfig.VERSION_NAME,
            targetVersion = version,
            expectedTargetSha256 = sha256,
            baseApkSize = baseApkSize,
            targetApkSize = result.downloadSize.coerceAtLeast(0L),
            availableBytes = availableBytes,
            maxHeapBytes = Runtime.getRuntime().maxMemory(),
            isLowMemoryDevice = lowMemoryDevice,
        )
        val record = if (decision.useDelta && descriptor != null) {
            PendingApkUpdate(
                version = version,
                url = descriptor.patchUrl,
                name = safePatchFileName(descriptor.patchAssetName, version),
                size = descriptor.patchSize,
                sha256 = descriptor.patchSha256,
                sha256Source = "GitHub Release patches.json",
                attemptId = attemptId,
                downloadKind = DOWNLOAD_KIND_PATCH,
                fullUrl = url,
                fullName = safeFileName(name, version),
                fullSize = result.downloadSize.coerceAtLeast(0L),
                deltaBaseVersion = descriptor.baseVersion,
                deltaTargetSha256 = descriptor.targetApkSha256,
                deltaLowMemoryDevice = decision.lowMemoryDevice,
            )
        } else {
            PendingApkUpdate(
                version = version,
                url = url,
                name = safeFileName(name, version),
                size = result.downloadSize.coerceAtLeast(0L),
                sha256 = sha256,
                sha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
                attemptId = attemptId,
                deltaFallbackReason = decision.fallbackReason,
                deltaFallbackDone = true,
                deltaLowMemoryDevice = decision.lowMemoryDevice,
            )
        }
        ensureDeltaServiceStarted(app, record)
        flow(app).prepare(record)
    }

    private fun nextAttemptId(): String =
        "${System.currentTimeMillis()}-${downloadAttemptCounter.incrementAndGet()}"

    private fun onPermissionResultInternal(app: Context) {
        flow(app).onPermissionResult()
    }

    private fun startForegroundObserver(app: Context) {
        if (!foregroundObserverStarted.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            var wasVisible = AppVisibility.visible.value
            AppVisibility.visible.collect { visible ->
                if (visible && !wasVisible) onResume(app)
                wasVisible = visible
            }
        }
    }

    private fun flow(app: Context): ApkUpdateFlow = ApkUpdateFlow(
        readRecord = { readRecord(app) },
        writeRecord = { record -> writeRecord(app, record) },
        canInstall = { canRequestPackageInstalls(app) },
        isNewerVersion = { CompanionVersion.isNewer(it, BuildConfig.VERSION_NAME) },
        isReadyStateApkPresent = { state ->
            state.apkPath.isNotBlank() && File(state.apkPath).isFile
        },
        isReadyValid = { record ->
            val file = record.apkPath.takeIf { it.isNotBlank() }?.let(::File)
            file != null && isVerifiedCacheValid(record, file)
        },
        apkExists = { record -> record.apkPath.takeIf { it.isNotBlank() }?.let(::File)?.isFile == true },
        currentState = { _state.value },
        publish = { state ->
            _state.value = state
            if (state.phase == ApkUpdatePhase.FAILED) {
                progressJob?.cancel()
                progressJob = null
            }
        },
        enqueue = { record -> startDownload(app, record) },
        query = { record, allowAutoInstall -> queryAndApply(app, record, allowAutoInstall) },
        verify = { record, allowAutoInstall -> verifyDownloaded(app, record, allowAutoInstall) },
        publishReady = { record, message ->
            val file = record.apkPath.takeIf { it.isNotBlank() }?.let(::File)
            if (file != null && file.isFile) publishReady(record, file, message)
            else fail(app, "已下载的安装包不存在，请重新下载", record.version, record.sha256, attemptId = record.attemptId)
        },
        cleanup = { record -> cleanupRecord(app, record) },
        fail = { message, version, sha256 -> fail(app, message, version, sha256) },
        nextPromptNonce = { permissionPromptCounter.incrementAndGet() },
        lock = flowLock,
        discard = { record -> discardDownload(app, record) },
        clearRecord = { clearRecord(app) },
        newAttemptId = { nextAttemptId() },
        partialBytes = { record ->
            record.apkPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }?.length() ?: 0L
        },
        hasLiveTask = { record -> record.downloadId > 0L && query(app, record.downloadId) != null },
        stopTask = { record -> removeDownloadTask(app, record.downloadId) },
    )

    private fun cancelDownloadInternal(app: Context) {
        deltaApplyCancelled = true
        deltaWorkJob?.cancel()
        deltaWorkJob = null
        progressJob?.cancel()
        progressJob = null
        progressJobDownloadId = -1L
        synchronized(deltaServiceStartLock) { deltaServiceStartedKey = null }
        val record = readRecord(app)
        val id = _state.value.downloadId.takeIf { it > 0L } ?: record?.downloadId ?: -1L
        removeDownloadTask(app, id)
        deletePendingArtifacts(app, record)
        flow(app).cancel()
        DeltaUpdateService.stop(app)
    }

    private fun installInternal(app: Context) {
        val current = _state.value
        if (current.phase == ApkUpdatePhase.VERIFYING || current.phase == ApkUpdatePhase.DOWNLOADING) return
        val record = readRecord(app)
        val path = current.apkPath.ifBlank { record?.apkPath.orEmpty() }
        val version = current.version.ifBlank { record?.version.orEmpty() }
        val expectedSha = current.expectedSha256.ifBlank { record?.sha256.orEmpty() }
        val file = path.takeIf { it.isNotBlank() }?.let(::File)
        if (file == null || !file.isFile || file.length() <= 0L) {
            fail(app, "尚未下载安装包，请先点击「立即更新」", version, expectedSha, attemptId = record?.attemptId ?: current.attemptId)
            return
        }
        if (!canRequestPackageInstalls(app)) {
            progressJob?.cancel()
            progressJob = null
            _state.value = ApkUpdateState(
                phase = ApkUpdatePhase.NEED_PERMISSION,
                version = version,
                message = "需要允许「伴星」安装未知应用后才能继续安装",
                totalBytes = file.length(),
                downloadId = record?.downloadId ?: current.downloadId,
                apkPath = file.absolutePath,
                expectedSha256 = expectedSha,
                expectedSha256Source = record?.sha256Source ?: current.expectedSha256Source,
                packageSize = file.length(),
                sourceLabel = (record?.sourceLabel ?: current.sourceLabel).ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                attemptId = record?.attemptId ?: current.attemptId,
                deltaActive = record?.deltaSynthesized == true || record?.isDeltaPatch == true,
                deltaStageLabel = if (record?.deltaSynthesized == true) DELTA_STAGE_INSTALL else if (record?.isDeltaPatch == true) DELTA_STAGE_DOWNLOAD else "",
                deltaFallbackReason = record?.deltaFallbackReason ?: current.deltaFallbackReason,
                deltaFullSize = record?.fullSize ?: current.deltaFullSize,
                deltaLowMemoryDevice = record?.deltaLowMemoryDevice == true,
            )
            return
        }
        if (record != null && isVerifiedCacheValid(record, file)) {
            // Cache hit: path + size + mtime (+ SHA) unchanged, skip full SHA-256 and archive parsing.
            launchVerifiedInstaller(app, record, file)
            return
        }
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.VERIFYING,
            version = version,
            message = "正在再次校验安装包…",
            bytesDownloaded = file.length(),
            totalBytes = file.length(),
            downloadId = record?.downloadId ?: current.downloadId,
            apkPath = file.absolutePath,
            expectedSha256 = expectedSha,
            expectedSha256Source = record?.sha256Source ?: current.expectedSha256Source,
            packageSize = file.length(),
            sourceLabel = record?.sourceLabel ?: current.sourceLabel,
            attemptId = record?.attemptId ?: current.attemptId,
            deltaActive = record?.deltaSynthesized == true || record?.isDeltaPatch == true,
            deltaStageLabel = if (record?.deltaSynthesized == true) DELTA_STAGE_INSTALL else if (record?.isDeltaPatch == true) DELTA_STAGE_VERIFY else "",
            deltaFallbackReason = record?.deltaFallbackReason ?: current.deltaFallbackReason,
            deltaFullSize = record?.fullSize ?: current.deltaFullSize,
            deltaLowMemoryDevice = record?.deltaLowMemoryDevice == true,
        )
        if (!verifying.compareAndSet(false, true)) return
        try {
            val pending = record?.copy(apkPath = file.absolutePath, sha256 = expectedSha, ready = false)
                ?: PendingApkUpdate(
                    version = version, url = "", name = file.name,
                    size = file.length(), sha256 = expectedSha, apkPath = file.absolutePath,
                    attemptId = current.attemptId,
                )
            val problem = verifyFile(app, pending, file)
            if (problem != null) {
                flow(app).handleDownloadOrVerifyFailure(
                    problem,
                    version,
                    expectedSha,
                    expectedAttemptId = pending.attemptId,
                    expectedDownloadId = record?.downloadId ?: current.downloadId,
                )
                return
            }
            val verified = markVerified(app, pending, file) ?: return
            launchVerifiedInstaller(app, verified, file)
        } finally {
            verifying.set(false)
        }
    }

    private fun registerReceiver(app: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        if (!registered) {
            val fallback = runCatching { app.registerReceiver(receiver, filter) }.isSuccess
            if (!fallback) receiverRegistered.set(false)
        }
    }

    private fun handleDownloadBroadcast(app: Context, id: Long) {
        if (id <= 0L) return
        val record = readRecord(app) ?: return
        if (record.downloadId != id) return
        queryAndApply(app, record, allowAutoInstall = isAppForeground(app))
    }

    private fun startDownload(app: Context, pending: PendingApkUpdate) {
        downloadScheduler.start(
            pending,
            DownloadStartScheduler.Hooks(
                readRecord = { readRecord(app) },
                currentState = { _state.value },
                isReadyValid = { record ->
                    val file = record.apkPath.takeIf { it.isNotBlank() }?.let(::File)
                    file != null && isVerifiedCacheValid(record, file)
                },
                publishReady = { record ->
                    val file = record.apkPath.takeIf { it.isNotBlank() }?.let(::File)
                    if (file != null && file.isFile) publishReady(record, file)
                },
                resolveSource = { record -> resolveDownloadSource(app, record) },
                enqueue = { record -> enqueueSelectedDownload(app, record) },
                onAborted = { record, message ->
                    val state = _state.value
                    val current = readRecord(app)
                    val stillWaiting = state.version == record.version &&
                        state.attemptId == record.attemptId &&
                        state.phase == ApkUpdatePhase.DOWNLOADING &&
                        state.downloadId <= 0L &&
                        (current == null || (current.attemptId == record.attemptId && current.downloadId <= 0L))
                    if (stillWaiting) {
                        fail(app, message, record.version, record.sha256, attemptId = record.attemptId)
                    }
                },
            ),
        )
    }

    /** Probes direct + mirror candidates (unless already selected) and returns the ordered source plan. */
    private suspend fun resolveDownloadSource(app: Context, pending: PendingApkUpdate): PendingApkUpdate {
        if (pending.selectedUrl.isNotBlank()) return pending
        val candidates = UpdateDownloadAccelerationPolicy.candidates(
            directUrl = pending.url,
            sha256 = pending.sha256,
            size = pending.size,
            enabled = accelerationEnabled(app),
        )
        if (candidates.size <= 1) {
            val direct = candidates.first()
            return pending.copy(
                selectedUrl = direct.url,
                sourceKind = direct.kind.id,
                sourceLabel = direct.label,
                sources = listOf(direct),
                failedSourceUrls = emptyList(),
            )
        }
        _state.update {
            if (it.version == pending.version) it.copy(
                phase = ApkUpdatePhase.DOWNLOADING,
                message = "正在测速并生成多源回退顺序…",
                sourceLabel = "正在选择下载源…",
                speedBytesPerSec = 0L,
                waitingNetwork = false,
                paused = false,
            ) else it
        }
        val ordered = try {
            UpdateDownloadAccelerationPolicy.selectSources(candidates) { candidate ->
                UpdateDownloadProber.probe(candidate, pending.size)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Probe failures must never block the update: fall back to GitHub direct.
            listOf(candidates.first())
        }.ifEmpty { listOf(candidates.first()) }
        val selected = ordered.first()
        return pending.copy(
            selectedUrl = selected.url,
            sourceKind = selected.kind.id,
            sourceLabel = selected.label,
            sources = ordered,
            failedSourceUrls = emptyList(),
        )
    }

    private fun enqueueSelectedDownload(app: Context, selected: PendingApkUpdate) {
        val pending = selected.copy(url = selected.selectedUrl.ifBlank { selected.url })
        val manager = app.getSystemService(DownloadManager::class.java)
        if (manager == null) {
            fail(app, "系统下载服务不可用", pending.version, pending.sha256)
            return
        }
        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (dir == null) {
            fail(app, "外部存储不可用，无法下载更新包", pending.version, pending.sha256)
            return
        }
        if (!dir.exists() && !dir.mkdirs()) {
            fail(app, "无法创建更新下载目录", pending.version, pending.sha256)
            return
        }
        if (pending.size > 0L) {
            val usable = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
            if (usable in 1 until pending.size + MIN_FREE_SPACE) {
                fail(app, "存储空间不足，无法下载 ${formatBytes(pending.size)} 的更新包", pending.version, pending.sha256)
                return
            }
        }
        val target = File(dir, pending.name)
        val recordedBase = selected.resumeBasePath.ifBlank { selected.apkPath }.takeIf { it.isNotBlank() }?.let(::File)
        val sameSource = selected.resumeSourceUrl.isBlank() || selected.resumeSourceUrl == pending.url
        val candidatePartial = when {
            selected.resumeOffset > 0L && recordedBase != null && recordedBase.isFile &&
                recordedBase.length() == selected.resumeOffset &&
                UpdateMultiSourcePolicy.isValidPartial(selected.resumeOffset, selected.size) ->
                selected.resumeOffset to recordedBase
            selected.resumeOffset > 0L && recordedBase != null && recordedBase.isFile &&
                UpdateMultiSourcePolicy.isValidPartial(recordedBase.length(), selected.size) ->
                recordedBase.length() to recordedBase
            selected.apkPath.isNotBlank() && target.isFile &&
                UpdateMultiSourcePolicy.isValidPartial(target.length(), selected.size) ->
                target.length() to target
            else -> 0L to null
        }
        val plan = UpdateMultiSourcePolicy.resumePlan(
            existingDownloadId = -1L,
            existingTaskActive = false,
            sameSource = sameSource,
            partialBytes = candidatePartial.first,
            expectedSize = selected.size,
        )
        val resumeOffset = if (plan.mode == UpdateResumeMode.RANGE) plan.offsetBytes else 0L
        val resumeBase = if (resumeOffset > 0L) candidatePartial.second else null
        val partFile = if (resumeOffset > 0L) File(dir, pending.name + ".resume") else null
        if (resumeOffset > 0L) {
            // Preserve the partial base file; DownloadManager writes the Range remainder separately.
            partFile?.let { file -> if (file.exists()) runCatching { file.delete() } }
            if (resumeBase == null || !resumeBase.isFile) {
                fail(app, "断点续传文件已失效，请重试下载", pending.version, pending.sha256, attemptId = selected.attemptId)
                return
            }
        } else {
            // Cleanup boundary: different source / invalid partial / fresh start removes stale files.
            if (target.exists()) runCatching { target.delete() }
            partFile?.let { file -> if (file.exists()) runCatching { file.delete() } }
            recordedBase?.takeIf { it.absolutePath != target.absolutePath && it.isFile }?.let { file ->
                runCatching { file.delete() }
            }
            selected.resumePartPath.takeIf { it.isNotBlank() }?.let(::File)?.let { file ->
                if (file.isFile) runCatching { file.delete() }
            }
        }
        removeDownloadTask(app, pending.downloadId)
        val request = runCatching {
            val baseRequest = DownloadManager.Request(Uri.parse(pending.url))
                .setTitle(if (pending.isDeltaPatch) "伴星增量补丁 v${pending.version}" else "伴星 v${pending.version}")
                .setDescription(
                    when {
                        pending.isDeltaPatch && resumeOffset > 0L -> "正在断点续传增量补丁"
                        pending.isDeltaPatch -> "正在下载增量补丁"
                        resumeOffset > 0L -> "正在断点续传更新安装包"
                        else -> "正在下载更新安装包"
                    },
                )
                .setMimeType(if (pending.isDeltaPatch) "application/octet-stream" else "application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
            if (resumeOffset > 0L && partFile != null && plan.rangeHeader.isNotBlank()) {
                baseRequest
                    .addRequestHeader("Range", plan.rangeHeader)
                    .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, partFile.name)
            } else {
                baseRequest.setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, pending.name)
            }
        }.getOrElse {
            fail(app, "外部存储不可用，无法下载更新包", pending.version, pending.sha256)
            return
        }
        val id = runCatching { manager.enqueue(request) }.getOrElse { error ->
            fail(app, "无法开始下载：${error.message ?: error.javaClass.simpleName}", pending.version, pending.sha256)
            return
        }
        val updated = selected.copy(
            downloadId = id,
            apkPath = target.absolutePath,
            resumeOffset = if (resumeOffset > 0L) resumeOffset else 0L,
            resumeBasePath = if (resumeOffset > 0L) resumeBase?.absolutePath.orEmpty() else "",
            resumePartPath = if (resumeOffset > 0L) partFile?.absolutePath.orEmpty() else "",
            resumeSourceUrl = if (resumeOffset > 0L) pending.url else "",
            ready = false,
            verifiedSize = 0L,
            verifiedMtime = 0L,
            verifiedSha = "",
            lastSpeedBytesPerSec = 0L,
        )
        if (!writeRecord(app, updated)) {
            removeDownloadTask(app, id)
            fail(app, "无法保存更新记录，请重试", pending.version, pending.sha256, attemptId = selected.attemptId)
            return
        }
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.DOWNLOADING,
            version = updated.version,
            message = updated.sourceNotice.ifBlank {
                when {
                    updated.isDeltaPatch && resumeOffset > 0L -> "正在断点续传增量补丁…"
                    updated.isDeltaPatch -> "正在下载增量补丁…"
                    resumeOffset > 0L -> "正在断点续传更新包…"
                    else -> "正在下载更新包…"
                }
            },
            bytesDownloaded = resumeOffset,
            totalBytes = updated.size,
            downloadId = id,
            apkPath = updated.apkPath,
            expectedSha256 = updated.sha256,
            expectedSha256Source = updated.sha256Source,
            packageSize = updated.size,
            sourceLabel = updated.sourceLabel,
            sourceNotice = updated.sourceNotice,
            speedBytesPerSec = 0L,
            attemptId = updated.attemptId,
            deltaActive = updated.isDeltaPatch,
            deltaStageLabel = if (updated.isDeltaPatch) DELTA_STAGE_DOWNLOAD else "",
            deltaFallbackReason = updated.deltaFallbackReason,
            deltaPatchSize = if (updated.isDeltaPatch) updated.size else 0L,
            deltaFullSize = updated.fullSize,
            deltaLowMemoryDevice = updated.deltaLowMemoryDevice,
        )
        pollProgress(app, updated)
    }

    private fun pollProgress(app: Context, pending: PendingApkUpdate) {
        val id = pending.downloadId
        if (progressJob?.isActive == true && progressJobDownloadId == id) return
        progressJob?.cancel()
        progressJobDownloadId = id
        val sourceLabel = pending.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label }
        progressJob = scope.launch(Dispatchers.IO) {
            val startedNanos = System.nanoTime()
            var lastProgressBytes = -1L
            var lastProgressNanos = startedNanos
            var lastSampleBytes = -1L
            var lastSampleNanos = 0L
            var lastGrowthNanos = startedNanos
            var lastSpeed = pending.lastSpeedBytesPerSec.coerceAtLeast(0L)
            var lastPersistNanos = 0L
            while (isActive) {
                if (!isCurrentPending(app, pending)) break
                val snapshot = query(app, id)
                if (snapshot == null) {
                    // Task disappeared mid-download: recover partial via Range instead of failing/discarding.
                    flow(app).recoverMissingTask(allowAutoInstall = isAppForeground(app))
                    break
                }
                if (snapshot.status == DownloadManager.STATUS_SUCCESSFUL) {
                    verifyDownloaded(app, pending, allowAutoInstall = isAppForeground(app))
                    break
                }
                if (snapshot.status == DownloadManager.STATUS_FAILED) {
                    handleFailure(app, pending, snapshot.reason)
                    break
                }
                val now = System.nanoTime()
                val resumeOffset = pending.resumeOffset.coerceAtLeast(0L)
                val rawBytes = snapshot.bytes.coerceAtLeast(0L)
                val bytes = if (pending.size > 0L) {
                    (resumeOffset + rawBytes).coerceAtMost(pending.size)
                } else {
                    resumeOffset + rawBytes
                }
                if (lastProgressBytes < 0L || rawBytes != lastProgressBytes) {
                    lastProgressBytes = rawBytes
                    lastProgressNanos = now
                    if (rawBytes > 0L) lastGrowthNanos = now
                }
                if (lastSampleBytes < 0L || lastSampleNanos == 0L) {
                    lastSampleBytes = rawBytes
                    lastSampleNanos = now
                } else {
                    val elapsedMillis = (now - lastSampleNanos) / 1_000_000L
                    if (elapsedMillis >= 200L) {
                        if (rawBytes > lastSampleBytes) lastGrowthNanos = now
                        lastSpeed = UpdateDownloadProgressPolicy.nextSpeed(
                            previousSpeed = lastSpeed,
                            previousBytes = lastSampleBytes,
                            currentBytes = rawBytes,
                            elapsedMillis = elapsedMillis,
                            millisSinceGrowth = (now - lastGrowthNanos) / 1_000_000L,
                        )
                        lastSampleBytes = rawBytes
                        lastSampleNanos = now
                    }
                }
                val noGrowthMillis = (now - lastProgressNanos) / 1_000_000L
                val stallAction = UpdateDownloadProgressPolicy.stallAction(
                    status = snapshot.status,
                    noGrowthMillis = noGrowthMillis,
                    isMirror = pending.sourceKind == UpdateDownloadSourceKind.MIRROR.id,
                    mirrorRetryDone = pending.mirrorRetryDone,
                    hasNextSource = pendingHasNextSource(pending),
                )
                if (stallAction != null) {
                    handleStall(app, pending, stallAction)
                    break
                }
                val transferStatus = UpdateDownloadProgressPolicy.statusOf(snapshot.status, snapshot.reason)
                _state.update {
                    if (it.downloadId == id) it.copy(
                        phase = ApkUpdatePhase.DOWNLOADING,
                        message = transferStatus?.text ?: if (pending.isDeltaPatch) "正在下载增量补丁…" else "正在下载更新包…",
                        waitingNetwork = transferStatus?.waiting == true,
                        paused = transferStatus?.paused == true,
                        bytesDownloaded = bytes,
                        totalBytes = if (pending.size > 0L) pending.size else if (snapshot.total > 0L) snapshot.total else 0L,
                        sourceLabel = sourceLabel.ifBlank { it.sourceLabel },
                        sourceNotice = pending.sourceNotice,
                        speedBytesPerSec = lastSpeed,
                        deltaActive = pending.isDeltaPatch,
                        deltaStageLabel = if (pending.isDeltaPatch) DELTA_STAGE_DOWNLOAD else "",
                        deltaFallbackReason = pending.deltaFallbackReason,
                        deltaPatchSize = if (pending.isDeltaPatch) pending.size else 0L,
                        deltaFullSize = pending.fullSize,
                        deltaLowMemoryDevice = pending.deltaLowMemoryDevice,
                    ) else it
                }
                if (lastSpeed > 0L && now - lastPersistNanos >= 1_000_000_000L) {
                    prefs(app).edit().putLong(KEY_LAST_SPEED, lastSpeed).apply()
                    lastPersistNanos = now
                }
                delay(500)
            }
        }
    }

    private fun handleStall(app: Context, pending: PendingApkUpdate, action: DownloadStallAction) {
        val message = when (action) {
            DownloadStallAction.RETRY_DIRECT -> "镜像源长时间无下载进度，正在改用 GitHub 直连重试…"
            DownloadStallAction.SWITCH_SOURCE -> "当前下载源长时间无进度，正在切换下一个下载源…"
            DownloadStallAction.FAIL -> "下载长时间没有进度，请检查网络后重试"
        }
        flow(app).handleDownloadOrVerifyFailure(
            message,
            pending.version,
            pending.sha256,
            allowMirrorRetry = action != DownloadStallAction.FAIL,
            expectedAttemptId = pending.attemptId,
            expectedDownloadId = pending.downloadId,
            mirrorRetryMessage = message,
        )
    }

    private fun queryAndApply(app: Context, pending: PendingApkUpdate, allowAutoInstall: Boolean) {
        if (!isCurrentPending(app, pending)) return
        val snapshot = query(app, pending.downloadId)
        if (snapshot == null) {
            // DownloadManager task lost: resume existing partial via Range.
            flow(app).recoverMissingTask(allowAutoInstall)
            return
        }
        when (snapshot.status) {
            DownloadManager.STATUS_SUCCESSFUL -> verifyDownloaded(app, pending, allowAutoInstall)
            DownloadManager.STATUS_FAILED -> handleFailure(app, pending, snapshot.reason)
            else -> {
                val transferStatus = UpdateDownloadProgressPolicy.statusOf(snapshot.status, snapshot.reason)
                val resumeOffset = pending.resumeOffset.coerceAtLeast(0L)
                val rawBytes = snapshot.bytes.coerceAtLeast(0L)
                val shownBytes = if (pending.size > 0L) {
                    (resumeOffset + rawBytes).coerceAtMost(pending.size)
                } else resumeOffset + rawBytes
                _state.value = ApkUpdateState(
                    phase = ApkUpdatePhase.DOWNLOADING,
                    version = pending.version,
                    message = transferStatus?.text ?: when {
                        pending.isDeltaPatch && resumeOffset > 0L -> "正在断点续传增量补丁…"
                        pending.isDeltaPatch -> "正在下载增量补丁…"
                        resumeOffset > 0L -> "正在断点续传更新包…"
                        else -> "正在下载更新包…"
                    },
                    waitingNetwork = transferStatus?.waiting == true,
                    paused = transferStatus?.paused == true,
                    bytesDownloaded = shownBytes,
                    totalBytes = if (pending.size > 0L) pending.size else if (snapshot.total > 0L) snapshot.total else 0L,
                    downloadId = pending.downloadId,
                    apkPath = pending.apkPath,
                    expectedSha256 = pending.sha256,
                    expectedSha256Source = pending.sha256Source,
                    packageSize = pending.size,
                    sourceLabel = pending.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                    sourceNotice = pending.sourceNotice,
                    speedBytesPerSec = pending.lastSpeedBytesPerSec,
                    attemptId = pending.attemptId,
                    deltaActive = pending.isDeltaPatch,
                    deltaStageLabel = if (pending.isDeltaPatch) DELTA_STAGE_DOWNLOAD else "",
                    deltaFallbackReason = pending.deltaFallbackReason,
                    deltaPatchSize = if (pending.isDeltaPatch) pending.size else 0L,
                    deltaFullSize = pending.fullSize,
                    deltaLowMemoryDevice = pending.deltaLowMemoryDevice,
                )
                pollProgress(app, pending)
            }
        }
    }

    private fun verifyDownloaded(app: Context, pending: PendingApkUpdate, allowAutoInstall: Boolean) {
        if (!isCurrentPending(app, pending)) return
        if (pending.isDeltaPatch) {
            startDeltaVerification(app, pending, allowAutoInstall)
            return
        }
        // Single-flight: broadcast, polling loop and onResume share one verification.
        if (!verifying.compareAndSet(false, true)) return
        try {
            _state.value = ApkUpdateState(
                phase = ApkUpdatePhase.VERIFYING,
                version = pending.version,
                message = "下载完成，正在校验 SHA-256、包名、版本与签名…",
                bytesDownloaded = pending.size,
                totalBytes = pending.size,
                downloadId = pending.downloadId,
                apkPath = pending.apkPath,
                expectedSha256 = pending.sha256,
                expectedSha256Source = pending.sha256Source,
                packageSize = pending.size,
                sourceLabel = pending.sourceLabel,
                sourceNotice = pending.sourceNotice,
                attemptId = pending.attemptId,
            )
            val resumed = pending.resumeOffset > 0L
            val file = if (resumed) {
                assembleResumedApk(app, pending)
            } else {
                resolveDownloadedFile(app, pending)
            }
            if (file == null || !file.isFile || file.length() <= 0L) {
                val message = if (resumed) {
                    "断点续传合并失败：安装包不完整或大小不符，请重试下载"
                } else {
                    "未找到已下载的安装包，请重试下载"
                }
                flow(app).handleDownloadOrVerifyFailure(
                    message,
                    pending.version,
                    pending.sha256,
                    expectedAttemptId = pending.attemptId,
                    expectedDownloadId = pending.downloadId,
                )
                return
            }
            val problem = verifyFile(app, pending, file)
            if (problem != null) {
                flow(app).handleDownloadOrVerifyFailure(
                    problem,
                    pending.version,
                    pending.sha256,
                    expectedAttemptId = pending.attemptId,
                    expectedDownloadId = pending.downloadId,
                )
                return
            }
            val ready = markVerified(app, pending, file) ?: return
            publishReady(ready, file, "下载完成并通过校验，点击「立即安装」继续")
            if (allowAutoInstall) install(app)
        } finally {
            verifying.set(false)
        }
    }

    private fun verifyFile(app: Context, pending: PendingApkUpdate, file: File): String? = verifyFileGuarded {
        val length = file.length()
        if (pending.size > 0L && length != pending.size) {
            "安装包大小与 Release 记录不一致（$length ≠ ${pending.size} 字节），请重试下载"
        } else if (!UpdateMultiSourcePolicy.isValidExpectedSha256(pending.sha256)) {
            "安装包缺少有效的 SHA-256 校验值（需 Release .sha256 或内置校验清单），已拒绝安装"
        } else if (!sha256File(file).equals(pending.sha256, ignoreCase = true)) {
            "安装包 SHA-256 校验失败，请重试下载"
        } else {
            verifyApk(app, file)
        }
    }

    private fun markVerified(app: Context, pending: PendingApkUpdate, file: File): PendingApkUpdate? {
        val verified = pending.copy(
            apkPath = file.absolutePath,
            ready = true,
            verifiedSize = file.length(),
            verifiedMtime = file.lastModified(),
            verifiedSha = pending.sha256,
            resumeOffset = 0L,
            resumeBasePath = "",
            resumePartPath = "",
            resumeSourceUrl = "",
            sourceNotice = "",
        )
        if (!writeRecord(app, verified)) {
            fail(app, "无法保存校验记录，请重试", verified.version, verified.sha256)
            return null
        }
        return verified
    }

    private fun isVerifiedCacheValid(record: PendingApkUpdate, file: File): Boolean {
        if (!record.ready || !file.isFile) return false
        if (record.apkPath.isBlank()) return false
        if (File(record.apkPath).absolutePath != file.absolutePath) return false
        if (record.verifiedSize <= 0L || record.verifiedSize != file.length()) return false
        if (record.verifiedMtime <= 0L || record.verifiedMtime != file.lastModified()) return false
        if (!UpdateMultiSourcePolicy.isValidExpectedSha256(record.sha256)) return false
        if (!record.verifiedSha.equals(record.sha256, ignoreCase = true)) return false
        return true
    }

    private fun publishReady(record: PendingApkUpdate, file: File, message: String = "安装包已下载并通过校验，点击「立即安装」继续") {
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.READY,
            version = record.version,
            message = message,
            bytesDownloaded = file.length(),
            totalBytes = file.length(),
            downloadId = record.downloadId,
            apkPath = file.absolutePath,
            expectedSha256 = record.sha256,
            expectedSha256Source = record.sha256Source,
            packageSize = file.length(),
            sourceLabel = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
            attemptId = record.attemptId,
            deltaActive = record.deltaSynthesized || record.isDeltaPatch,
            deltaStageLabel = if (record.deltaSynthesized) DELTA_STAGE_INSTALL else "",
            deltaFallbackReason = record.deltaFallbackReason,
            deltaFullSize = record.fullSize,
            deltaLowMemoryDevice = record.deltaLowMemoryDevice,
        )
    }

    private fun launchVerifiedInstaller(app: Context, record: PendingApkUpdate, file: File) {
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.READY,
            version = record.version,
            message = "已打开系统安装器，请按系统提示确认安装 ${record.version}",
            bytesDownloaded = file.length(),
            totalBytes = file.length(),
            downloadId = record.downloadId,
            apkPath = file.absolutePath,
            expectedSha256 = record.sha256,
            expectedSha256Source = record.sha256Source,
            packageSize = file.length(),
            sourceLabel = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
            attemptId = record.attemptId,
            deltaActive = record.deltaSynthesized || record.isDeltaPatch,
            deltaStageLabel = if (record.deltaSynthesized) DELTA_STAGE_INSTALL else "",
            deltaFallbackReason = record.deltaFallbackReason,
            deltaFullSize = record.fullSize,
            deltaLowMemoryDevice = record.deltaLowMemoryDevice,
        )
        Handler(Looper.getMainLooper()).post {
            val opened = runCatching {
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    .apply { clipData = ClipData.newRawUri("伴星更新", uri) }
                app.startActivity(intent)
            }.isSuccess
            if (!opened) {
                _state.update {
                    if (it.version == record.version && it.attemptId == record.attemptId) it.copy(
                        phase = ApkUpdatePhase.FAILED,
                        message = "无法打开系统安装器，请前往 GitHub 手动下载",
                        error = "无法打开系统安装器，请前往 GitHub 手动下载",
                    ) else it
                }
            }
        }
    }

    private fun handleFailure(app: Context, pending: PendingApkUpdate, reason: Int) {
        flow(app).handleDownloadOrVerifyFailure(
            downloadFailureMessage(reason),
            pending.version,
            pending.sha256,
            allowMirrorRetry = reason != DownloadManager.ERROR_INSUFFICIENT_SPACE,
            expectedAttemptId = pending.attemptId,
            expectedDownloadId = pending.downloadId,
        )
    }

    /**
     * Incremental update tail: verify the downloaded patch, reconstruct the target APK from the
     * installed base APK with a bounded-memory streaming codec, verify the reconstructed APK with
     * the existing package/version/signature/SHA checks, then reuse the normal READY/install path.
     * Any failure discards temp files and converts the record to a full-APK fallback download.
     */
    private fun startDeltaVerification(app: Context, pending: PendingApkUpdate, allowAutoInstall: Boolean) {
        if (!deltaWorkRunning.compareAndSet(false, true)) return
        deltaApplyCancelled = false
        deltaWorkJob = scope.launch(Dispatchers.IO) {
            val finalName = safeFileName(pending.fullName, pending.version)
            val finalFile = File(downloadDir(app), finalName)
            val tempFile = File(downloadDir(app), "$finalName.delta.tmp")
            var keepOutput = false
            try {
                if (!isCurrentPending(app, pending) || deltaApplyCancelled) return@launch
                _state.value = ApkUpdateState(
                    phase = ApkUpdatePhase.VERIFYING,
                    version = pending.version,
                    message = "正在校验增量补丁…",
                    bytesDownloaded = pending.size,
                    totalBytes = pending.size,
                    downloadId = pending.downloadId,
                    apkPath = pending.apkPath,
                    expectedSha256 = pending.deltaTargetSha256,
                    expectedSha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
                    packageSize = pending.fullSize,
                    sourceLabel = pending.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                    sourceNotice = pending.sourceNotice,
                    attemptId = pending.attemptId,
                    deltaActive = true,
                    deltaStageLabel = DELTA_STAGE_VERIFY,
                    deltaPatchSize = pending.size,
                    deltaFullSize = pending.fullSize,
                    deltaLowMemoryDevice = pending.deltaLowMemoryDevice,
                )
                val patchFile = if (pending.resumeOffset > 0L) {
                    assembleResumedApk(app, pending)
                } else {
                    resolveDownloadedFile(app, pending)
                }
                if (patchFile == null || !patchFile.isFile || patchFile.length() <= 0L) {
                    handleDeltaFailure(app, pending, "补丁文件缺失或损坏，正在回退完整更新")
                    return@launch
                }
                if (pending.size > 0L && patchFile.length() != pending.size) {
                    handleDeltaFailure(app, pending, "补丁大小与清单不一致，正在回退完整更新")
                    return@launch
                }
                if (!UpdateMultiSourcePolicy.isValidExpectedSha256(pending.sha256) ||
                    !sha256File(patchFile).equals(pending.sha256, ignoreCase = true)
                ) {
                    handleDeltaFailure(app, pending, "补丁 SHA-256 校验失败，正在回退完整更新")
                    return@launch
                }
                if (!UpdateMultiSourcePolicy.isValidExpectedSha256(pending.deltaTargetSha256) ||
                    pending.fullUrl.isBlank() || pending.fullName.isBlank() || pending.fullSize <= 0L
                ) {
                    handleDeltaFailure(app, pending, "增量补丁元数据不完整，正在回退完整更新")
                    return@launch
                }
                val baseApk = installedApkFile(app)?.takeIf { it.isFile && it.length() > 0L }
                if (baseApk == null) {
                    handleDeltaFailure(app, pending, "已安装的基础安装包不可用，正在回退完整更新")
                    return@launch
                }
                val patchHeader = runCatching { DeltaPatchCodec.readHeader(patchFile) }.getOrNull()
                if (patchHeader == null) {
                    handleDeltaFailure(app, pending, "补丁头损坏或格式非法，正在回退完整更新")
                    return@launch
                }
                if (patchHeader.baseSize != baseApk.length() ||
                    patchHeader.targetSize != pending.fullSize ||
                    !patchHeader.targetSha256.equals(pending.deltaTargetSha256, ignoreCase = true)
                ) {
                    handleDeltaFailure(app, pending, "补丁头目标大小或 SHA-256 与清单不一致，正在回退完整更新")
                    return@launch
                }
                if (deltaApplyCancelled || !isCurrentPending(app, pending)) return@launch
                runCatching { if (tempFile.exists()) tempFile.delete() }
                _state.update { state ->
                    if (state.version == pending.version && state.attemptId == pending.attemptId) state.copy(
                        phase = ApkUpdatePhase.VERIFYING,
                        message = "正在用补丁合成新安装包…",
                        bytesDownloaded = 0L,
                        totalBytes = pending.fullSize.coerceAtLeast(0L),
                        deltaActive = true,
                        deltaStageLabel = DELTA_STAGE_APPLY,
                        deltaPatchSize = pending.size,
                        deltaFullSize = pending.fullSize,
                        deltaLowMemoryDevice = pending.deltaLowMemoryDevice,
                        expectedSha256 = pending.deltaTargetSha256,
                        expectedSha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
                    ) else state
                }
                var lastProgressNanos = 0L
                val applyResult = DeltaPatchCodec.applyPatch(
                    baseFile = baseApk,
                    patchFile = patchFile,
                    outputFile = tempFile,
                    onProgress = { done, total ->
                        val now = System.nanoTime()
                        if (done == total || now - lastProgressNanos >= 200_000_000L) {
                            lastProgressNanos = now
                            _state.update { state ->
                                if (state.version == pending.version && state.attemptId == pending.attemptId) state.copy(
                                    phase = ApkUpdatePhase.VERIFYING,
                                    deltaActive = true,
                                    deltaStageLabel = DELTA_STAGE_APPLY,
                                    bytesDownloaded = done,
                                    totalBytes = total,
                                ) else state
                            }
                        }
                    },
                    isCancelled = { deltaApplyCancelled || !isCurrentPending(app, pending) },
                    expectedTargetSize = pending.fullSize,
                    expectedTargetSha256 = pending.deltaTargetSha256,
                )
                if (deltaApplyCancelled || !isCurrentPending(app, pending)) return@launch
                if (!applyResult.targetSha256.equals(pending.deltaTargetSha256, ignoreCase = true)) {
                    handleDeltaFailure(app, pending, "合成安装包 SHA-256 校验失败，正在回退完整更新")
                    return@launch
                }
                runCatching { if (finalFile.exists()) finalFile.delete() }
                val moved = tempFile.renameTo(finalFile)
                if (!moved) {
                    runCatching { tempFile.copyTo(finalFile, overwrite = true) }
                    runCatching { tempFile.delete() }
                }
                if (!finalFile.isFile || finalFile.length() != pending.fullSize) {
                    runCatching { finalFile.delete() }
                    handleDeltaFailure(app, pending, "合成安装包写入不完整，正在回退完整更新")
                    return@launch
                }
                _state.update { state ->
                    if (state.version == pending.version && state.attemptId == pending.attemptId) state.copy(
                        phase = ApkUpdatePhase.VERIFYING,
                        message = "正在校验合成安装包的 SHA-256、包名、版本与签名…",
                        bytesDownloaded = finalFile.length(),
                        totalBytes = finalFile.length(),
                        expectedSha256 = pending.deltaTargetSha256,
                        expectedSha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
                        deltaActive = true,
                        deltaStageLabel = DELTA_STAGE_VERIFY,
                        deltaLowMemoryDevice = pending.deltaLowMemoryDevice,
                    ) else state
                }
                val fullPending = pending.copy(
                    downloadKind = DOWNLOAD_KIND_APK,
                    url = pending.fullUrl,
                    name = finalName,
                    size = pending.fullSize.coerceAtLeast(0L),
                    sha256 = pending.deltaTargetSha256,
                    sha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
                    downloadId = -1L,
                    apkPath = finalFile.absolutePath,
                    ready = false,
                    verifiedSize = 0L,
                    verifiedMtime = 0L,
                    verifiedSha = "",
                    selectedUrl = "",
                    sourceKind = UpdateDownloadSourceKind.DIRECT.id,
                    sourceLabel = "增量合成（补丁下载 ${formatBytes(pending.size)}）",
                    sources = emptyList(),
                    failedSourceUrls = emptyList(),
                    resumeOffset = 0L,
                    resumeBasePath = "",
                    resumePartPath = "",
                    resumeSourceUrl = "",
                    sourceNotice = "",
                    deltaFallbackReason = "",
                    deltaFallbackDone = true,
                    deltaSynthesized = true,
                )
                val problem = verifyFile(app, fullPending, finalFile)
                if (problem != null) {
                    runCatching { finalFile.delete() }
                    handleDeltaFailure(app, pending, "增量合成安装包校验失败：$problem，正在回退完整更新")
                    return@launch
                }
                if (!isCurrentPending(app, pending)) {
                    runCatching { finalFile.delete() }
                    return@launch
                }
                keepOutput = true
                removeDownloadTask(app, pending.downloadId)
                deletePatchDownloadArtifacts(app, pending)
                val verified = markVerified(app, fullPending, finalFile)
                if (verified == null) {
                    runCatching { finalFile.delete() }
                    return@launch
                }
                val readyMessage = if (allowAutoInstall) {
                    "增量合成安装包已通过校验，正在打开系统安装器…"
                } else {
                    "增量合成安装包已通过校验，点击「立即安装」继续"
                }
                publishReady(verified, finalFile, readyMessage)
                if (allowAutoInstall) install(app)
            } catch (cancelled: CancellationException) {
                runCatching { if (tempFile.exists()) tempFile.delete() }
            } catch (cancelled: DeltaPatchCancelledException) {
                runCatching { if (tempFile.exists()) tempFile.delete() }
            } catch (failure: Throwable) {
                runCatching { if (tempFile.exists()) tempFile.delete() }
                if (!keepOutput) runCatching { if (finalFile.exists()) finalFile.delete() }
                if (!deltaApplyCancelled) {
                    handleDeltaFailure(
                        app,
                        pending,
                        "补丁合成失败：${failure.message ?: failure.javaClass.simpleName}，正在回退完整更新",
                    )
                }
            } finally {
                deltaWorkRunning.set(false)
                deltaWorkJob = null
            }
        }
    }

    private fun handleDeltaFailure(app: Context, pending: PendingApkUpdate, message: String) {
        flow(app).handleDownloadOrVerifyFailure(
            message,
            pending.version,
            pending.sha256,
            allowMirrorRetry = false,
            expectedAttemptId = pending.attemptId,
            expectedDownloadId = pending.downloadId,
        )
    }

    private fun installedApkFile(app: Context): File? = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        info.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let(::File)
    }.getOrNull()

    private fun isLowMemoryDevice(app: Context): Boolean = runCatching {
        val manager = app.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        DeltaUpdatePolicy.isLowMemoryDevice(manager?.isLowRamDevice == true, info.totalMem)
    }.getOrDefault(false)

    /** True when a delta patch download/synthesis record is still resumable for the target version. */
    fun hasPendingDeltaUpdate(context: Context): Boolean = runCatching {
        val app = context.applicationContext
        val record = readRecord(app) ?: return false
        if (!CompanionVersion.isNewer(record.version, BuildConfig.VERSION_NAME)) return false
        record.isDeltaPatch || record.deltaSynthesized
    }.getOrDefault(false)

    private fun safePatchFileName(raw: String, version: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val safe = base.replace(Regex("[^A-Za-z0-9._+-]"), "_")
        return if (safe.isNotBlank() && !safe.contains("..")) safe
        else "BanXing-${version.replace(Regex("[^A-Za-z0-9._+-]"), "_")}-delta.astp"
    }

    private fun deletePatchDownloadArtifacts(app: Context, record: PendingApkUpdate) {
        val dir = downloadDir(app)
        val files = listOfNotNull(
            record.apkPath.takeIf { it.isNotBlank() }?.let(::File),
            record.resumeBasePath.takeIf { it.isNotBlank() }?.let(::File),
            record.resumePartPath.takeIf { it.isNotBlank() }?.let(::File),
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it) },
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it + ".resume") },
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it + ".assemble") },
            deltaTempFile(app, record),
        ).distinctBy { it.absolutePath }
        files.forEach { file -> runCatching { if (file.exists()) file.delete() } }
    }

    private fun deltaTempFile(app: Context, record: PendingApkUpdate?): File? {
        if (record == null) return null
        val baseName = record.fullName.ifBlank { record.name }.takeIf { it.isNotBlank() } ?: return null
        return File(downloadDir(app), "$baseName.delta.tmp")
    }

    private fun fail(
        app: Context,
        message: String,
        version: String,
        sha256: String,
        deleteFile: File? = null,
        attemptId: String = "",
    ) {
        progressJob?.cancel()
        progressJob = null
        val record = readRecord(app)
        val state = _state.value
        val ids = listOfNotNull(
            state.downloadId.takeIf { it > 0L },
            record?.downloadId?.takeIf { it > 0L },
        ).distinct()
        ids.forEach { removeDownloadTask(app, it) }
        deletePendingArtifacts(app, record, deleteFile)
        clearRecord(app)
        _state.value = ApkUpdateState(
            phase = ApkUpdatePhase.FAILED,
            version = version,
            message = message,
            error = message,
            expectedSha256 = sha256,
            attemptId = attemptId.ifBlank { record?.attemptId ?: state.attemptId },
            deltaFallbackReason = record?.deltaFallbackReason.orEmpty(),
        )
    }

    private fun deletePendingArtifacts(app: Context, record: PendingApkUpdate?, extraFile: File? = null) {
        val state = _state.value
        val dir = downloadDir(app)
        val files = listOfNotNull(
            extraFile,
            record?.apkPath?.takeIf { it.isNotBlank() }?.let(::File),
            state.apkPath.takeIf { it.isNotBlank() }?.let(::File),
            record?.resumeBasePath?.takeIf { it.isNotBlank() }?.let(::File),
            record?.resumePartPath?.takeIf { it.isNotBlank() }?.let(::File),
            record?.name?.takeIf { it.isNotBlank() }?.let { File(downloadDir(app), it) },
            record?.name?.takeIf { it.isNotBlank() }?.let { File(dir, it + ".resume") },
            record?.name?.takeIf { it.isNotBlank() }?.let { File(dir, it + ".assemble") },
            deltaTempFile(app, record),
            record?.fullName?.takeIf { it.isNotBlank() }?.let { File(dir, safeFileName(it, record.version)) },
        ).distinctBy { it.absolutePath }
        files.forEach { file -> runCatching { if (file.exists()) file.delete() } }
    }

    private fun cleanupRecord(app: Context, record: PendingApkUpdate?) {
        if (record != null) removeDownloadTask(app, record.downloadId)
        deletePendingArtifacts(app, record)
        clearRecord(app)
    }

    private fun discardDownload(app: Context, record: PendingApkUpdate) {
        removeDownloadTask(app, record.downloadId)
        val dir = downloadDir(app)
        val files = listOfNotNull(
            record.apkPath.takeIf { it.isNotBlank() }?.let(::File),
            record.resumeBasePath.takeIf { it.isNotBlank() }?.let(::File),
            record.resumePartPath.takeIf { it.isNotBlank() }?.let(::File),
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it) },
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it + ".resume") },
            record.name.takeIf { it.isNotBlank() }?.let { File(dir, it + ".assemble") },
            deltaTempFile(app, record),
            record.fullName.takeIf { it.isNotBlank() }?.let { File(dir, safeFileName(it, record.version)) },
        ).distinctBy { it.absolutePath }
        files.forEach { file -> runCatching { if (file.exists()) file.delete() } }
    }

    private fun removeDownloadTask(app: Context, id: Long) {
        if (id <= 0L) return
        runCatching { app.getSystemService(DownloadManager::class.java)?.remove(id) }
    }

    private fun isCurrentPending(app: Context, pending: PendingApkUpdate): Boolean {
        val record = readRecord(app) ?: return false
        return record.version == pending.version &&
            record.url == pending.url &&
            record.attemptId == pending.attemptId &&
            record.downloadId == pending.downloadId
    }

    private fun verifyApk(app: Context, file: File): String? {
        val manager = app.packageManager
        val archive = runCatching { manager.getPackageArchiveInfo(file.absolutePath, signingFlags()) }.getOrNull()
            ?: return "无法读取安装包信息，安装包可能已损坏"
        if (archive.packageName != EXPECTED_PACKAGE || archive.packageName != app.packageName) {
            return "安装包包名不匹配（${archive.packageName ?: "未知"}），已拒绝安装"
        }
        val installed = runCatching { manager.getPackageInfo(app.packageName, signingFlags()) }.getOrNull()
            ?: return "无法读取当前应用签名信息"
        val newCode = versionCodeOf(archive)
        val currentCode = versionCodeOf(installed).takeIf { it > 0L } ?: BuildConfig.VERSION_CODE.toLong()
        if (newCode <= currentCode) {
            return "安装包版本（$newCode）不高于当前版本（$currentCode），已拒绝安装"
        }
        val archiveSigners = signersOf(archive)
        val installedSigners = signersOf(installed)
        if (Build.VERSION.SDK_INT >= 28) {
            if (archiveSigners.isEmpty()) {
                return "无法读取安装包签名信息，已拒绝安装"
            }
            if (installedSigners.isEmpty() || archiveSigners != installedSigners) {
                return "安装包签名与当前应用不一致，已拒绝安装"
            }
        } else if (archiveSigners.isNotEmpty() && installedSigners.isNotEmpty() && archiveSigners != installedSigners) {
            return "安装包签名与当前应用不一致，已拒绝安装"
        }
        // API 26-27: GET_SIGNATURES 可能读不到 v2/v3-only APK 的 signer，跳过手动签名比对，交由系统安装器校验。
        return null
    }

    private fun resolveDownloadedFile(app: Context, pending: PendingApkUpdate): File? {
        val direct = pending.apkPath.takeIf { it.isNotBlank() }?.let(::File)
        if (direct != null && direct.isFile) return direct
        val localUri = query(app, pending.downloadId)?.localUri
        if (!localUri.isNullOrBlank()) {
            val parsed = Uri.parse(localUri)
            if (parsed.scheme == "file") {
                val fromUri = parsed.path?.let(::File)
                if (fromUri != null && fromUri.isFile) return fromUri
            }
        }
        val fallback = File(downloadDir(app), pending.name)
        return fallback.takeIf { it.isFile }
    }

    /**
     * A resumed DownloadManager request downloads only the Range remainder into a separate part
     * file; combine it with the validated local partial (or accept a full 200 response) before the
     * mandatory SHA-256/package/version/signature verification.
     */
    private fun assembleResumedApk(app: Context, pending: PendingApkUpdate): File? {
        val target = File(downloadDir(app), pending.name)
        val base = pending.resumeBasePath.takeIf { it.isNotBlank() }?.let(::File) ?: target
        val part = pending.resumePartPath.takeIf { it.isNotBlank() }?.let(::File)
            ?: resolveDownloadedFile(app, pending)
        if (!base.isFile || part == null || !part.isFile) return null
        val layout = UpdateMultiSourcePolicy.classifyResumeFiles(base.length(), part.length(), pending.size)
        return when (layout) {
            UpdateResumeLayout.FULL_REMAINDER -> {
                val copied = runCatching {
                    if (part.absolutePath != target.absolutePath) {
                        val tmp = File(target.parentFile, target.name + ".assemble")
                        tmp.delete()
                        part.copyTo(tmp, overwrite = true)
                        if (target.exists()) target.delete()
                        if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                }.isSuccess
                if (!copied) return null
                if (part.absolutePath != target.absolutePath) runCatching { part.delete() }
                if (base.absolutePath != target.absolutePath) runCatching { base.delete() }
                target.takeIf { it.isFile && it.length() > 0L }
            }
            UpdateResumeLayout.APPEND_TO_BASE -> {
                val tmp = File(target.parentFile, target.name + ".assemble")
                val combined = runCatching {
                    tmp.delete()
                    tmp.outputStream().use { out ->
                        base.inputStream().use { it.copyTo(out) }
                        part.inputStream().use { it.copyTo(out) }
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }.isSuccess
                if (!combined) {
                    runCatching { tmp.delete() }
                    return null
                }
                if (part.absolutePath != target.absolutePath) runCatching { part.delete() }
                if (base.absolutePath != target.absolutePath) runCatching { base.delete() }
                target.takeIf { it.isFile && it.length() > 0L }
            }
            UpdateResumeLayout.INVALID -> null
        }
    }

    private fun query(app: Context, id: Long): DownloadSnapshot? {
        if (id <= 0L) return null
        val manager = app.getSystemService(DownloadManager::class.java) ?: return null
        return runCatching {
            manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
                if (!cursor.moveToFirst()) return null
                DownloadSnapshot(
                    status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                    bytes = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                    total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                    reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
                    localUri = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)),
                )
            }
        }.getOrNull()
    }

    private fun downloadDir(app: Context): File =
        app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(app.filesDir, "updates")

    private fun canRequestPackageInstalls(app: Context): Boolean =
        runCatching { app.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    private fun isAppForeground(app: Context): Boolean {
        if (AppVisibility.visible.value) return true
        return runCatching {
            val manager = app.getSystemService(ActivityManager::class.java) ?: return false
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        }.getOrDefault(false)
    }

    private fun downloadFailureMessage(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "下载失败：设备存储空间不足"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "下载失败：网络传输中断或出错（HTTP 数据错误）"
        DownloadManager.ERROR_FILE_ERROR -> "下载失败：无法写入下载文件"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "下载失败：重定向次数过多"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "下载失败：设备存储不可用"
        DownloadManager.ERROR_CANNOT_RESUME -> "下载失败：无法继续上次下载，请重试"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "下载失败：目标文件已存在"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "下载失败：服务器返回未处理的 HTTP 状态码"
        else -> "下载失败（错误码 $reason），请检查网络后重试"
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signersOf(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners ?: info.signingInfo?.signingCertificateHistory
        } else {
            info.signatures
        }
        return signatures?.map { UpdateTrust.sha256(it.toByteArray()) }?.toSet().orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun safeFileName(raw: String, version: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val safe = base.replace(Regex("[^A-Za-z0-9._+-]"), "_")
        return if (safe.endsWith(".apk", ignoreCase = true) && safe.length > 4) safe
        else "BanXing-${version.replace(Regex("[^A-Za-z0-9._+-]"), "_")}-arm64-v8a.apk"
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "未知大小"
        val mib = bytes / (1024.0 * 1024.0)
        return if (mib >= 1024.0) String.format(java.util.Locale.US, "%.2f GB", mib / 1024.0)
        else String.format(java.util.Locale.US, "%.1f MB", mib)
    }

    fun formatSpeed(bytesPerSec: Long): String =
        UpdateDownloadBackgroundPolicy.formatSpeed(bytesPerSec)

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun settingsPrefs(app: Context) = app.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)

    private fun encodeSources(sources: List<UpdateDownloadCandidate>): String =
        JSONArray().apply {
            sources.forEach { source ->
                put(
                    JSONObject()
                        .put("url", source.url)
                        .put("kind", source.kind.id)
                        .put("host", source.mirrorHost)
                        .put("label", source.label),
                )
            }
        }.toString()

    private fun decodeSources(raw: String?): List<UpdateDownloadCandidate> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val url = item.optString("url").trim()
                if (url.isBlank()) return@mapNotNull null
                val kind = UpdateDownloadSourceKind.values()
                    .firstOrNull { it.id == item.optString("kind") } ?: UpdateDownloadSourceKind.DIRECT
                UpdateDownloadCandidate(
                    url = url,
                    kind = kind,
                    mirrorHost = item.optString("host").orEmpty(),
                    label = item.optString("label").takeIf { it.isNotBlank() } ?: kind.label,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeStringList(values: List<String>): String =
        JSONArray().apply { values.forEach { put(it) } }.toString()

    private fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).trim().takeIf { it.isNotBlank() }
            }.distinct()
        }.getOrDefault(emptyList())
    }

    private fun readRecord(app: Context): PendingApkUpdate? {
        val p = prefs(app)
        val version = p.getString(KEY_VERSION, null)?.takeIf { it.isNotBlank() } ?: return null
        return PendingApkUpdate(
            version = version,
            url = p.getString(KEY_URL, "").orEmpty(),
            name = p.getString(KEY_NAME, "").orEmpty(),
            size = p.getLong(KEY_SIZE, 0L),
            sha256 = p.getString(KEY_SHA256, "").orEmpty(),
            downloadId = p.getLong(KEY_DOWNLOAD_ID, -1L),
            apkPath = p.getString(KEY_APK_PATH, "").orEmpty(),
            ready = p.getBoolean(KEY_READY, false),
            verifiedSize = p.getLong(KEY_VERIFIED_SIZE, 0L),
            verifiedMtime = p.getLong(KEY_VERIFIED_MTIME, 0L),
            verifiedSha = p.getString(KEY_VERIFIED_SHA, "").orEmpty(),
            selectedUrl = p.getString(KEY_SELECTED_URL, "").orEmpty(),
            sourceKind = p.getString(KEY_SOURCE_KIND, UpdateDownloadSourceKind.DIRECT.id)
                ?: UpdateDownloadSourceKind.DIRECT.id,
            sourceLabel = p.getString(KEY_SOURCE_LABEL, "").orEmpty(),
            mirrorRetryDone = p.getBoolean(KEY_MIRROR_RETRY_DONE, false),
            lastSpeedBytesPerSec = p.getLong(KEY_LAST_SPEED, 0L),
            attemptId = p.getString(KEY_ATTEMPT_ID, "").orEmpty(),
            sources = decodeSources(p.getString(KEY_SOURCES, "")),
            failedSourceUrls = decodeStringList(p.getString(KEY_FAILED_SOURCE_URLS, "")),
            sha256Source = p.getString(KEY_SHA256_SOURCE, "").orEmpty(),
            resumeOffset = p.getLong(KEY_RESUME_OFFSET, 0L),
            resumeBasePath = p.getString(KEY_RESUME_BASE_PATH, "").orEmpty(),
            resumePartPath = p.getString(KEY_RESUME_PART_PATH, "").orEmpty(),
            resumeSourceUrl = p.getString(KEY_RESUME_SOURCE_URL, "").orEmpty(),
            sourceNotice = p.getString(KEY_SOURCE_NOTICE, "").orEmpty(),
            downloadKind = p.getString(KEY_DOWNLOAD_KIND, DOWNLOAD_KIND_APK).orEmpty().ifBlank { DOWNLOAD_KIND_APK },
            fullUrl = p.getString(KEY_FULL_URL, "").orEmpty(),
            fullName = p.getString(KEY_FULL_NAME, "").orEmpty(),
            fullSize = p.getLong(KEY_FULL_SIZE, 0L),
            deltaBaseVersion = p.getString(KEY_DELTA_BASE_VERSION, "").orEmpty(),
            deltaTargetSha256 = p.getString(KEY_DELTA_TARGET_SHA256, "").orEmpty(),
            deltaFallbackReason = p.getString(KEY_DELTA_FALLBACK_REASON, "").orEmpty(),
            deltaFallbackDone = p.getBoolean(KEY_DELTA_FALLBACK_DONE, false),
            deltaSynthesized = p.getBoolean(KEY_DELTA_SYNTHESIZED, false),
            deltaLowMemoryDevice = p.getBoolean(KEY_DELTA_LOW_MEMORY_DEVICE, false),
        )
    }

    private fun writeRecord(app: Context, record: PendingApkUpdate): Boolean {
        val committed = prefs(app).edit()
            .putString(KEY_VERSION, record.version)
            .putString(KEY_URL, record.url)
            .putString(KEY_NAME, record.name)
            .putLong(KEY_SIZE, record.size)
            .putString(KEY_SHA256, record.sha256)
            .putLong(KEY_DOWNLOAD_ID, record.downloadId)
            .putString(KEY_APK_PATH, record.apkPath)
            .putBoolean(KEY_READY, record.ready)
            .putLong(KEY_VERIFIED_SIZE, record.verifiedSize)
            .putLong(KEY_VERIFIED_MTIME, record.verifiedMtime)
            .putString(KEY_VERIFIED_SHA, record.verifiedSha)
            .putString(KEY_SELECTED_URL, record.selectedUrl)
            .putString(KEY_SOURCE_KIND, record.sourceKind)
            .putString(KEY_SOURCE_LABEL, record.sourceLabel)
            .putBoolean(KEY_MIRROR_RETRY_DONE, record.mirrorRetryDone)
            .putLong(KEY_LAST_SPEED, record.lastSpeedBytesPerSec)
            .putString(KEY_ATTEMPT_ID, record.attemptId)
            .putString(KEY_SOURCES, encodeSources(record.sources))
            .putString(KEY_FAILED_SOURCE_URLS, encodeStringList(record.failedSourceUrls))
            .putString(KEY_SHA256_SOURCE, record.sha256Source)
            .putLong(KEY_RESUME_OFFSET, record.resumeOffset)
            .putString(KEY_RESUME_BASE_PATH, record.resumeBasePath)
            .putString(KEY_RESUME_PART_PATH, record.resumePartPath)
            .putString(KEY_RESUME_SOURCE_URL, record.resumeSourceUrl)
            .putString(KEY_SOURCE_NOTICE, record.sourceNotice)
            .putString(KEY_DOWNLOAD_KIND, record.downloadKind)
            .putString(KEY_FULL_URL, record.fullUrl)
            .putString(KEY_FULL_NAME, record.fullName)
            .putLong(KEY_FULL_SIZE, record.fullSize)
            .putString(KEY_DELTA_BASE_VERSION, record.deltaBaseVersion)
            .putString(KEY_DELTA_TARGET_SHA256, record.deltaTargetSha256)
            .putString(KEY_DELTA_FALLBACK_REASON, record.deltaFallbackReason)
            .putBoolean(KEY_DELTA_FALLBACK_DONE, record.deltaFallbackDone)
            .putBoolean(KEY_DELTA_SYNTHESIZED, record.deltaSynthesized)
            .putBoolean(KEY_DELTA_LOW_MEMORY_DEVICE, record.deltaLowMemoryDevice)
            .commit()
        if (!committed) return false
        val saved = readRecord(app) ?: return false
        return pendingRecordMatches(record, saved)
    }

    private fun clearRecord(app: Context) {
        prefs(app).edit().clear().commit()
    }
}

internal fun verifyFileGuarded(block: () -> String?): String? = try {
    block()
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (t: Throwable) {
    "校验安装包失败：${t.message ?: t.javaClass.simpleName}，请重试下载"
}

internal fun pendingRecordMatches(expected: PendingApkUpdate, saved: PendingApkUpdate): Boolean =
    saved.version == expected.version &&
        saved.url == expected.url &&
        saved.name == expected.name &&
        saved.size == expected.size &&
        saved.sha256 == expected.sha256 &&
        saved.downloadId == expected.downloadId &&
        saved.apkPath == expected.apkPath &&
        saved.ready == expected.ready &&
        saved.verifiedSize == expected.verifiedSize &&
        saved.verifiedMtime == expected.verifiedMtime &&
        saved.verifiedSha == expected.verifiedSha &&
        saved.lastSpeedBytesPerSec == expected.lastSpeedBytesPerSec &&
        saved.selectedUrl == expected.selectedUrl &&
        saved.sourceKind == expected.sourceKind &&
        saved.sourceLabel == expected.sourceLabel &&
        saved.mirrorRetryDone == expected.mirrorRetryDone &&
        saved.attemptId == expected.attemptId &&
        saved.sources == expected.sources &&
        saved.failedSourceUrls == expected.failedSourceUrls &&
        saved.sha256Source == expected.sha256Source &&
        saved.resumeOffset == expected.resumeOffset &&
        saved.resumeBasePath == expected.resumeBasePath &&
        saved.resumePartPath == expected.resumePartPath &&
        saved.resumeSourceUrl == expected.resumeSourceUrl &&
        saved.sourceNotice == expected.sourceNotice &&
        saved.downloadKind == expected.downloadKind &&
        saved.fullUrl == expected.fullUrl &&
        saved.fullName == expected.fullName &&
        saved.fullSize == expected.fullSize &&
        saved.deltaBaseVersion == expected.deltaBaseVersion &&
        saved.deltaTargetSha256 == expected.deltaTargetSha256 &&
        saved.deltaFallbackReason == expected.deltaFallbackReason &&
        saved.deltaFallbackDone == expected.deltaFallbackDone &&
        saved.deltaSynthesized == expected.deltaSynthesized &&
        saved.deltaLowMemoryDevice == expected.deltaLowMemoryDevice
