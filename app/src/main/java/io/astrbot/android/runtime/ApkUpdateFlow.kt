package io.astrbot.android.runtime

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
)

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
            ),
        )
    }

    private fun publishDispatched(record: PendingApkUpdate, phase: ApkUpdatePhase, message: String) {
        publish(
            ApkUpdateState(
                phase = phase,
                version = record.version,
                message = message,
                bytesDownloaded = 0L,
                totalBytes = record.size,
                downloadId = record.downloadId,
                apkPath = record.apkPath,
                expectedSha256 = record.sha256,
                packageSize = record.size,
                permissionGranted = true,
                permissionPromptNonce = currentState().permissionPromptNonce,
                permissionHint = "",
            ),
        )
    }

    private fun dispatch(record: PendingApkUpdate, allowAutoInstall: Boolean) {
        when {
            record.downloadId > 0L -> query(record, allowAutoInstall)
            apkExists(record) -> {
                publishDispatched(record, ApkUpdatePhase.VERIFYING, "正在校验安装包…")
                verify(record, allowAutoInstall)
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
        val existing = readRecord()?.takeIf { it.version == record.version && it.url == record.url }
        if (existing != null && existing.ready && isReadyValid(existing)) {
            publishReady(existing, "安装包已下载并通过校验，点击「立即安装」继续")
            return true
        }
        val pending = record.copy(
            downloadId = existing?.downloadId ?: -1L,
            apkPath = existing?.apkPath.orEmpty(),
            ready = false,
        )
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
    fun resume(allowAutoInstall: Boolean = false) = synchronized(lock) {
        val record = readRecord()
        val current = currentState()
        if (record == null) {
            if (current.phase in setOf(ApkUpdatePhase.PREPARING, ApkUpdatePhase.DOWNLOADING, ApkUpdatePhase.VERIFYING)) {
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
                    ),
                )
            } else {
                fail("已下载的安装包校验信息失效，请重新下载", record.version, record.sha256)
            }
            return
        }
        when {
            record.downloadId > 0L -> query(record, allowAutoInstall)
            apkExists(record) -> verify(record, allowAutoInstall)
            record.url.isNotBlank() -> {
                if (canInstall()) dispatch(record, allowAutoInstall)
                else publishNeedPermission(record, prompt = false, message = PERMISSION_MESSAGE)
            }
            else -> cleanup(record)
        }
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
}
