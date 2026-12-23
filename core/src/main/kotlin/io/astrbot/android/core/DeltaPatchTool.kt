package io.astrbot.android.core

import java.io.File
import kotlin.system.exitProcess

/**
 * Small CLI for release delta-patch generation/verification:
 *   create <base.apk> <target.apk> <patch.astp>
 *   apply  <base.apk> <patch.astp> <output.apk> [expectedSha256]
 *   header <patch.astp>
 */
object DeltaPatchTool {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            when (args.firstOrNull()) {
                "create" -> {
                    if (args.size != 4) usage()
                    val base = File(args[1])
                    val target = File(args[2])
                    val patch = File(args[3])
                    val started = System.nanoTime()
                    val header = DeltaPatchCodec.createPatch(base, target, patch)
                    val elapsed = (System.nanoTime() - started) / 1_000_000L
                    println(
                        "CREATE base=${base.length()} target=${header.targetSize} patch=${patch.length()} " +
                            "baseSha256=${header.baseSha256} targetSha256=${header.targetSha256} elapsedMs=$elapsed",
                    )
                }
                "apply" -> {
                    if (args.size !in 4..5) usage()
                    val base = File(args[1])
                    val patch = File(args[2])
                    val output = File(args[3])
                    val expected = args.getOrNull(4)?.trim()?.lowercase().orEmpty()
                    val started = System.nanoTime()
                    val result = DeltaPatchCodec.applyPatch(base, patch, output)
                    val elapsed = (System.nanoTime() - started) / 1_000_000L
                    if (expected.isNotBlank() && !result.targetSha256.equals(expected, ignoreCase = true)) {
                        throw DeltaPatchException("apply 输出 SHA-256 与期望不一致：${result.targetSha256} != $expected")
                    }
                    println(
                        "APPLY output=${output.length()} sha256=${result.targetSha256} " +
                            "targetSize=${result.targetSize} elapsedMs=$elapsed" +
                            if (expected.isNotBlank()) " expectedMatched=true" else "",
                    )
                }
                "header" -> {
                    if (args.size != 2) usage()
                    val header = DeltaPatchCodec.readHeader(File(args[1]))
                    println(
                        "HEADER version=${header.formatVersion} baseSize=${header.baseSize} targetSize=${header.targetSize} " +
                            "baseSha256=${header.baseSha256} targetSha256=${header.targetSha256}",
                    )
                }
                else -> usage()
            }
        } catch (failure: Throwable) {
            System.err.println("DELTA_TOOL_ERROR ${failure.javaClass.simpleName}: ${failure.message}")
            exitProcess(1)
        }
    }

    private fun usage(): Nothing {
        System.err.println("usage: create <base.apk> <target.apk> <patch.astp> | apply <base.apk> <patch.astp> <output.apk> [expectedSha256] | header <patch.astp>")
        exitProcess(2)
    }
}
