package io.astrbot.android.core

/** Patch offer parsed from a Release `patches.json` asset. */
data class DeltaPatchDescriptor(
    val baseVersion: String,
    val patchAssetName: String,
    val patchUrl: String,
    val patchSha256: String,
    val patchSize: Long,
    val targetApkSha256: String,
)

data class DeltaUpdateDecision(
    val useDelta: Boolean,
    val fallbackReason: String = "",
    val lowMemoryDevice: Boolean = false,
)

/**
 * Pure policy for incremental APK updates: manifest eligibility, space gate and low-memory
 * decision. Patch itself is streamed by [DeltaPatchCodec] with a tiny fixed memory footprint.
 */
object DeltaUpdatePolicy {
    /** old APK + new APK + patch + this safety margin must fit before choosing delta. */
    const val PATCH_SPACE_MARGIN_BYTES = 2L * 1024 * 1024 * 1024
    const val LOW_RAM_TOTAL_MEMORY_BYTES = 3L * 1024 * 1024 * 1024
    const val MIN_APPLY_HEAP_BYTES = 32L * 1024 * 1024
    const val MAX_BASELINE_PATCHES = 3

    const val REASON_SPACE = "空间不足"
    const val REASON_PATCH_UNAVAILABLE = "补丁不可用"
    const val REASON_VERIFY_FAILED = "校验失败"
    const val REASON_MEMORY = "内存不足"

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    fun requiredSpace(baseApkSize: Long, targetApkSize: Long, patchSize: Long): Long {
        val base = baseApkSize.coerceAtLeast(0L)
        val target = targetApkSize.coerceAtLeast(0L)
        val patch = patchSize.coerceAtLeast(0L)
        val total = base + target
        if (total < base || total < target) return Long.MAX_VALUE
        val withPatch = total + patch
        if (withPatch < total) return Long.MAX_VALUE
        if (withPatch > Long.MAX_VALUE - PATCH_SPACE_MARGIN_BYTES) return Long.MAX_VALUE
        return withPatch + PATCH_SPACE_MARGIN_BYTES
    }

    fun hasEnoughSpace(
        availableBytes: Long,
        baseApkSize: Long,
        targetApkSize: Long,
        patchSize: Long,
    ): Boolean {
        if (availableBytes <= 0L || baseApkSize <= 0L || targetApkSize <= 0L || patchSize <= 0L) return false
        return availableBytes >= requiredSpace(baseApkSize, targetApkSize, patchSize)
    }

    /**
     * Low-memory device definition used for reporting/decisions: Android's isLowRamDevice flag
     * or total RAM below 3 GiB. The streaming patch codec keeps peak native memory far below the
     * 512 MiB target, so low-RAM devices may still use delta when the space gate passes; only a
     * tiny Java heap (<32 MiB) or an apply failure falls back to the full APK.
     */
    fun isLowMemoryDevice(isLowRamDevice: Boolean, totalMemoryBytes: Long): Boolean =
        isLowRamDevice || totalMemoryBytes in 1 until LOW_RAM_TOTAL_MEMORY_BYTES

    fun hasEnoughHeap(maxHeapBytes: Long): Boolean = maxHeapBytes >= MIN_APPLY_HEAP_BYTES

    fun decide(
        descriptor: DeltaPatchDescriptor?,
        currentVersion: String,
        targetVersion: String,
        expectedTargetSha256: String,
        baseApkSize: Long,
        targetApkSize: Long,
        availableBytes: Long,
        maxHeapBytes: Long,
        isLowMemoryDevice: Boolean = false,
    ): DeltaUpdateDecision {
        fun full(reason: String) = DeltaUpdateDecision(false, reason, isLowMemoryDevice)
        fun delta() = DeltaUpdateDecision(true, "", isLowMemoryDevice)
        if (descriptor == null) return full(REASON_PATCH_UNAVAILABLE)
        if (normalizeVersion(descriptor.baseVersion) != normalizeVersion(currentVersion)) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (normalizeVersion(targetVersion).isBlank() ||
            !UpdateMultiSourcePolicy.isValidExpectedSha256(descriptor.patchSha256) ||
            !UpdateMultiSourcePolicy.isValidExpectedSha256(descriptor.targetApkSha256) ||
            !UpdateMultiSourcePolicy.isValidExpectedSha256(expectedTargetSha256)
        ) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (!descriptor.targetApkSha256.trim().equals(expectedTargetSha256.trim(), ignoreCase = true)) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (descriptor.patchUrl.isBlank() || !descriptor.patchUrl.startsWith("https://") ||
            descriptor.patchUrl.length > 4096
        ) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (descriptor.patchAssetName.isBlank() || descriptor.patchAssetName.length > 200) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (descriptor.patchSize <= 0L || baseApkSize <= 0L || targetApkSize <= 0L) {
            return full(REASON_PATCH_UNAVAILABLE)
        }
        if (!hasEnoughSpace(availableBytes, baseApkSize, targetApkSize, descriptor.patchSize)) {
            return full(REASON_SPACE)
        }
        if (!hasEnoughHeap(maxHeapBytes)) {
            return full(REASON_MEMORY)
        }
        return delta()
    }

    fun fallbackReasonForMessage(message: String): String = when {
        message.contains("空间") || message.contains("存储") -> REASON_SPACE
        message.contains("校验") || message.contains("SHA-256") || message.contains("不一致") ||
            message.contains("签名") || message.contains("版本") || message.contains("损坏") -> REASON_VERIFY_FAILED
        else -> REASON_PATCH_UNAVAILABLE
    }

    /** Release hosting policy: patches are generated for at most the latest 3 baseline versions. */
    fun selectRecentBaselines(baselines: List<String>, max: Int = MAX_BASELINE_PATCHES): List<String> =
        baselines.map(::normalizeVersion).filter { it.isNotBlank() }.distinct().take(max.coerceAtLeast(0))
}
