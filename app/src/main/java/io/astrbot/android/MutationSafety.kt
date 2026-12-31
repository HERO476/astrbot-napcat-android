package io.astrbot.android

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Keeps a small private rollback point before a model or persona mutation.
 * These snapshots stay inside the app's private storage and are never exported
 * automatically, so a failed edit can be investigated without changing the
 * user's portable backup format.
 */
internal object MutationSafety {
    private const val MAX_SNAPSHOTS = 5

    fun snapshotCount(context: Context): Int = File(context.filesDir, "persistent/astrbot/auto-backups")
        .listFiles { file -> file.isDirectory && File(file, "metadata.json").isFile }
        ?.size ?: 0

    suspend fun createConfigSnapshot(context: Context, reason: String): File? = withContext(Dispatchers.IO) {
        val sourceDir = File(context.filesDir, "persistent/astrbot/data")
        val sources = listOf("cmd_config.json", "data_v4.db", "data_v4.db-wal", "data_v4.db-shm")
            .map { File(sourceDir, it) }
            .filter { it.isFile && it.canRead() }
        if (sources.isEmpty()) return@withContext null

        val root = File(context.filesDir, "persistent/astrbot/auto-backups")
        check(root.exists() || root.mkdirs()) { "无法创建自动备份目录" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + "-" + UUID.randomUUID().toString().take(8)
        val target = File(root, stamp)
        check(target.mkdirs()) { "无法创建自动备份快照" }
        try {
            sources.forEach { source -> source.copyTo(File(target, source.name), overwrite = true) }
            File(target, "metadata.json").writeText(
                JSONObject().put("reason", reason.take(200)).put("createdAt", System.currentTimeMillis())
                    .put("files", sources.map { it.name }).toString(), Charsets.UTF_8
            )
            root.listFiles { file -> file.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_SNAPSHOTS)
                ?.forEach { it.deleteRecursively() }
            target
        } catch (failure: Throwable) {
            target.deleteRecursively()
            throw failure
        }
    }
}
