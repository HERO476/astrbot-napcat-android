package io.astrbot.android.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import io.astrbot.android.MainActivity
import io.astrbot.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service for incremental APK updates. Keeps patch download / synthesis / verification
 * alive while the screen is locked or the app is backgrounded, shows the current stage in an
 * ongoing notification, and offers a cancel action. Installation still always opens the system
 * installer after the existing package/version/signature verification.
 */
class DeltaUpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepInstallNotification = false
    private var restartResumeHandled = false

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL, "应用更新", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            CompanionApkUpdater.cancelDownload(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_INSTALL) {
            CompanionApkUpdater.install(this)
            stopSelf()
            return START_NOT_STICKY
        }
        // Only a null intent from START_STICKY is system restart. Normal start() carries
        // ACTION_START, so it must never call resume() (otherwise start<->resume loops).
        val intentMissing = intent == null
        val restartRecovery = DeltaUpdateServiceRecovery.isStickyRestart(intentMissing)
        if (DeltaUpdateServiceRecovery.shouldResume(intentMissing, restartResumeHandled)) {
            restartResumeHandled = true
            CompanionApkUpdater.resumeForServiceRestart(applicationContext)
        }
        val current = CompanionApkUpdater.state.value
        val initial = if (restartRecovery && current.phase == ApkUpdatePhase.IDLE) {
            current.copy(message = "正在恢复增量更新任务…", deltaStageLabel = current.deltaStageLabel.ifBlank { "准备增量更新" })
        } else current
        startForeground(NOTIFICATION_ID, buildNotification(initial))
        acquireWakeLock()
        if (stateJob == null) {
            stateJob = scope.launch {
                CompanionApkUpdater.state.collectLatest { state ->
                    if (state.phase == ApkUpdatePhase.IDLE) {
                        val pendingDelta = withContext(Dispatchers.IO) {
                            CompanionApkUpdater.hasPendingDeltaUpdate(applicationContext)
                        }
                        if (pendingDelta) {
                            updateNotification(
                                state.copy(
                                    message = "正在恢复增量更新任务…",
                                    deltaStageLabel = state.deltaStageLabel.ifBlank { "准备增量更新" },
                                ),
                            )
                            return@collectLatest
                        }
                    }
                    updateNotification(state)
                    when {
                        state.phase == ApkUpdatePhase.READY -> {
                            if (state.deltaActive || state.deltaStageLabel == STAGE_INSTALL) {
                                keepInstallNotification = true
                                stopForeground(STOP_FOREGROUND_DETACH)
                            } else {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                            }
                            stopSelf()
                        }
                        state.phase == ApkUpdatePhase.IDLE ||
                            state.phase == ApkUpdatePhase.FAILED ||
                            (!state.deltaActive && state.phase != ApkUpdatePhase.PREPARING &&
                                state.phase != ApkUpdatePhase.NEED_PERMISSION && state.deltaStageLabel.isBlank()) -> {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stateJob?.cancel()
        stateJob = null
        if (!keepInstallNotification) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "astrbot:delta-update")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(30 * 60 * 1000L)
                }
        }.getOrNull()
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun stageLabel(state: ApkUpdateState): String = when {
        state.deltaStageLabel.isNotBlank() -> state.deltaStageLabel
        state.phase == ApkUpdatePhase.DOWNLOADING -> STAGE_DOWNLOAD
        state.phase == ApkUpdatePhase.VERIFYING -> STAGE_VERIFY
        state.phase == ApkUpdatePhase.READY -> STAGE_INSTALL
        state.phase == ApkUpdatePhase.NEED_PERMISSION -> STAGE_DOWNLOAD
        else -> "准备增量更新"
    }

    private fun buildNotification(state: ApkUpdateState): Notification {
        val stage = stageLabel(state)
        val title = if (state.version.isBlank()) "伴星增量更新" else "伴星增量更新 v${state.version}"
        val detail = "$stage · ${state.message.ifBlank { "增量更新处理中…" }}"
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this,
            1,
            Intent(this, DeltaUpdateService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val install = PendingIntent.getService(
            this,
            2,
            Intent(this, DeltaUpdateService::class.java).setAction(ACTION_INSTALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.rgb(56, 103, 255))
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (state.phase == ApkUpdatePhase.READY) {
            builder.addAction(Notification.Action.Builder(null, "安装", install).build())
        } else {
            builder.addAction(Notification.Action.Builder(null, "取消", cancel).build())
        }
        val total = when {
            state.deltaActive && state.deltaStageLabel == STAGE_APPLY -> state.deltaFullSize
            state.deltaActive -> state.totalBytes
            else -> 0L
        }
        if (total > 0L) {
            val denominator = total.coerceAtLeast(1L)
            val progress = ((state.bytesDownloaded.coerceAtLeast(0L) * 1000L) / denominator)
                .coerceIn(0L, 1000L)
                .toInt()
            builder.setProgress(1000, progress, false)
        } else {
            builder.setProgress(0, 0, state.deltaActive)
        }
        return builder.build()
    }

    private fun updateNotification(state: ApkUpdateState) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(state))
        }
    }

    companion object {
        const val ACTION_START = "io.astrbot.android.action.DELTA_START"
        const val ACTION_CANCEL = "io.astrbot.android.action.DELTA_CANCEL"
        const val ACTION_INSTALL = "io.astrbot.android.action.DELTA_INSTALL"
        private const val CHANNEL = "companion-delta-update"
        private const val NOTIFICATION_ID = 2002
        private const val STAGE_DOWNLOAD = "下载补丁"
        private const val STAGE_APPLY = "合成"
        private const val STAGE_VERIFY = "校验"
        private const val STAGE_INSTALL = "安装"

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context.applicationContext, DeltaUpdateService::class.java).setAction(ACTION_START),
                )
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(Intent(context.applicationContext, DeltaUpdateService::class.java))
            }
        }
    }
}
