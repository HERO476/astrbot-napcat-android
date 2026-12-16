package io.github.hero476.astrbot.core.storage

import java.io.File
import java.io.FileOutputStream

object AtomicFiles {
    fun writeText(target: File, content: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IllegalStateException("无法写入文件: ${target.absolutePath}")
            }
        }
    }

    fun readText(target: File): String? {
        if (!target.isFile) return null
        return runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
    }
}
