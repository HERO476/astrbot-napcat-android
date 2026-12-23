package io.astrbot.android.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class DeltaPatchException(message: String) : Exception(message)

class DeltaPatchCancelledException : Exception("增量补丁合成已取消")

/**
 * Memory-bounded incremental APK patch format (block/CDC delta applied with zlib instruction stream).
 *
 * Layout:
 * - 88-byte header: magic "ASTP", format version (1), base size, target size, base SHA-256, target SHA-256;
 * - zlib stream of instructions:
 *   - COPY (1): varint old offset, varint length (copy bytes from installed APK);
 *   - LITERAL (2): varint length, raw bytes (changed bytes from patch);
 *   - END (0).
 *
 * Applier memory peak is a few fixed buffers (128 KiB copy buffer + 64 KiB zlib buffer + 128 KiB
 * compare buffer at generation time), independent of APK size. Target SHA-256 is computed while
 * streaming and must equal the header target SHA-256, otherwise the output is deleted.
 */
object DeltaPatchCodec {
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 'P'.code.toByte())
    const val FORMAT_VERSION = 1
    const val HEADER_BYTES = 4 + 4 + 8 + 8 + 32 + 32
    const val OP_END = 0
    const val OP_COPY = 1
    const val OP_LITERAL = 2
    const val IO_BUFFER_BYTES = 128 * 1024
    const val ZLIB_BUFFER_BYTES = 64 * 1024
    const val DEFAULT_MIN_CHUNK = 16 * 1024
    const val DEFAULT_AVG_CHUNK = 64 * 1024
    const val DEFAULT_MAX_CHUNK_BYTES = 128 * 1024

    private val GEAR = LongArray(256).also { table ->
        var x = 0x9E3779B97F4A7C15uL.toLong()
        for (i in 0 until 256) {
            x = x * 6364136223846793005L + 1442695040888963407L
            table[i] = x
        }
    }

    data class Header(
        val formatVersion: Int,
        val baseSize: Long,
        val targetSize: Long,
        val baseSha256: String,
        val targetSha256: String,
    )

    data class ApplyResult(
        val targetSize: Long,
        val targetSha256: String,
    )

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(IO_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return bytesToHex(digest.digest())
    }

    fun readHeader(patchFile: File): Header {
        if (!patchFile.isFile) throw DeltaPatchException("增量补丁文件不存在")
        return DataInputStream(BufferedInputStream(FileInputStream(patchFile), IO_BUFFER_BYTES)).use { readHeader(it) }
    }

    fun createPatch(
        baseFile: File,
        targetFile: File,
        patchFile: File,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Header {
        if (!baseFile.isFile || !targetFile.isFile) throw DeltaPatchException("基础或目标安装包不存在")
        val baseSize = baseFile.length()
        val targetSize = targetFile.length()
        if (baseSize <= 0L || targetSize <= 0L) throw DeltaPatchException("基础或目标安装包为空")
        patchFile.parentFile?.mkdirs()
        val tempInstructions = File(patchFile.parentFile ?: File("."), patchFile.name + ".instructions.tmp")
        val index = HashMap<Long, MutableList<ChunkRef>>()
        val baseDigest = MessageDigest.getInstance("SHA-256")
        var baseOffset = 0L
        chunkStream(baseFile.inputStream()) { buffer, length ->
            baseDigest.update(buffer, 0, length)
            val key = fnv1a64(buffer, length)
            val refs = index.getOrPut(key) { ArrayList(1) }
            if (refs.size < 4) refs.add(ChunkRef(baseOffset, length))
            baseOffset += length.toLong()
        }
        if (baseOffset != baseSize) throw DeltaPatchException("读取基础安装包大小不一致")
        val baseSha = bytesToHex(baseDigest.digest())
        val targetDigest = MessageDigest.getInstance("SHA-256")
        var targetWritten = 0L
        RandomAccessFile(baseFile, "r").use { baseRandom ->
            val oldBuffer = ByteArray(DEFAULT_MAX_CHUNK_BYTES)
            val out = DeflaterOutputStream(
                BufferedOutputStream(FileOutputStream(tempInstructions), IO_BUFFER_BYTES),
                Deflater(Deflater.DEFAULT_COMPRESSION),
                ZLIB_BUFFER_BYTES,
            )
            try {
                chunkStream(targetFile.inputStream()) { buffer, length ->
                    targetDigest.update(buffer, 0, length)
                    targetWritten += length.toLong()
                    val candidates = index[fnv1a64(buffer, length)]
                    val match = candidates?.firstOrNull { ref ->
                        ref.length == length && sameBytes(baseRandom, ref, buffer, oldBuffer)
                    }
                    if (match != null) {
                        out.write(OP_COPY)
                        writeVarLong(out, match.offset)
                        writeVarLong(out, match.length.toLong())
                    } else {
                        out.write(OP_LITERAL)
                        writeVarLong(out, length.toLong())
                        out.write(buffer, 0, length)
                    }
                    onProgress?.invoke(targetWritten, targetSize)
                }
                out.write(OP_END)
                out.flush()
            } finally {
                out.close()
            }
        }
        val targetSha = bytesToHex(targetDigest.digest())
        if (targetWritten != targetSize) {
            runCatching { tempInstructions.delete() }
            throw DeltaPatchException("读取目标安装包大小不一致")
        }
        val header = Header(FORMAT_VERSION, baseSize, targetSize, baseSha, targetSha)
        try {
            FileOutputStream(patchFile).use { raw ->
                val out = BufferedOutputStream(raw, IO_BUFFER_BYTES)
                out.write(MAGIC)
                writeInt(out, FORMAT_VERSION)
                writeLong(out, baseSize)
                writeLong(out, targetSize)
                out.write(hexToBytes(baseSha))
                out.write(hexToBytes(targetSha))
                FileInputStream(tempInstructions).use { input ->
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                }
                out.flush()
                raw.fd.sync()
            }
        } finally {
            runCatching { tempInstructions.delete() }
        }
        return header
    }

    fun applyPatch(
        baseFile: File,
        patchFile: File,
        outputFile: File,
        onProgress: ((Long, Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        expectedTargetSize: Long = -1L,
        expectedTargetSha256: String = "",
    ): ApplyResult {
        if (!baseFile.isFile) throw DeltaPatchException("已安装的基础安装包不存在")
        if (!patchFile.isFile) throw DeltaPatchException("增量补丁文件不存在")
        // Align patch header with manifest target fields BEFORE applying/writing output.
        val patchHeader = readHeader(patchFile)
        if (expectedTargetSize > 0L && patchHeader.targetSize != expectedTargetSize) {
            throw DeltaPatchException("补丁头目标大小与清单不一致")
        }
        if (expectedTargetSha256.isNotBlank()) {
            val expected = expectedTargetSha256.trim().lowercase()
            if (!Regex("^[0-9a-f]{64}$").matches(expected)) {
                throw DeltaPatchException("期望目标 SHA-256 格式非法")
            }
            if (!patchHeader.targetSha256.equals(expected, ignoreCase = true)) {
                throw DeltaPatchException("补丁头目标 SHA-256 与清单不一致")
            }
        }
        val baseLength = baseFile.length()
        if (baseLength != patchHeader.baseSize) {
            throw DeltaPatchException("基础安装包大小与补丁不一致")
        }
        val baseShaActual = sha256Hex(baseFile)
        if (!baseShaActual.equals(patchHeader.baseSha256, ignoreCase = true)) {
            throw DeltaPatchException("基础安装包 SHA-256 与补丁不一致")
        }
        var success = false
        try {
            BufferedInputStream(FileInputStream(patchFile), IO_BUFFER_BYTES).use { raw ->
                val data = DataInputStream(raw)
                val header = readHeader(data)
                if (baseLength != header.baseSize) {
                    throw DeltaPatchException("基础安装包大小与补丁不一致")
                }
                if (!baseShaActual.equals(header.baseSha256, ignoreCase = true)) {
                    throw DeltaPatchException("基础安装包 SHA-256 与补丁不一致")
                }
                outputFile.parentFile?.mkdirs()
                RandomAccessFile(baseFile, "r").use { baseRandom ->
                    FileOutputStream(outputFile).use { rawOut ->
                        val out = BufferedOutputStream(rawOut, IO_BUFFER_BYTES)
                        val digest = MessageDigest.getInstance("SHA-256")
                        val inflater = InflaterInputStream(data, Inflater(), ZLIB_BUFFER_BYTES)
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        var written = 0L
                        try {
                            while (true) {
                                if (isCancelled?.invoke() == true) throw DeltaPatchCancelledException()
                                val op = inflater.read()
                                if (op < 0) throw DeltaPatchException("增量补丁数据不完整")
                                when (op) {
                                    OP_END -> break
                                    OP_COPY -> {
                                        val offset = readVarLong(inflater)
                                        val length = readVarLong(inflater)
                                        if (offset < 0L || length < 0L ||
                                            offset > header.baseSize || length > header.baseSize - offset ||
                                            length > header.targetSize - written
                                        ) {
                                            throw DeltaPatchException("增量补丁 COPY 指令越界")
                                        }
                                        baseRandom.seek(offset)
                                        var remaining = length
                                        while (remaining > 0L) {
                                            if (isCancelled?.invoke() == true) throw DeltaPatchCancelledException()
                                            val want = minOf(buffer.size.toLong(), remaining).toInt()
                                            val count = baseRandom.read(buffer, 0, want)
                                            if (count < 0) throw DeltaPatchException("基础安装包读取不完整")
                                            out.write(buffer, 0, count)
                                            digest.update(buffer, 0, count)
                                            remaining -= count
                                            written += count
                                            onProgress?.invoke(written, header.targetSize)
                                        }
                                    }
                                    OP_LITERAL -> {
                                        val length = readVarLong(inflater)
                                        if (length < 0L || length > header.targetSize - written) {
                                            throw DeltaPatchException("增量补丁 LITERAL 指令越界")
                                        }
                                        var remaining = length
                                        while (remaining > 0L) {
                                            if (isCancelled?.invoke() == true) throw DeltaPatchCancelledException()
                                            val want = minOf(buffer.size.toLong(), remaining).toInt()
                                            val count = inflater.read(buffer, 0, want)
                                            if (count < 0) throw DeltaPatchException("增量补丁数据不完整")
                                            out.write(buffer, 0, count)
                                            digest.update(buffer, 0, count)
                                            remaining -= count
                                            written += count
                                            onProgress?.invoke(written, header.targetSize)
                                        }
                                    }
                                    else -> throw DeltaPatchException("增量补丁包含未知指令")
                                }
                            }
                            out.flush()
                            rawOut.fd.sync()
                            if (written != header.targetSize) {
                                throw DeltaPatchException("合成安装包大小与补丁不一致")
                            }
                            val actualSha = bytesToHex(digest.digest())
                            if (!actualSha.equals(header.targetSha256, ignoreCase = true)) {
                                throw DeltaPatchException("合成安装包 SHA-256 校验失败")
                            }
                            success = true
                            return ApplyResult(written, actualSha)
                        } finally {
                            runCatching { inflater.close() }
                        }
                    }
                }
            }
        } catch (cancelled: DeltaPatchCancelledException) {
            throw cancelled
        } catch (failure: DeltaPatchException) {
            throw failure
        } catch (failure: Exception) {
            throw DeltaPatchException("增量补丁合成失败：${failure.message ?: failure.javaClass.simpleName}")
        } finally {
            if (!success) runCatching { if (outputFile.exists()) outputFile.delete() }
        }
    }

    private data class ChunkRef(val offset: Long, val length: Int)

    private fun chunkStream(
        stream: InputStream,
        onChunk: (ByteArray, Int) -> Unit,
    ) {
        BufferedInputStream(stream, 1024 * 1024).use { input ->
            val buffer = ByteArray(DEFAULT_MAX_CHUNK_BYTES)
            var length = 0
            var hash = 0L
            val avgMask = (DEFAULT_AVG_CHUNK - 1).toLong()
            while (true) {
                val value = input.read()
                if (value < 0) {
                    if (length > 0) onChunk(buffer, length)
                    break
                }
                buffer[length++] = value.toByte()
                hash = (hash shl 1) + GEAR[value and 0xFF]
                if (length >= DEFAULT_MAX_CHUNK_BYTES ||
                    (length >= DEFAULT_MIN_CHUNK && (hash and avgMask) == 0L)
                ) {
                    onChunk(buffer, length)
                    length = 0
                    hash = 0L
                }
            }
        }
    }

    private fun fnv1a64(buffer: ByteArray, length: Int): Long {
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (i in 0 until length) {
            hash = hash xor (buffer[i].toLong() and 0xFF)
            hash *= 0x100000001b3L
        }
        return hash
    }

    private fun sameBytes(
        baseRandom: RandomAccessFile,
        ref: ChunkRef,
        target: ByteArray,
        oldBuffer: ByteArray,
    ): Boolean {
        baseRandom.seek(ref.offset)
        var remaining = ref.length
        var position = 0
        while (remaining > 0) {
            val want = minOf(oldBuffer.size, remaining)
            val count = baseRandom.read(oldBuffer, 0, want)
            if (count < 0) return false
            for (i in 0 until count) {
                if (oldBuffer[i] != target[position + i]) return false
            }
            position += count
            remaining -= count
        }
        return true
    }

    private fun readHeader(input: DataInputStream): Header {
        val magic = ByteArray(4)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw DeltaPatchException("不是有效的增量补丁文件")
        val version = input.readInt()
        if (version != FORMAT_VERSION) throw DeltaPatchException("不支持的增量补丁版本：$version")
        val baseSize = input.readLong()
        val targetSize = input.readLong()
        if (baseSize <= 0L || targetSize <= 0L) throw DeltaPatchException("增量补丁大小信息非法")
        val baseSha = ByteArray(32).also { input.readFully(it) }
        val targetSha = ByteArray(32).also { input.readFully(it) }
        return Header(version, baseSize, targetSize, bytesToHex(baseSha), bytesToHex(targetSha))
    }

    private fun writeVarLong(output: OutputStream, value: Long) {
        require(value >= 0L) { "negative varint" }
        var v = value
        while (v >= 0x80L) {
            output.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        output.write(v.toInt())
    }

    internal fun readVarLong(input: InputStream): Long {
        var result = 0L
        var shift = 0
        for (index in 0 until 9) {
            val b = input.read()
            if (b < 0) throw DeltaPatchException("增量补丁数据不完整")
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        // 9 bytes carry 63 bits; any continuation requiring a 10th byte overflows signed Long.
        throw DeltaPatchException("增量补丁变长整数溢出（拒绝第 10 字节）")
    }

    private fun writeInt(output: OutputStream, value: Int) {
        output.write((value ushr 24) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
    }

    private fun writeLong(output: OutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) output.write(((value ushr shift) and 0xFF).toInt())
    }

    private fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray {
        if (hex.length != 64) throw DeltaPatchException("SHA-256 十六进制长度非法")
        return ByteArray(32) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
