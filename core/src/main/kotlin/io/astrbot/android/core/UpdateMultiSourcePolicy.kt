package io.astrbot.android.core

import java.util.Locale

enum class UpdateResumeMode { FRESH, REUSE_TASK, RANGE }

data class UpdateResumePlan(
    val mode: UpdateResumeMode,
    val offsetBytes: Long = 0L,
    val rangeHeader: String = "",
)

enum class UpdateResumeLayout { FULL_REMAINDER, APPEND_TO_BASE, INVALID }

/**
 * Pure multi-source fallback and HTTP Range resume policy for in-app updates:
 * - ordered candidates: probe-valid mirrors by latency first, GitHub direct fixed last as fallback;
 * - each source is attempted at most once per update; failed URLs are excluded from future picks;
 * - active DownloadManager tasks are reused (DownloadManager resumes them internally);
 * - same-URL retries/recovery with an incomplete local file prefer an HTTP Range remainder download;
 * - expected SHA-256 must come from a traceable source and is mandatory before installation.
 */
object UpdateMultiSourcePolicy {
    const val SHA256_SOURCE_RELEASE_ASSET = "Release asset .sha256"
    const val SHA256_SOURCE_BUILTIN_MANIFEST = "内置校验清单"

    fun orderCandidates(
        candidates: List<UpdateDownloadCandidate>,
        outcomes: Map<String, UpdateDownloadProbeOutcome>,
    ): List<UpdateDownloadCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val direct = candidates.firstOrNull { it.kind == UpdateDownloadSourceKind.DIRECT } ?: candidates.first()
        val indexByUrl = candidates.withIndex().associate { it.value.url to it.index }
        val validMirrors = candidates
            .filter { it.kind == UpdateDownloadSourceKind.MIRROR && it.url != direct.url }
            .mapNotNull { candidate ->
                val outcome = outcomes[candidate.url] ?: return@mapNotNull null
                if (!outcome.valid) null else candidate to outcome.elapsedMs
            }
            .sortedWith(compareBy({ it.second }, { indexByUrl[it.first.url] ?: Int.MAX_VALUE }))
            .map { it.first }
        // Direct is never reordered by probe latency: it is always the final fallback slot.
        val ordered = mutableListOf<UpdateDownloadCandidate>()
        ordered += validMirrors
        ordered += direct
        return ordered.distinctBy { it.url }
    }

    fun failedAfter(failed: List<String>, url: String): List<String> {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return failed.distinct()
        return (failed + trimmed).distinct()
    }

    fun nextSource(
        sources: List<UpdateDownloadCandidate>,
        failedUrls: List<String>,
    ): UpdateDownloadCandidate? {
        val failed = failedUrls.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        return sources.firstOrNull { it.url.isNotBlank() && it.url !in failed }
    }

    fun isValidPartial(partialBytes: Long, expectedSize: Long): Boolean =
        expectedSize > 0L && partialBytes in 1 until expectedSize

    fun rangeHeader(offsetBytes: Long): String =
        if (offsetBytes > 0L) "bytes=$offsetBytes-" else ""

    /**
     * Active DownloadManager tasks already resume via the platform's own Range bookkeeping,
     * so reuse them; only a fresh enqueue for the same source with a local partial asks for Range.
     */
    fun resumePlan(
        existingDownloadId: Long,
        existingTaskActive: Boolean,
        sameSource: Boolean,
        partialBytes: Long,
        expectedSize: Long,
    ): UpdateResumePlan {
        if (existingDownloadId > 0L && existingTaskActive) {
            return UpdateResumePlan(UpdateResumeMode.REUSE_TASK)
        }
        if (sameSource && isValidPartial(partialBytes, expectedSize)) {
            return UpdateResumePlan(
                mode = UpdateResumeMode.RANGE,
                offsetBytes = partialBytes,
                rangeHeader = rangeHeader(partialBytes),
            )
        }
        return UpdateResumePlan(UpdateResumeMode.FRESH)
    }

    /**
     * DownloadManager downloads the Range remainder into its own target; a server may honor 206
     * (append remainder) or ignore Range and return 200 full content (use the full remainder file).
     * Anything else is rejected and the source is marked failed.
     */
    fun classifyResumeFiles(baseBytes: Long, remainderBytes: Long, expectedSize: Long): UpdateResumeLayout {
        if (expectedSize <= 0L || remainderBytes <= 0L) return UpdateResumeLayout.INVALID
        if (remainderBytes == expectedSize) return UpdateResumeLayout.FULL_REMAINDER
        if (baseBytes > 0L && baseBytes + remainderBytes == expectedSize) return UpdateResumeLayout.APPEND_TO_BASE
        return UpdateResumeLayout.INVALID
    }

    fun isValidExpectedSha256(sha256: String): Boolean =
        UpdateDownloadAccelerationPolicy.isValidSha256(sha256)

    fun sha256SourceLabel(source: String): String {
        val trimmed = source.trim()
        if (trimmed.isBlank()) return ""
        val lowered = trimmed.lowercase(Locale.US)
        return when {
            lowered.contains("release") && lowered.contains("sha256") -> SHA256_SOURCE_RELEASE_ASSET
            lowered.contains("built") || lowered.contains("manifest") || lowered.contains("内置") -> SHA256_SOURCE_BUILTIN_MANIFEST
            else -> trimmed
        }
    }
}
