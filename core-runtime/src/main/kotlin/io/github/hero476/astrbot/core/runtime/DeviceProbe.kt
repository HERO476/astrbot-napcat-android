package io.github.hero476.astrbot.core.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.github.hero476.astrbot.core.model.DeviceInfo

object DeviceProbe {
    fun collect(context: Context): DeviceInfo {
        val pageSize = runCatching {
            Os.sysconf(OsConstants._SC_PAGESIZE).takeIf { it > 0 }?.toInt()
        }.getOrNull()
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filterNotNull()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "未知" }
        return DeviceInfo(
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            androidRelease = Build.VERSION.RELEASE ?: "未知",
            sdkInt = Build.VERSION.SDK_INT,
            pageSizeBytes = pageSize,
            deviceModel = model,
        )
    }
}
