package io.astrbot.android.core

data class GuestProcessReading(
    val pid: Int,
    val rawName: String,
    val cmdline: String,
    val pssKiB: Long? = null,
    val rssKiB: Long? = null,
    val hwmKiB: Long? = null,
)

data class MemoryProcessSample(
    val pid: Int,
    val role: String,
    val name: String,
    val pssKiB: Long?,
    val rssKiB: Long?,
    val hwmKiB: Long?,
)

data class MemoryProcessSummary(
    val processes: List<MemoryProcessSample>,
    val guestRoles: Map<String, Int>,
    val sameUidTotalPssKiB: Long?,
    val measured: Int,
    val observed: Int,
    val complete: Boolean,
    val truncated: Boolean,
)

object MemoryDiagnosticsPolicy {
    /** Basename only: never leak full guest paths or command line arguments into diagnostics. */
    fun processName(rawName: String, cmdline: String): String {
        val base = rawName.trim().substringAfterLast('/').ifBlank {
            cmdline.trim().split(Regex("\\s+")).firstOrNull().orEmpty().substringAfterLast('/')
        }
        return base.take(64).ifBlank { "unknown" }
    }

    fun classifyGuestProcess(rawName: String, cmdline: String): String {
        val text = (rawName + " " + cmdline).lowercase()
        val name = rawName.trim().substringAfterLast('/').lowercase()
        return when {
            text.contains("websockify") || text.contains("novnc") -> "websockify"
            name == "xvfb" || text.contains("/xvfb ") || text.endsWith(" xvfb") || cmdline.startsWith("Xvfb") -> "Xvfb"
            name.contains("x11vnc") || text.contains("x11vnc") -> "x11vnc"
            name.contains("fluxbox") || text.contains("fluxbox") -> "fluxbox"
            name.contains("dbus") || text.contains("dbus-daemon") -> "dbus"
            text.contains("napcat") || text.contains("loadnapcat") -> "qq-napcat"
            name == "qq" || text.contains("/opt/qq/") || text.contains("linuxqq") -> "qq-direct"
            text.contains("astrbot") || text.contains("launch_astrbot") -> "astrbot-python"
            text.contains("proot") || text.contains("libprocess-runner") || text.contains("process-runner") -> "prive/loader"
            text.contains("python") -> "python"
            else -> "other"
        }
    }

    fun summarize(readings: List<GuestProcessReading>, maxProcesses: Int = 32): MemoryProcessSummary {
        val limit = maxProcesses.coerceIn(1, 128)
        val sorted = readings.sortedWith(
            compareByDescending<GuestProcessReading> { it.pssKiB ?: -1L }
                .thenByDescending { it.rssKiB ?: -1L }
                .thenBy { it.pid }
        )
        val selected = sorted.take(limit)
        val samples = selected.map { reading ->
            MemoryProcessSample(
                pid = reading.pid,
                role = classifyGuestProcess(reading.rawName, reading.cmdline),
                name = processName(reading.rawName, reading.cmdline),
                pssKiB = reading.pssKiB,
                rssKiB = reading.rssKiB,
                hwmKiB = reading.hwmKiB,
            )
        }
        val truncated = readings.size > limit
        val roles = samples.groupingBy { it.role }.eachCount()
        val measured = samples.count { it.pssKiB != null }
        val allMeasured = samples.isNotEmpty() && samples.all { it.pssKiB != null }
        val total = samples.mapNotNull { it.pssKiB }.takeIf { it.isNotEmpty() }?.fold(0L, Math::addExact)
        return MemoryProcessSummary(
            processes = samples,
            guestRoles = roles,
            sameUidTotalPssKiB = total,
            measured = measured,
            observed = readings.size,
            complete = allMeasured && !truncated,
            truncated = truncated,
        )
    }
}
