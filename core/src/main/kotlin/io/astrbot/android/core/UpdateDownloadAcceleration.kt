package io.astrbot.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.Locale

enum class UpdateDownloadSourceKind(val id: String, val label: String) {
    DIRECT("direct", "GitHub 直连"),
    MIRROR("mirror", "镜像加速"),
}

data class UpdateDownloadCandidate(
    val url: String,
    val kind: UpdateDownloadSourceKind,
    val mirrorHost: String = "",
    val label: String = kind.label,
)

data class UpdateDownloadProbeInput(
    val statusCode: Int,
    val contentRange: String? = null,
    val contentLength: Long? = null,
    val contentType: String? = null,
    val bodyPrefix: ByteArray? = null,
    val bodyBytesRead: Long = 0L,
)

data class UpdateDownloadProbeValidation(val valid: Boolean, val reason: String = "")

data class UpdateDownloadProbeOutcome(
    val valid: Boolean,
    val elapsedMs: Long,
    val message: String = "",
)

/**
 * Pure policy for in-app update download acceleration:
 * - mirror candidates are only built from the original public GitHub Release asset URL;
 * - mirrors require a Release SHA-256 and known file size;
 * - probes validate 200/206, Content-Range/Content-Length against the Release size, non-HTML body;
 * - fastest valid candidate wins, with GitHub direct as the fallback when every probe fails.
 */
object UpdateDownloadAccelerationPolicy {
    const val PROBE_TOTAL_BUDGET_MS = 6_000L
    const val PROBE_BYTES = 64 * 1024

    /** Public GitHub acceleration mirrors; none is mandatory and direct is always the fallback. */
    val MIRROR_PREFIXES: List<String> = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://mirror.ghproxy.com/",
    )

    private val SHA256 = Regex("^[0-9a-fA-F]{64}$")
    private val CONTENT_RANGE = Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$")

    fun isValidSha256(value: String): Boolean = SHA256.matches(value.trim())

    fun isEligiblePublicReleaseUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://") || trimmed.length > 4096) return false
        return runCatching {
            val uri = URI(trimmed)
            if (!uri.scheme.equals("https", ignoreCase = true)) return@runCatching false
            if (!uri.host.equals("github.com", ignoreCase = true)) return@runCatching false
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return@runCatching false
            if (uri.port != -1 && uri.port != 443) return@runCatching false
            val rawPath = uri.rawPath ?: return@runCatching false
            if (!rawPath.startsWith("/")) return@runCatching false
            val segments = rawPath.substring(1).split('/')
            // Exact GitHub public release asset path:
            // https://github.com/<owner>/<repo>/releases/download/<tag>/<asset>
            if (segments.size != 6) return@runCatching false
            val owner = segments[0]
            val repo = segments[1]
            val tag = segments[4]
            val asset = segments[5]
            if (owner.isBlank() || repo.isBlank() || tag.isBlank() || asset.isBlank()) return@runCatching false
            if (segments[2] != "releases" || segments[3] != "download") return@runCatching false
            if (segments.any { it == "." || it == ".." || it.contains("..") || it.contains('\\') }) return@runCatching false
            true
        }.getOrDefault(false)
    }

    fun candidates(
        directUrl: String,
        sha256: String,
        size: Long,
        enabled: Boolean,
    ): List<UpdateDownloadCandidate> {
        val direct = directUrl.trim()
        val directCandidate = UpdateDownloadCandidate(
            url = direct,
            kind = UpdateDownloadSourceKind.DIRECT,
            label = UpdateDownloadSourceKind.DIRECT.label,
        )
        if (!enabled || !isValidSha256(sha256) || size <= 0L || !isEligiblePublicReleaseUrl(direct)) {
            return listOf(directCandidate)
        }
        val mirrors = MIRROR_PREFIXES.mapNotNull { prefix ->
            val host = runCatching { URI(prefix).host }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val base = prefix.trimEnd('/') + "/"
            UpdateDownloadCandidate(
                url = base + direct,
                kind = UpdateDownloadSourceKind.MIRROR,
                mirrorHost = host,
                label = "镜像加速（$host）",
            )
        }.filter { it.url != direct }
        return listOf(directCandidate) + mirrors
    }

    fun validateProbe(
        input: UpdateDownloadProbeInput,
        expectedSize: Long,
        requestedBytes: Int = PROBE_BYTES,
    ): UpdateDownloadProbeValidation {
        if (expectedSize <= 0L) return UpdateDownloadProbeValidation(false, "缺少 Release 文件大小")
        if (requestedBytes <= 0) return UpdateDownloadProbeValidation(false, "探测长度无效")
        val code = input.statusCode
        if (code != 206 && code != 200) {
            return UpdateDownloadProbeValidation(false, "HTTP $code")
        }
        val contentType = input.contentType.orEmpty().lowercase(Locale.US)
        if (contentType.contains("text/html") || contentType.contains("application/xhtml")) {
            return UpdateDownloadProbeValidation(false, "返回 HTML 页面")
        }
        val prefix = input.bodyPrefix
            ?.let { bytes -> String(bytes.take(1024).toByteArray(), Charsets.UTF_8) }
            ?.trim()
            ?.lowercase(Locale.US)
            .orEmpty()
        if (prefix.startsWith("<!doctype html") || prefix.startsWith("<html") ||
            prefix.contains("<html") || prefix.contains("<body") || prefix.contains("<head")
        ) {
            return UpdateDownloadProbeValidation(false, "返回 HTML 页面")
        }
        if (input.bodyBytesRead <= 0L) {
            return UpdateDownloadProbeValidation(false, "响应为空")
        }
        val expectedBodyRead = minOf(expectedSize, requestedBytes.toLong()).coerceAtLeast(1L)
        if (code == 200) {
            val length = input.contentLength
            if (length == null || length != expectedSize) {
                return UpdateDownloadProbeValidation(false, "Content-Length 与 Release 大小不一致")
            }
            if (input.bodyBytesRead < expectedBodyRead) {
                return UpdateDownloadProbeValidation(false, "响应体被截断")
            }
            return UpdateDownloadProbeValidation(true)
        }
        val match = CONTENT_RANGE.matchEntire(input.contentRange?.trim().orEmpty())
            ?: return UpdateDownloadProbeValidation(false, "缺少有效 Content-Range")
        val start = match.groupValues[1].toLongOrNull()
            ?: return UpdateDownloadProbeValidation(false, "Content-Range 起点无效")
        val end = match.groupValues[2].toLongOrNull()
            ?: return UpdateDownloadProbeValidation(false, "Content-Range 终点无效")
        val total = match.groupValues[3].toLongOrNull()
        if (start != 0L) return UpdateDownloadProbeValidation(false, "Content-Range 起点异常")
        if (end < start) return UpdateDownloadProbeValidation(false, "Content-Range 范围无效")
        if (total == null || total != expectedSize) {
            return UpdateDownloadProbeValidation(false, "Content-Range 总大小与 Release 不一致")
        }
        if (end >= expectedSize) return UpdateDownloadProbeValidation(false, "Content-Range 超出 Release 大小")
        val rangeLength = end - start + 1
        if (rangeLength > requestedBytes.toLong()) {
            return UpdateDownloadProbeValidation(false, "Content-Range 段超过探测范围")
        }
        if (input.contentLength != null && input.contentLength != rangeLength) {
            return UpdateDownloadProbeValidation(false, "Content-Length 与 Content-Range 不一致")
        }
        if (input.contentLength != null && input.bodyBytesRead != input.contentLength) {
            return UpdateDownloadProbeValidation(false, "响应体长度与 Content-Length 不一致")
        }
        if (input.bodyBytesRead < rangeLength) {
            return UpdateDownloadProbeValidation(false, "响应体被截断")
        }
        return UpdateDownloadProbeValidation(true)
    }

    suspend fun selectFastest(
        candidates: List<UpdateDownloadCandidate>,
        budgetMs: Long = PROBE_TOTAL_BUDGET_MS,
        probe: suspend (UpdateDownloadCandidate) -> UpdateDownloadProbeOutcome,
    ): UpdateDownloadCandidate? {
        if (candidates.isEmpty()) return null
        return coroutineScope {
            val channel = Channel<Pair<UpdateDownloadCandidate, UpdateDownloadProbeOutcome>>(candidates.size)
            val jobs = candidates.map { candidate ->
                launch {
                    val outcome = try {
                        probe(candidate)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (t: Throwable) {
                        UpdateDownloadProbeOutcome(false, Long.MAX_VALUE, t.message ?: t.javaClass.simpleName)
                    }
                    channel.trySend(candidate to outcome)
                }
            }
            val received = mutableListOf<Pair<UpdateDownloadCandidate, UpdateDownloadProbeOutcome>>()
            withTimeoutOrNull(budgetMs.coerceAtLeast(1L)) {
                repeat(candidates.size) {
                    received += channel.receive()
                }
            }
            jobs.forEach { it.cancel() }
            channel.close()
            received.asSequence()
                .filter { it.second.valid }
                .minByOrNull { it.second.elapsedMs }
                ?.first
        }
    }

    suspend fun selectSource(
        candidates: List<UpdateDownloadCandidate>,
        budgetMs: Long = PROBE_TOTAL_BUDGET_MS,
        probe: suspend (UpdateDownloadCandidate) -> UpdateDownloadProbeOutcome,
    ): UpdateDownloadCandidate {
        val direct = candidates.firstOrNull { it.kind == UpdateDownloadSourceKind.DIRECT } ?: candidates.first()
        if (candidates.size <= 1) return direct
        return selectFastest(candidates, budgetMs, probe) ?: direct
    }

    fun canRetryDirect(sourceKind: String, mirrorRetryDone: Boolean, directUrl: String): Boolean =
        sourceKind == UpdateDownloadSourceKind.MIRROR.id && !mirrorRetryDone && isEligiblePublicReleaseUrl(directUrl)

    /** Pure ordered source list: valid probes by latency, with GitHub direct retained as fallback. */
    fun orderedCandidates(
        candidates: List<UpdateDownloadCandidate>,
        outcomes: Map<String, UpdateDownloadProbeOutcome>,
    ): List<UpdateDownloadCandidate> = UpdateMultiSourcePolicy.orderCandidates(candidates, outcomes)

    /**
     * Probes mirror candidates once (direct is fixed last fallback and never reordered by latency)
     * and returns the complete ordered fallback list for this update.
     * Direct-only candidate lists never probe, mirroring the existing acceleration policy.
     */
    suspend fun selectSources(
        candidates: List<UpdateDownloadCandidate>,
        budgetMs: Long = PROBE_TOTAL_BUDGET_MS,
        probe: suspend (UpdateDownloadCandidate) -> UpdateDownloadProbeOutcome,
    ): List<UpdateDownloadCandidate> {
        if (candidates.isEmpty()) return emptyList()
        if (candidates.size <= 1) return candidates
        val probeCandidates = candidates.filter { it.kind == UpdateDownloadSourceKind.MIRROR }
        if (probeCandidates.isEmpty()) return candidates
        val outcomes = coroutineScope {
            val channel = Channel<Pair<UpdateDownloadCandidate, UpdateDownloadProbeOutcome>>(probeCandidates.size)
            val jobs = probeCandidates.map { candidate ->
                launch {
                    val outcome = try {
                        probe(candidate)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (t: Throwable) {
                        UpdateDownloadProbeOutcome(false, Long.MAX_VALUE, t.message ?: t.javaClass.simpleName)
                    }
                    channel.trySend(candidate to outcome)
                }
            }
            val received = mutableListOf<Pair<UpdateDownloadCandidate, UpdateDownloadProbeOutcome>>()
            withTimeoutOrNull(budgetMs.coerceAtLeast(1L)) {
                repeat(probeCandidates.size) {
                    received += channel.receive()
                }
            }
            jobs.forEach { it.cancel() }
            channel.close()
            received.associate { it.first.url to it.second }
        }
        return UpdateMultiSourcePolicy.orderCandidates(candidates, outcomes)
    }
}
