package io.astrbot.android.core

import java.util.Locale

/**
 * Background download policy: DownloadManager keeps downloading and shows its own progress /
 * completion notification. Missing POST_NOTIFICATIONS must never block or cancel a download;
 * the update page only displays a permission hint. No extra foreground observer service is used,
 * so notifications are not duplicated and RuntimeService is untouched.
 */
object UpdateDownloadBackgroundPolicy {
    const val BACKGROUND_NOTE =
        "下载由系统 DownloadManager 在后台执行，切到后台、锁屏或退出到桌面仍会继续；可在通知栏查看进度和完成通知。"
    const val NOTIFICATION_PERMISSION_HINT =
        "未授予通知权限：下载仍会继续在后台进行，但通知栏可能不显示进度；点击「去授权通知」后可见。"

    fun downloadAllowed(@Suppress("UNUSED_PARAMETER") notificationsGranted: Boolean): Boolean = true

    fun notificationHint(notificationsGranted: Boolean): String? =
        if (notificationsGranted) null else NOTIFICATION_PERMISSION_HINT

    fun useExtraForegroundService(): Boolean = false

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0.00 MB/s"
        return String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
    }
}
