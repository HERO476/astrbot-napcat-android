package io.github.hero476.astrbot.core.runtime

import android.content.Context
import android.system.Os
import android.system.OsConstants
import io.github.hero476.astrbot.core.storage.AtomicFiles
import io.github.hero476.astrbot.core.storage.StorageLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

data class RootfsManifest(
    val schemaVersion: Int,
    val id: String,
    val abi: String,
    val file: String,
    val sha256: String,
    val sizeBytes: Long,
    val unpackedBytes: Long,
)

/**
 * 从 APK assets 校验并解压最小 rootfs 到私有目录，带 staging 原子替换。
 */
class RootfsInstaller(
    private val context: Context,
    private val layout: StorageLayout,
    private val onLog: (String) -> Unit = {},
) {
    suspend fun ensureInstalled(): Boolean = withContext(Dispatchers.IO) {
        val manifest = readManifest()
        if (manifest == null) {
            onLog("无法读取 rootfs manifest")
            return@withContext false
        }
        if (isInstalled(manifest)) {
            onLog("复用已安装最小 rootfs (${manifest.id})")
            return@withContext true
        }
        val assetPath = "rootfs/${manifest.file}"
        val digest = try {
            context.assets.open(assetPath).use { sha256(it) }
        } catch (t: Throwable) {
            onLog("读取 rootfs 资产失败: ${t.message ?: t.javaClass.simpleName}")
            return@withContext false
        }
        if (!digest.equals(manifest.sha256, ignoreCase = true)) {
            onLog("rootfs 资产校验失败: 期望 ${manifest.sha256}, 实际 $digest")
            return@withContext false
        }
        val staging = layout.rootfsStaging
        try {
            layout.runtimeData.mkdirs()
            deleteRecursively(staging)
            staging.mkdirs()
            context.assets.open(assetPath).use { raw ->
                TarArchiveInputStream(raw).use { tar ->
                    extract(tar, staging)
                }
            }
            prepareRuntimeDirs(staging)
            val old = layout.rootfs
            deleteRecursively(old)
            if (!staging.renameTo(old)) {
                onLog("无法替换 rootfs 目录")
                return@withContext false
            }
            AtomicFiles.writeText(layout.rootfsMarker, manifest.id)
            onLog("最小 rootfs 已安装 (${manifest.id}, ${manifest.unpackedBytes} bytes)")
            true
        } catch (t: Throwable) {
            onLog("解压 rootfs 失败: ${t.message ?: t.javaClass.simpleName}")
            runCatching { deleteRecursively(staging) }
            false
        }
    }

    private fun isInstalled(manifest: RootfsManifest): Boolean {
        val marker = AtomicFiles.readText(layout.rootfsMarker)?.trim()
        if (marker != manifest.id) return false
        if (!layout.rootfs.isDirectory) return false
        if (!File(layout.rootfs, "usr/bin/sh").exists()) return false
        if (!File(layout.rootfs, "usr/lib/aarch64-linux-gnu/libc.so.6").exists()) return false
        return true
    }

    private fun readManifest(): RootfsManifest? = runCatching {
        val raw = context.assets.open("rootfs/manifest.json").use { it.readBytes().toString(Charsets.UTF_8) }
        val json = JSONObject(raw)
        RootfsManifest(
            schemaVersion = json.optInt("schemaVersion", 1),
            id = json.getString("id"),
            abi = json.optString("abi", "arm64-v8a"),
            file = json.getString("file"),
            sha256 = json.getString("sha256"),
            sizeBytes = json.optLong("sizeBytes", 0L),
            unpackedBytes = json.optLong("unpackedBytes", 0L),
        )
    }.getOrNull()

    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extract(tar: TarArchiveInputStream, root: File) {
        val canonicalRoot = root.canonicalFile
        while (true) {
            val entry = tar.nextEntry ?: break
            val rawName = entry.name.trimStart('.', '/')
            if (rawName.isEmpty()) continue
            val target = File(root, rawName)
            val canonicalTarget = target.canonicalFile
            if (canonicalTarget != canonicalRoot && !canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) {
                throw IllegalStateException("rootfs 条目越界: ${entry.name}")
            }
            when {
                entry.isSymbolicLink -> {
                    target.parentFile?.mkdirs()
                    target.delete()
                    val linkTarget = entry.linkName
                    val resolved = if (linkTarget.startsWith("/")) {
                        linkTarget
                    } else {
                        linkTarget
                    }
                    Os.symlink(resolved, target.absolutePath)
                }
                entry.isDirectory -> {
                    target.mkdirs()
                    chmod(target, entry.mode and 0x1FF)
                }
                entry.isFile -> {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out ->
                        tar.copyTo(out)
                    }
                    chmod(target, entry.mode and 0x1FF)
                }
                // 其他类型（硬链接等）在最小 rootfs 中不存在，忽略。
            }
        }
    }

    private fun prepareRuntimeDirs(root: File) {
        listOf("root", "tmp", "proc", "sys", "dev", "var/tmp").forEach { path ->
            File(root, path).mkdirs()
        }
        chmod(File(root, "tmp"), 0x1FF)
    }

    private fun chmod(file: File, mode: Int) {
        runCatching { Os.chmod(file.absolutePath, mode) }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory && !file.isSymlink()) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    private fun File.isSymlink(): Boolean = runCatching {
        Os.lstat(absolutePath).st_mode and OsConstants.S_IFMT == OsConstants.S_IFLNK
    }.getOrDefault(false)
}
