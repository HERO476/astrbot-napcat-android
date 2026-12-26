package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.core.RuntimeWatchdogPolicy
import org.json.JSONObject
import java.io.File

/** Shared marker/snapshot readers for the runtime watchdog and diagnostics export. */
internal object WatchdogFiles {
    private const val VIDEO_MARKER = "persistent/manager/video-processing.json"

    fun videoProcessingAgeMs(context: Context, nowMillis: Long = System.currentTimeMillis()): Long? = runCatching {
        val file = File(context.filesDir, VIDEO_MARKER)
        if (!file.isFile || file.length() !in 1..(64 * 1024)) return null
        val updatedAt = JSONObject(file.readText()).optLong("updatedAt", 0L)
        if (updatedAt > 0L) nowMillis - updatedAt else nowMillis - file.lastModified()
    }.getOrNull()

    fun videoProcessingActive(context: Context, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val age = videoProcessingAgeMs(context, nowMillis) ?: return false
        return age in 0..RuntimeWatchdogPolicy.VIDEO_PROCESSING_GRACE_MS
    }
}
