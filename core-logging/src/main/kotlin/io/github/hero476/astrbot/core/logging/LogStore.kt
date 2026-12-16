package io.github.hero476.astrbot.core.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class LogLine(
    val seq: Long,
    val timeMillis: Long,
    val source: String,
    val text: String,
)

/**
 * 进程内日志环形缓冲，供 UI 订阅；可选同步写入轮转日志文件。
 */
class LogStore(
    private val file: File? = null,
    private val capacity: Int = 400,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val sequence = AtomicLong(0)
    private val lock = Any()
    private val buffer = ArrayDeque<LogLine>()
    private val mutableLines = MutableStateFlow<List<LogLine>>(emptyList())
    private val rotator: RotatingLog? = file?.let { RotatingLog(it.parentFile, it) }

    val lines: StateFlow<List<LogLine>> = mutableLines.asStateFlow()

    fun append(source: String, text: String) {
        val cleaned = SecretRedactor.redact(text).trimEnd('\r')
        synchronized(lock) {
            val line = LogLine(sequence.incrementAndGet(), clock(), source, cleaned)
            buffer.addLast(line)
            while (buffer.size > capacity) buffer.removeFirst()
            mutableLines.value = buffer.toList()
            runCatching { rotator?.appendLine("${line.timeMillis} [${line.source}] ${line.text}") }
        }
    }

    fun appendBlock(source: String, block: String) {
        if (block.isEmpty()) return
        block.split('\n').forEach { append(source, it) }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            mutableLines.value = emptyList()
        }
    }

    /** 测试辅助：重置序号与内容。 */
    fun resetForTest() {
        synchronized(lock) {
            sequence.set(0)
            buffer.clear()
            mutableLines.value = emptyList()
        }
    }
}
