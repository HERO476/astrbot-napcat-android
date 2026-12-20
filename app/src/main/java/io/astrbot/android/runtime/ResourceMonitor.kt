package io.astrbot.android.runtime

import android.content.Context
import android.app.ActivityManager
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.system.Os
import io.astrbot.android.core.GuestProcessReading
import io.astrbot.android.core.MemoryDiagnosticsPolicy
import io.astrbot.android.core.MemoryProcessSample
import io.astrbot.android.core.MemoryReading
import io.astrbot.android.core.ResourceMemoryPolicy
import kotlinx.coroutines.*
import java.io.File

data class ResourceSnapshot(
    val memory: MemoryReading = MemoryReading(null, null, 0, 0, false),
    val storageAvailableBytes: Long? = null,
    val checkedAtMillis: Long? = null,
    val physicalMemoryBytes: Long? = null,
) {
    val memoryPercent: Double? get() = ResourceMemoryPolicy.percentOfPhysical(memory.totalKiB, physicalMemoryBytes)
}

data class OwnProcessMemory(
    val totalPssKiB: Int?,
    val dalvikPssKiB: Int?,
    val nativePssKiB: Int?,
    val otherPssKiB: Int?,
    val graphicsPssKiB: Int?,
)

data class MemoryDiagnosticsSnapshot(
    val sampledAtMillis: Long,
    val scope: String = "same-uid-pss",
    val complete: Boolean = false,
    val measured: Int = 0,
    val observed: Int = 0,
    val sameUidTotalPssKiB: Long? = null,
    val truncated: Boolean = false,
    val processes: List<MemoryProcessSample> = emptyList(),
    val guestRoles: Map<String, Int> = emptyMap(),
    val ownProcess: OwnProcessMemory? = null,
    val webViewRendererIncluded: Boolean = false,
    val webViewRendererReason: String = WEBVIEW_RENDERER_REASON,
    val error: String? = null,
) {
    companion object {
        const val WEBVIEW_RENDERER_REASON =
            "WebView renderer usually runs under an isolated UID; same-UID /proc sampling cannot read its smaps_rollup"
        fun failed(message: String) = MemoryDiagnosticsSnapshot(
            sampledAtMillis = System.currentTimeMillis(), complete = false, error = message.take(200),
        )
    }
}

/** Same-UID PSS excludes isolated WebView renderers and does not double-count shared resident pages. */
class ResourceMonitor(private val context: Context) {
    private data class Census(val processes: Map<Int, Long>, val complete: Boolean)

    suspend fun sample(): ResourceSnapshot = withContext(Dispatchers.IO) {
        val before = census()
        val readings = mutableMapOf<Int, Long>()
        for (pid in before.processes.keys.sorted()) {
            currentCoroutineContext().ensureActive()
            runCatching { readPss(pid) }.onSuccess { readings[pid] = it }
        }
        val after = census()
        var memory = ResourceMemoryPolicy.summarize(before.processes, after.processes, readings, Process.myPid())
        if (!before.complete || !after.complete) memory = memory.copy(totalKiB = null, complete = false)
        val physicalMemory = runCatching {
            ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        }.getOrNull()?.takeIf { it > 0 }
        ResourceSnapshot(memory, runCatching { StatFs(context.filesDir.path).availableBytes }.getOrNull(),
            System.currentTimeMillis(), physicalMemory)
    }

    private suspend fun census(): Census {
        val files = File("/proc").listFiles() ?: return Census(emptyMap(), false)
        var complete = true
        val processes = mutableMapOf<Int, Long>()
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val pid = file.name.toIntOrNull() ?: continue
            val uid = runCatching { Os.stat(file.path).st_uid }.getOrNull()
            if (uid == null) { complete = false; continue }
            if (uid != Process.myUid()) continue
            runCatching { ResourceMemoryPolicy.residentStartTicks(pid, File(file, "stat").readText()) }
                .onSuccess { ticks -> if (ticks != null) processes[pid] = ticks }.onFailure { complete = false }
        }
        return Census(processes, complete)
    }

    /**
     * Per-process memory sampling for the diagnostics archive: same-UID PSS with roles and basenames
     * only (no cmdline/env), bounded to [maxProcesses], [maxCandidates] processes and [budgetMs].
     */
    suspend fun sampleDiagnostics(maxProcesses: Int = 32, maxCandidates: Int = 64, budgetMs: Long = 2_000L): MemoryDiagnosticsSnapshot =
        withContext(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            val deadline = System.nanoTime() + budgetMs * 1_000_000L
            val own = runCatching {
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                OwnProcessMemory(info.totalPss, info.dalvikPss, info.nativePss, info.otherPss,
                    runCatching { info.getMemoryStat("summary.graphics")?.toIntOrNull() }.getOrNull())
            }.getOrNull()
            try {
                val procFiles = File("/proc").listFiles()
                if (procFiles == null) {
                    return@withContext MemoryDiagnosticsSnapshot(startedAt, ownProcess = own, error = "/proc unavailable")
                }
                val readings = mutableListOf<GuestProcessReading>()
                var censusIncomplete = false
                var budgetExceeded = false
                var observedTotal = 0
                for (file in procFiles) {
                    currentCoroutineContext().ensureActive()
                    val pid = file.name.toIntOrNull() ?: continue
                    val uid = runCatching { Os.stat(file.path).st_uid }.getOrNull()
                    if (uid == null) { censusIncomplete = true; continue }
                    if (uid != Process.myUid()) continue
                    observedTotal++
                    if (readings.size >= maxCandidates) continue
                    if (System.nanoTime() > deadline) { budgetExceeded = true; break }
                    val stat = runCatching { File(file, "stat").readText() }.getOrNull()
                    if (stat == null) { censusIncomplete = true; continue }
                    val ticks = runCatching { ResourceMemoryPolicy.residentStartTicks(pid, stat) }.getOrNull()
                    if (ticks == null && runCatching { File(file, "stat").readText() }.isSuccess) continue
                    val rawName = stat.substringAfter('(').substringBeforeLast(')', "")
                    val cmdline = readTextLimited(File(file, "cmdline"), 4096).replace('\u0000', ' ').trim()
                    val status = readTextLimited(File(file, "status"), 16 * 1024)
                    val rss = Regex("VmRSS:\\s+(\\d+)\\s+kB").find(status)?.groupValues?.get(1)?.toLongOrNull()
                    val hwm = Regex("VmHWM:\\s+(\\d+)\\s+kB").find(status)?.groupValues?.get(1)?.toLongOrNull()
                    readings += GuestProcessReading(pid, rawName, cmdline, pssKiB = null, rssKiB = rss, hwmKiB = hwm)
                }
                val byRss = readings.sortedByDescending { it.rssKiB ?: -1L }.take(maxProcesses)
                val pssByPid = mutableMapOf<Int, Long>()
                var pssFailed = false
                for (reading in byRss) {
                    currentCoroutineContext().ensureActive()
                    if (System.nanoTime() > deadline) { budgetExceeded = true; pssFailed = true; break }
                    runCatching { readPss(reading.pid) }
                        .onSuccess { pssByPid[reading.pid] = it }
                        .onFailure { pssFailed = true }
                }
                val enriched = readings.map { reading ->
                    val pss = pssByPid[reading.pid]
                    if (pss != null) reading.copy(pssKiB = pss) else reading
                }
                val summary = MemoryDiagnosticsPolicy.summarize(enriched, maxProcesses)
                MemoryDiagnosticsSnapshot(
                    sampledAtMillis = startedAt,
                    complete = summary.complete && !budgetExceeded && !censusIncomplete && observedTotal <= maxCandidates,
                    measured = summary.measured,
                    observed = maxOf(summary.observed, observedTotal),
                    sameUidTotalPssKiB = summary.sameUidTotalPssKiB,
                    truncated = summary.truncated || observedTotal > maxCandidates,
                    processes = summary.processes,
                    guestRoles = summary.guestRoles,
                    ownProcess = own,
                    error = when {
                        budgetExceeded -> "sampling budget exceeded"
                        pssFailed || censusIncomplete -> "some processes were only partially read"
                        observedTotal > maxCandidates -> "process count exceeded candidate cap"
                        else -> null
                    },
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                MemoryDiagnosticsSnapshot(startedAt, ownProcess = own,
                    error = "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(120)}")
            }
        }

    private fun readTextLimited(file: File, maxBytes: Int): String = runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(maxBytes)
            val count = input.read(buffer)
            if (count <= 0) "" else String(buffer, 0, count, Charsets.UTF_8)
        }
    }.getOrDefault("")

    private suspend fun readPss(pid: Int): Long {
        val rollup = File("/proc/$pid/smaps_rollup")
        val single = rollup.exists()
        val file = if (single) rollup else File("/proc/$pid/smaps")
        val coroutine = currentCoroutineContext()
        return file.bufferedReader().use { reader ->
            var characters = 0L
            ResourceMemoryPolicy.pssKiB(reader.lineSequence().map { line ->
                coroutine.ensureActive()
                characters += line.length
                require(characters <= 8L * 1024 * 1024) { "Memory map exceeds sampling budget" }
                line
            }, single)
        }
    }
}
