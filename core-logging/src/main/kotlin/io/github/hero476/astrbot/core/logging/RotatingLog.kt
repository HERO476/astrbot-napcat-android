package io.github.hero476.astrbot.core.logging

import java.io.File
import java.io.FileOutputStream

/**
 * 按大小轮转的纯文本日志。写入失败静默忽略，不阻塞运行时。
 */
class RotatingLog(
    private val directory: File?,
    private val target: File,
    private val maxBytes: Long = 256 * 1024,
    private val archives: Int = 2,
) {
    fun appendLine(line: String) {
        val dir = directory ?: return
        if (!dir.exists() && !dir.mkdirs()) return
        if (target.exists() && target.length() + line.length + 1 > maxBytes) {
            rotate()
        }
        FileOutputStream(target, true).use { out ->
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
        }
    }

    private fun rotate() {
        val parent = target.parentFile ?: return
        val base = target.name
        if (archives <= 0) {
            target.delete()
            return
        }
        File(parent, "$base.${archives - 1}").delete()
        for (index in archives - 1 downTo 1) {
            val from = File(parent, if (index == 1) base else "$base.${index - 1}")
            val to = File(parent, "$base.$index")
            if (from.exists()) {
                to.delete()
                from.renameTo(to)
            }
        }
        target.delete()
    }
}
