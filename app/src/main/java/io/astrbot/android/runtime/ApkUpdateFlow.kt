package io.astrbot.android.runtime

import io.astrbot.android.core.DeltaUpdatePolicy
import io.astrbot.android.core.UpdateDownloadAccelerationPolicy
import io.astrbot.android.core.UpdateDownloadCandidate
import io.astrbot.android.core.UpdateDownloadSourceKind
import io.astrbot.android.core.UpdateMultiSourcePolicy
import io.astrbot.android.core.UpdateResumeMode
import io.astrbot.android.core.UpdateResumePlan

internal const val DEFAULT_MIRROR_RETRY_MESSAGE = "镜像源下载或校验失败，正在改用 GitHub 直连重试…"
internal const val DOWNLOAD_KIND_APK = "apk"
internal const val DOWNLOAD_KIND_PATCH = "patch"

internal data class PendingApkUpdate(
    val version: String,
    val url: String,
    val name: String,
    val size: Long,
    val sha256: String,
    val downloadId: Long = -1L,
    val apkPath: String = "",
    val ready: Boolean = false,
    val verifiedSize: Long = 0L,
    val verifiedMtime: Long = 0L,
    val verifiedSha: String = "",
    val selectedUrl: String = "",
    val sourceKind: String = UpdateDownloadSourceKind.DIRECT.id,
    val sourceLabel: String = "",
    val mirrorRetryDone: Boolean = false,
    val lastSpeedBytesPerSec: Long = 0L,
    val attemptId: String = "",
    val sources: List<UpdateDownloadCandidate> = emptyList(),
    val failedSourceUrls: List<String> = emptyList(),
    val sha256Source: String = "",
    val resumeOffset: Long = 0L,
    val resumeBasePath: String = "",
    val resumePartPath: String = "",
    val resumeSourceUrl: String = "",
    val sourceNotice: String = "",
    val downloadKind: String = DOWNLOAD_KIND_APK,
    val fullUrl: String = "",
    val fullName: String = "",
    val fullSize: Long = 0L,
    val deltaBaseVersion: String = "",
    val deltaTargetSha256: String = "",
    val deltaFallbackReason: String = "",
    val deltaFallbackDone: Boolean = false,
    val deltaSynthesized: Boolean = false,
    val deltaLowMemoryDevice: Boolean = false,
)

internal val PendingApkUpdate.isDeltaPatch: Boolean
    get() = downloadKind == DOWNLOAD_KIND_PATCH

private fun legacyCandidate(record: PendingApkUpdate): UpdateDownloadCandidate {
    val directUrl = record.url.trim()
    val selected = record.selectedUrl.trim().ifBlank { directUrl }
    val kind = UpdateDownloadSourceKind.values().firstOrNull { it.id == record.sourceKind } ?: UpdateDownloadSourceKind.DIRECT
    val label = record.sourceLabel.ifBlank {
        if (kind == UpdateDownloadSourceKind.MIRROR) UpdateDownloadSourceKind.MIRROR.label else UpdateDownloadSourceKind.DIRECT.label
    }
    val host = if (kind == UpdateDownloadSourceKind.MIRROR) {
        runCatching { java.net.URI(selected).host }.getOrNull().orEmpty()
    } else ""
    return UpdateDownloadCandidate(selected, kind, host, label)
}

/** Effective ordered sources for both new multi-source records and legacy single-source records. */
internal fun pendingSources(record: PendingApkUpdate): List<UpdateDownloadCandidate> {
    if (record.sources.isNotEmpty()) return record.sources
    val directUrl = record.url.trim()
    val direct = UpdateDownloadCandidate(directUrl, UpdateDownloadSourceKind.DIRECT, label = UpdateDownloadSourceKind.DIRECT.label)
    val current = legacyCandidate(record)
    val result = mutableListOf<UpdateDownloadCandidate>()
    if (current.url.isNotBlank()) result += current
    if (current.kind == UpdateDownloadSourceKind.MIRROR && !record.mirrorRetryDone &&
        directUrl.isNotBlank() && directUrl != current.url
    ) {
        result += direct
    }
    return result.ifEmpty { listOf(direct) }
}

internal fun pendingCurrentUrl(record: PendingApkUpdate): String =
    record.selectedUrl.ifBlank { record.url }.trim()

internal fun pendingHasNextSource(record: PendingApkUpdate): Boolean {
    val failed = UpdateMultiSourcePolicy.failedAfter(record.failedSourceUrls, pendingCurrentUrl(record))
    return UpdateMultiSourcePolicy.nextSource(pendingSources(record), failed) != null
}

/**
 * Coordinates pending-update persistence, permission-return continuation and process-recovery
 * decisions. Android side effects are injected as callbacks so the exact production flow can be
 * exercised by JVM behavior tests.
 */
internal class ApkUpdateFlow(
    private val readRecord: () -> PendingApkUpdate?,
    private val writeRecord: (PendingApkUpdate) -> Boolean,
    private val canInstall: () -> Boolean,
    private val isNewerVersion: (String) -> Boolean,
    private val isReadyStateApkPresent: (ApkUpdateState) -> Boolean,
    private val isReadyValid: (PendingApkUpdate) -> Boolean,
    private val apkExists: (PendingApkUpdate) -> Boolean,
    private val currentState: () -> ApkUpdateState,
    private val publish: (ApkUpdateState) -> Unit,
    private val enqueue: (PendingApkUpdate) -> Unit,
    private val query: (PendingApkUpdate, Boolean) -> Unit,
    private val verify: (PendingApkUpdate, Boolean) -> Unit,
    private val publishReady: (PendingApkUpdate, String) -> Unit,
    private val cleanup: (PendingApkUpdate?) -> Unit,
    private val fail: (String, String, String) -> Unit,
    private val nextPromptNonce: () -> Long,
    private val lock: Any = Any(),
    private val discard: (PendingApkUpdate) -> Unit = {},
    private val clearRecord: () -> Unit = {},
    private val newAttemptId: (PendingApkUpdate) -> String = { it.attemptId },
    private val partialBytes: (PendingApkUpdate) -> Long = { 0L },
    private val hasLiveTask: (PendingApkUpdate) -> Boolean = { it.downloadId > 0L },
    private val stopTask: (PendingApkUpdate) -> Unit = {},
) {
    companion object {
        const val PERMISSION_MESSAGE = "需要允许「伴星」安装未知应用，授权后将开始下载"
        const val PERMISSION_DENIED_MESSAGE = "尚未允许「伴星」安装未知应用，请前往系统设置授权"
        const val PERMISSION_MANUAL_PATH =
            "无法自动打开授权页。请手动前往：系统设置 → 应用/应用管理 → 伴星 → 安装未知应用 → 允许来自此来源；完成后返回本页会自动继续，或点击「继续下载」。"
    }

    private fun publishNeedPermission(record: PendingApkUpdate, prompt: Boolean, message: String) {
        val current = currentState()
        val nonce = if (prompt) nextPromptNonce() else current.permissionPromptNonce
        publish(
            ApkUpdateState(
                phase = ApkUpdatePhase.NEED_PERMISSION,
                version = record.version,
                message = message,
                totalBytes = record.size,
                downloadId = record.downloadId,
                apkPath = record.apkPath,
                expectedSha256 = record.sha256,
                packageSize = record.size,
                permissionGranted = false,
                permissionPromptNonce = nonce,
                permissionHint = "",
                sourceLabel = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                sourceNotice = record.sourceNotice,
                expectedSha256Source = record.sha256Source,
                attemptId = record.attemptId,
                deltaActive = record.isDeltaPatch,
                deltaStageLabel = if (record.isDeltaPatch) "下载补丁" else "",
                deltaFallbackReason = record.deltaFallbackReason,
                deltaPatchSize = if (record.isDeltaPatch) record.size else 0L,
                deltaFullSize = record.fullSize,
                deltaLowMemoryDevice = record.deltaLowMemoryDevice,
            ),
        )
    }

    private fun publishDispatched(record: PendingApkUpdate, phase: ApkUpdatePhase, message: String) {
        val label = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label }
        publish(
            ApkUpdateState(
                phase = phase,
                version = record.version,
                message = message,
                bytesDownloaded = record.resumeOffset.coerceAtLeast(0L),
                totalBytes = record.size,
                downloadId = record.downloadId,
                apkPath = record.apkPath,
                expectedSha256 = record.sha256,
                expectedSha256Source = record.sha256Source,
                packageSize = record.size,
                permissionGranted = true,
                permissionPromptNonce = currentState().permissionPromptNonce,
                permissionHint = "",
                sourceLabel = label,
                sourceNotice = record.sourceNotice,
                attemptId = record.attemptId,
                deltaActive = record.isDeltaPatch,
                deltaStageLabel = if (record.isDeltaPatch) "下载补丁" else "",
                deltaFallbackReason = record.deltaFallbackReason,
                deltaPatchSize = if (record.isDeltaPatch) record.size else 0L,
                deltaFullSize = record.fullSize,
                deltaLowMemoryDevice = record.deltaLowMemoryDevice,
            ),
        )
    }

    /** Actual file byte count when available; falls back to a persisted valid partial size for tests/legacy. */
    private fun partialOf(record: PendingApkUpdate): Long {
        val actual = partialBytes(record).coerceAtLeast(0L)
        if (actual > 0L) return actual
        return if (record.resumeOffset > 0L && apkExists(record)) record.resumeOffset.coerceAtLeast(0L) else 0L
    }

    private fun sameResumeSource(record: PendingApkUpdate): Boolean =
        record.resumeSourceUrl.isBlank() || record.resumeSourceUrl == pendingCurrentUrl(record)

    private fun resumeRecord(record: PendingApkUpdate, partial: Long): PendingApkUpdate {
        val plan = UpdateMultiSourcePolicy.resumePlan(
            existingDownloadId = -1L,
            existingTaskActive = false,
            sameSource = sameResumeSource(record),
            partialBytes = partial,
            expectedSize = record.size,
        )
        if (plan.mode != UpdateResumeMode.RANGE) {
            return record.copy(
                resumeOffset = 0L,
                resumeBasePath = "",
                resumePartPath = "",
                resumeSourceUrl = "",
                downloadId = -1L,
                ready = false,
                verifiedSize = 0L,
                verifiedMtime = 0L,
                verifiedSha = "",
            )
        }
        return record.copy(
            resumeOffset = plan.offsetBytes,
            resumeBasePath = record.resumeBasePath.ifBlank { record.apkPath },
            resumePartPath = "",
            resumeSourceUrl = pendingCurrentUrl(record),
            downloadId = -1L,
            ready = false,
            verifiedSize = 0L,
            verifiedMtime = 0L,
            verifiedSha = "",
        )
    }

    private fun dispatch(record: PendingApkUpdate, allowAutoInstall: Boolean) {
        when {
            record.downloadId > 0L -> {
                if (hasLiveTask(record)) query(record, allowAutoInstall)
                else recoverMissingTaskLocked(record, allowAutoInstall)
            }
            apkExists(record) -> {
                val partial = partialOf(record)
                val plan = UpdateMultiSourcePolicy.resumePlan(
                    existingDownloadId = -1L,
                    existingTaskActive = false,
                    sameSource = sameResumeSource(record),
                    partialBytes = partial,
                    expectedSize = record.size,
                )
                if (plan.mode == UpdateResumeMode.RANGE && pendingCurrentUrl(record).isNotBlank()) {
                    val resumed = resumeRecord(record, partial)
                    publishDispatched(resumed, ApkUpdatePhase.DOWNLOADING, "检测到未完成的安装包，正在断点续传…")
                    enqueue(resumed)
                } else {
                    publishDispatched(record, ApkUpdatePhase.VERIFYING, "正在校验安装包…")
                    verify(record, allowAutoInstall)
                }
            }
            else -> {
                publishDispatched(record, ApkUpdatePhase.DOWNLOADING, "正在开始下载更新包…")
                enqueue(record)
            }
        }
    }

    /** Persists the pending record first; only after a confirmed write may the permission prompt open. */
    fun prepare(record: PendingApkUpdate): Boolean = synchronized(lock) {
        val current = currentState()
        if (current.version == record.version) {
            // PREPARING is the optimistic state published by requestUpdate before this IO call runs.
            if (current.phase in setOf(ApkUpdatePhase.DOWNLOADING, ApkUpdatePhase.VERIFYING)) {
                return false
            }
            if (current.phase == ApkUpdatePhase.READY && isReadyStateApkPresent(current)) return false
            if (current.phase == ApkUpdatePhase.NEED_PERMISSION && current.permissionPromptNonce > 0L) return false
        }
        val rawExisting = readRecord()
        val existing = rawExisting?.takeIf { it.version == record.version && it.url == record.url }
        // New version or different release URL: old partial/record is no longer reusable.
        if (rawExisting != null && existing == null) discard(rawExisting)
        if (existing != null && existing.ready && isReadyValid(existing)) {
            publishReady(existing, "安装包已下载并通过校验，点击「立即安装」继续")
            return true
        }
        val existingPartial = if (existing != null) partialOf(existing) else 0L
        val existingCurrentSource = existing?.let { pendingCurrentUrl(it) }.orEmpty()
        val existingResumeSource = existing?.resumeSourceUrl?.trim().orEmpty()
            .ifBlank { existingCurrentSource }
        val existingResumeSameSource = existing != null &&
            existingResumeSource.isNotBlank() &&
            existingResumeSource == existingCurrentSource
        val existingResumePlan = if (existing != null) {
            UpdateMultiSourcePolicy.resumePlan(
                existingDownloadId = -1L,
                existingTaskActive = false,
                sameSource = existingResumeSameSource,
                partialBytes = existingPartial,
                expectedSize = existing.size,
            )
        } else null
        val canResumePartial = existing != null &&
            existing.apkPath.isNotBlank() &&
            existingResumeSameSource &&
            apkExists(existing) &&
            existingResumePlan?.mode == UpdateResumeMode.RANGE
        val pending = if (canResumePartial && existing != null) {
            // Same version + same release URL + same-origin valid partial: reuse resumePlan offset and Range.
            record.copy(
                downloadId = -1L,
                apkPath = existing.apkPath,
                ready = false,
                verifiedSize = 0L,
                verifiedMtime = 0L,
                verifiedSha = "",
                selectedUrl = existing.selectedUrl.ifBlank { existing.url },
                sourceKind = existing.sourceKind,
                sourceLabel = existing.sourceLabel,
                mirrorRetryDone = false,
                lastSpeedBytesPerSec = 0L,
                sources = existing.sources,
                failedSourceUrls = emptyList(),
                resumeOffset = existingResumePlan?.offsetBytes ?: existingPartial,
                resumeBasePath = existing.resumeBasePath.ifBlank { existing.apkPath },
                resumePartPath = "",
                resumeSourceUrl = existingResumeSource,
                sourceNotice = "",
                sha256Source = record.sha256Source.ifBlank { existing.sha256Source },
            )
        } else {
            // Cleanup boundary: different source/URL/version, verification failure, cancel, or invalid partial.
            if (existing != null) discard(existing)
            record.copy(
                downloadId = -1L,
                apkPath = "",
                ready = false,
                verifiedSize = 0L,
                verifiedMtime = 0L,
                verifiedSha = "",
                selectedUrl = "",
                sourceKind = UpdateDownloadSourceKind.DIRECT.id,
                sourceLabel = "",
                mirrorRetryDone = false,
                lastSpeedBytesPerSec = 0L,
                sources = emptyList(),
                failedSourceUrls = emptyList(),
                resumeOffset = 0L,
                resumeBasePath = "",
                resumePartPath = "",
                resumeSourceUrl = "",
                sourceNotice = "",
            )
        }
        if (!writeRecord(pending)) {
            fail("无法保存更新记录，请重试", pending.version, pending.sha256)
            return false
        }
        if (!canInstall()) {
            publishNeedPermission(pending, prompt = true, message = PERMISSION_MESSAGE)
            return true
        }
        dispatch(pending, allowAutoInstall = true)
        true
    }

    /** Continuation after returning from the permission settings screen or a process restart. */
    fun onPermissionResult() = synchronized(lock) {
        val record = readRecord()
        val current = currentState()
        val version = current.version.ifBlank { record?.version.orEmpty() }
        if (!canInstall()) {
            if (current.phase == ApkUpdatePhase.NEED_PERMISSION || record != null) {
                publish(
                    ApkUpdateState(
                        phase = ApkUpdatePhase.NEED_PERMISSION,
                        version = version,
                        message = PERMISSION_DENIED_MESSAGE,
                        totalBytes = record?.size ?: current.totalBytes,
                        downloadId = record?.downloadId ?: current.downloadId,
                        apkPath = record?.apkPath ?: current.apkPath,
                        expectedSha256 = record?.sha256 ?: current.expectedSha256,
                        permissionGranted = false,
                        permissionPromptNonce = current.permissionPromptNonce,
                        permissionHint = current.permissionHint,
                        sourceLabel = (record?.sourceLabel ?: current.sourceLabel).ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                        expectedSha256Source = record?.sha256Source ?: current.expectedSha256Source,
                        attemptId = record?.attemptId ?: current.attemptId,
                        deltaActive = record?.isDeltaPatch == true,
                        deltaStageLabel = if (record?.isDeltaPatch == true) "下载补丁" else "",
                        deltaFallbackReason = record?.deltaFallbackReason ?: current.deltaFallbackReason,
                        deltaPatchSize = if (record?.isDeltaPatch == true) record.size else 0L,
                        deltaFullSize = record?.fullSize ?: 0L,
                        deltaLowMemoryDevice = record?.deltaLowMemoryDevice == true,
                    ),
                )
            }
            return
        }
        if (record == null) {
            if (current.phase == ApkUpdatePhase.NEED_PERMISSION) {
                publish(
                    ApkUpdateState(
                        phase = ApkUpdatePhase.IDLE,
                        version = version,
                        message = "已获得安装权限，请点击「立即更新」",
                        permissionGranted = true,
                        permissionPromptNonce = current.permissionPromptNonce,
                        attemptId = current.attemptId,
                    ),
                )
            }
            return
        }
        if (record.ready && isReadyValid(record)) {
            publishReady(record, "已获得安装权限，点击「立即安装」继续")
            return
        }
        if (record.url.isNotBlank()) dispatch(record, allowAutoInstall = true)
    }

    /** Process/window resume recovery: no extra user click required if permission is already granted. */
    fun resume(allowAutoInstall: Boolean = false) {
        synchronized(lock) { resumeLocked(allowAutoInstall) }
    }

    private fun resumeLocked(allowAutoInstall: Boolean) {
        val record = readRecord()
        val current = currentState()
        if (record == null) {
            // PREPARING is an in-flight request before the pending record is written; resume must
            // not reset it to IDLE (a normal service start used to race here).
            if (DeltaUpdateServiceRecovery.keepsPreparing(current.phase.name)) return
            if (current.phase in setOf(ApkUpdatePhase.DOWNLOADING, ApkUpdatePhase.VERIFYING)) {
                publish(ApkUpdateState())
            }
            return
        }
        if (!isNewerVersion(record.version)) {
            cleanup(record)
            publish(ApkUpdateState())
            return
        }
        if (record.ready) {
            if (isReadyValid(record)) {
                publish(
                    ApkUpdateState(
                        phase = ApkUpdatePhase.READY,
                        version = record.version,
                        message = "安装包已下载并通过校验，点击「立即安装」继续",
                        apkPath = record.apkPath,
                        expectedSha256 = record.sha256,
                        permissionGranted = canInstall(),
                        permissionPromptNonce = current.permissionPromptNonce,
                        sourceLabel = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                        sourceNotice = record.sourceNotice,
                        expectedSha256Source = record.sha256Source,
                        attemptId = record.attemptId,
                        deltaActive = record.deltaSynthesized,
                        deltaStageLabel = if (record.deltaSynthesized) "安装" else "",
                        deltaFallbackReason = record.deltaFallbackReason,
                        deltaPatchSize = if (record.deltaSynthesized) record.size else 0L,
                        deltaFullSize = record.fullSize,
                        deltaLowMemoryDevice = record.deltaLowMemoryDevice,
                    ),
                )
            } else {
                fail("已下载的安装包校验信息失效，请重新下载", record.version, record.sha256)
            }
            return
        }
        when {
            record.downloadId > 0L -> {
                val partial = partialOf(record)
                val plan = UpdateMultiSourcePolicy.resumePlan(
                    existingDownloadId = record.downloadId,
                    existingTaskActive = hasLiveTask(record),
                    sameSource = sameResumeSource(record),
                    partialBytes = partial,
                    expectedSize = record.size,
                )
                when (plan.mode) {
                    UpdateResumeMode.REUSE_TASK -> query(record, allowAutoInstall)
                    UpdateResumeMode.RANGE -> recoverMissingTaskLocked(record, allowAutoInstall, plan)
                    UpdateResumeMode.FRESH -> recoverMissingTaskLocked(record, allowAutoInstall, plan)
                }
            }
            apkExists(record) -> {
                val partial = partialOf(record)
                val plan = UpdateMultiSourcePolicy.resumePlan(
                    existingDownloadId = -1L,
                    existingTaskActive = false,
                    sameSource = sameResumeSource(record),
                    partialBytes = partial,
                    expectedSize = record.size,
                )
                if (plan.mode == UpdateResumeMode.RANGE && pendingCurrentUrl(record).isNotBlank()) {
                    val resumed = resumeRecord(record, partial)
                    publishDispatched(resumed, ApkUpdatePhase.DOWNLOADING, "检测到未完成的安装包，正在断点续传…")
                    enqueue(resumed)
                } else {
                    verify(record, allowAutoInstall)
                }
            }
            record.url.isNotBlank() -> {
                if (canInstall()) dispatch(record, allowAutoInstall)
                else publishNeedPermission(record, prompt = false, message = PERMISSION_MESSAGE)
            }
            else -> cleanup(record)
        }
    }

    /**
     * Recovery when a persisted DownloadManager id no longer exists (task lost):
     * valid same-source partial -> new attemptId + Range resume; complete local file -> verify;
     * unusable partial -> fresh download of the same source. Never verifies an incomplete partial as APK.
     */
    fun recoverMissingTask(allowAutoInstall: Boolean = false): Boolean = synchronized(lock) {
        val record = readRecord() ?: return false
        if (!isNewerVersion(record.version)) {
            cleanup(record)
            return false
        }
        if (record.ready) {
            if (isReadyValid(record)) publishReady(record, "安装包已下载并通过校验，点击「立即安装」继续")
            else fail("已下载的安装包校验信息失效，请重新下载", record.version, record.sha256)
            return true
        }
        recoverMissingTaskLocked(record, allowAutoInstall)
    }

    private fun recoverMissingTaskLocked(
        record: PendingApkUpdate,
        allowAutoInstall: Boolean,
        planOverride: UpdateResumePlan? = null,
    ): Boolean {
        if (record.downloadId > 0L) stopTask(record)
        if (!canInstall()) {
            publishNeedPermission(record, prompt = false, message = PERMISSION_MESSAGE)
            return true
        }
        val partial = partialOf(record)
        val plan = planOverride ?: UpdateMultiSourcePolicy.resumePlan(
            existingDownloadId = record.downloadId,
            existingTaskActive = false,
            sameSource = sameResumeSource(record),
            partialBytes = partial,
            expectedSize = record.size,
        )
        val newAttempt = newAttemptId(record).ifBlank { record.attemptId }
        if (plan.mode == UpdateResumeMode.RANGE) {
            val message = "下载任务丢失，正在从断点续传…"
            val resumed = record.copy(
                attemptId = newAttempt,
                downloadId = -1L,
                apkPath = record.apkPath,
                ready = false,
                verifiedSize = 0L,
                verifiedMtime = 0L,
                verifiedSha = "",
                resumeOffset = plan.offsetBytes,
                resumeBasePath = record.resumeBasePath.ifBlank { record.apkPath },
                resumePartPath = "",
                resumeSourceUrl = pendingCurrentUrl(record),
                lastSpeedBytesPerSec = 0L,
                sourceNotice = message,
            )
            if (!writeRecord(resumed)) {
                fail("无法保存更新记录，请重试", resumed.version, resumed.sha256)
                return false
            }
            publishDispatched(resumed, ApkUpdatePhase.DOWNLOADING, message)
            enqueue(resumed)
            return true
        }
        val completeLocal = record.size > 0L && partial >= record.size && apkExists(record)
        if (completeLocal) {
            publishDispatched(record, ApkUpdatePhase.VERIFYING, "下载任务已丢失，正在校验本地完整安装包…")
            verify(record, allowAutoInstall)
            return true
        }
        val message = "下载任务已丢失，正在重新开始下载…"
        val fresh = record.copy(
            attemptId = newAttempt,
            downloadId = -1L,
            apkPath = "",
            ready = false,
            verifiedSize = 0L,
            verifiedMtime = 0L,
            verifiedSha = "",
            resumeOffset = 0L,
            resumeBasePath = "",
            resumePartPath = "",
            resumeSourceUrl = "",
            lastSpeedBytesPerSec = 0L,
            sourceNotice = message,
        )
        if (!writeRecord(fresh)) {
            fail("无法保存更新记录，请重试", fresh.version, fresh.sha256)
            return false
        }
        publishDispatched(fresh, ApkUpdatePhase.DOWNLOADING, message)
        enqueue(fresh)
        return true
    }

    fun requestPermissionPrompt() = synchronized(lock) {
        val record = readRecord() ?: return
        publishNeedPermission(record, prompt = true, message = PERMISSION_MESSAGE)
    }

    fun continuePending() = onPermissionResult()

    fun permissionLaunchFailed() = synchronized(lock) {
        val current = currentState()
        if (current.phase != ApkUpdatePhase.NEED_PERMISSION) return
        publish(
            current.copy(
                phase = ApkUpdatePhase.NEED_PERMISSION,
                message = PERMISSION_MANUAL_PATH,
                error = PERMISSION_MANUAL_PATH,
                permissionGranted = canInstall(),
                permissionHint = PERMISSION_MANUAL_PATH,
            ),
        )
    }

    /** User-initiated cancel: remove task/file, clear persisted record and reset transient state. */
    fun cancel() = synchronized(lock) {
        val record = readRecord()
        val current = currentState()
        if (record != null) discard(record)
        clearRecord()
        publish(
            ApkUpdateState(
                phase = ApkUpdatePhase.FAILED,
                version = current.version.ifBlank { record?.version.orEmpty() },
                message = "已取消下载，可点击「重试下载」重新开始",
                error = "已取消下载",
                expectedSha256 = record?.sha256 ?: current.expectedSha256,
                attemptId = current.attemptId.ifBlank { record?.attemptId.orEmpty() },
            ),
        )
    }

    /**
     * Handles a DownloadManager failure, stall or post-download verification failure.
     * Multi-source records switch to the next not-yet-failed source (each source is tried at most
     * once); legacy mirror records keep their one-time GitHub direct fallback. Only after every
     * source fails does the flow discard artifacts and enter the retryable FAILED state.
     * Returns true when another source was started (or persistence failed and was reported via fail).
     */
    fun handleDownloadOrVerifyFailure(
        message: String,
        version: String,
        sha256: String,
        allowMirrorRetry: Boolean = true,
        expectedAttemptId: String = "",
        expectedDownloadId: Long = 0L,
        mirrorRetryMessage: String = "镜像源下载或校验失败，正在改用 GitHub 直连重试…",
    ): Boolean = synchronized(lock) {
        val record = readRecord()
        // Ignore late callbacks from an older attempt/task so they can never kill a fresh retry.
        val scoped = expectedAttemptId.isNotBlank() || expectedDownloadId > 0L
        if (scoped) {
            val matches = if (record != null) {
                matchesExpectedAttempt(record, expectedAttemptId, expectedDownloadId)
            } else {
                expectedAttemptId.isNotBlank() && currentState().attemptId == expectedAttemptId
            }
            if (!matches) return false
        }
        if (record != null) {
            val current = legacyCandidate(record)
            val candidates = pendingSources(record)
            val failed = UpdateMultiSourcePolicy.failedAfter(record.failedSourceUrls, pendingCurrentUrl(record))
            val next = UpdateMultiSourcePolicy.nextSource(candidates, failed)
            if (allowMirrorRetry && next != null) {
                discard(record)
                val customMessage = mirrorRetryMessage != DEFAULT_MIRROR_RETRY_MESSAGE
                val switchMessage = when {
                    customMessage -> mirrorRetryMessage
                    record.sources.isEmpty() -> DEFAULT_MIRROR_RETRY_MESSAGE
                    message.contains("校验") || message.contains("SHA-256") || message.contains("不一致") ->
                        "校验失败，已删除当前下载源安装包，正在切换下一个下载源（${next.label}）…"
                    message.contains("长时间") || message.contains("无进度") || message.contains("无下载进度") ->
                        "当前下载源长时间无进度，正在切换下一个下载源（${next.label}）…"
                    else -> "当前下载源失败，正在清理残留文件并切换下一个下载源（${next.label}）…"
                }
                val retry = record.copy(
                    attemptId = newAttemptId(record).ifBlank { record.attemptId },
                    selectedUrl = next.url,
                    sourceKind = next.kind.id,
                    sourceLabel = next.label,
                    mirrorRetryDone = true,
                    sources = candidates,
                    failedSourceUrls = failed,
                    downloadId = -1L,
                    apkPath = "",
                    ready = false,
                    verifiedSize = 0L,
                    verifiedMtime = 0L,
                    verifiedSha = "",
                    lastSpeedBytesPerSec = 0L,
                    resumeOffset = 0L,
                    resumeBasePath = "",
                    resumePartPath = "",
                    resumeSourceUrl = "",
                    sourceNotice = switchMessage,
                )
                if (!writeRecord(retry)) {
                    fail("无法保存更新记录，请重试", version.ifBlank { record.version }, sha256.ifBlank { record.sha256 })
                    return true
                }
                publishDispatched(retry, ApkUpdatePhase.DOWNLOADING, switchMessage)
                enqueue(retry)
                return true
            }
        }
        if (record != null && record.isDeltaPatch && !record.deltaFallbackDone && record.fullUrl.isNotBlank()) {
            if (record.downloadId > 0L) stopTask(record)
            discard(record)
            val reason = DeltaUpdatePolicy.fallbackReasonForMessage(message)
            val fallback = fallbackToFullRecord(record, reason)
            val fallbackMessage = "增量更新回退：$reason，已自动改用完整更新包下载"
            if (!writeRecord(fallback)) {
                fail("无法保存更新记录，请重试", version.ifBlank { record.version }, sha256.ifBlank { record.sha256 })
                return true
            }
            publishDispatched(fallback, ApkUpdatePhase.DOWNLOADING, fallbackMessage)
            enqueue(fallback)
            return true
        }
        if (record != null) {
            val failed = UpdateMultiSourcePolicy.failedAfter(record.failedSourceUrls, pendingCurrentUrl(record))
            val partial = partialOf(record)
            val canRetainPartial = !isNonRetainFailure(message) &&
                UpdateMultiSourcePolicy.isValidPartial(partial, record.size) &&
                record.apkPath.isNotBlank() &&
                apkExists(record)
            if (canRetainPartial) {
                if (record.downloadId > 0L) stopTask(record)
                val retained = record.copy(
                    downloadId = -1L,
                    apkPath = record.apkPath,
                    ready = false,
                    verifiedSize = 0L,
                    verifiedMtime = 0L,
                    verifiedSha = "",
                    lastSpeedBytesPerSec = 0L,
                    resumeOffset = partial,
                    resumeBasePath = record.resumeBasePath.ifBlank { record.apkPath },
                    resumePartPath = "",
                    resumeSourceUrl = pendingCurrentUrl(record),
                    failedSourceUrls = failed,
                    sourceNotice = message,
                )
                if (writeRecord(retained)) {
                    publish(
                        ApkUpdateState(
                            phase = ApkUpdatePhase.FAILED,
                            version = version.ifBlank { record.version },
                            message = message,
                            error = message,
                            bytesDownloaded = partial,
                            totalBytes = record.size,
                            downloadId = -1L,
                            apkPath = record.apkPath,
                            expectedSha256 = sha256.ifBlank { record.sha256 },
                            expectedSha256Source = record.sha256Source,
                            packageSize = record.size,
                            sourceLabel = record.sourceLabel.ifBlank { UpdateDownloadSourceKind.DIRECT.label },
                            sourceNotice = message,
                            attemptId = record.attemptId,
                        ),
                    )
                    return false
                }
            }
        }
        // Terminal failure without a reusable partial: remove old task/file and report retryable FAILED.
        if (record != null) discard(record)
        fail(message, version.ifBlank { record?.version.orEmpty() }, sha256.ifBlank { record?.sha256.orEmpty() })
        false
    }

    private fun fallbackToFullRecord(record: PendingApkUpdate, reason: String): PendingApkUpdate {
        val fallbackAttempt = newAttemptId(record).ifBlank { record.attemptId }
        return record.copy(
            downloadKind = DOWNLOAD_KIND_APK,
            url = record.fullUrl,
            name = record.fullName,
            size = record.fullSize,
            sha256 = record.deltaTargetSha256,
            sha256Source = UpdateMultiSourcePolicy.SHA256_SOURCE_RELEASE_ASSET,
            downloadId = -1L,
            apkPath = "",
            ready = false,
            verifiedSize = 0L,
            verifiedMtime = 0L,
            verifiedSha = "",
            selectedUrl = "",
            sourceKind = UpdateDownloadSourceKind.DIRECT.id,
            sourceLabel = "",
            mirrorRetryDone = false,
            lastSpeedBytesPerSec = 0L,
            attemptId = fallbackAttempt,
            sources = emptyList(),
            failedSourceUrls = emptyList(),
            resumeOffset = 0L,
            resumeBasePath = "",
            resumePartPath = "",
            resumeSourceUrl = "",
            sourceNotice = "增量更新回退：$reason，已自动改用完整更新包下载",
            deltaFallbackReason = reason,
            deltaFallbackDone = true,
            deltaSynthesized = false,
        )
    }

    /** Verification/storage/cancel/merge failures must delete artifacts instead of retaining partials. */
    private fun isNonRetainFailure(message: String): Boolean =
        listOf("校验", "SHA-256", "不一致", "包名", "版本", "签名", "损坏", "空间", "存储", "取消", "合并", "合并失败", "断点续传", "安装包信息", "缺少有效")
            .any { message.contains(it) }

    private fun matchesExpectedAttempt(record: PendingApkUpdate?, attemptId: String, downloadId: Long): Boolean {
        if (record == null) return false
        if (attemptId.isNotBlank() && record.attemptId != attemptId) return false
        if (downloadId > 0L && record.downloadId != downloadId) return false
        return true
    }
}
