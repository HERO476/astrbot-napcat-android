package io.astrbot.android

import io.astrbot.android.core.CompanionReleaseAsset
import io.astrbot.android.core.CompanionReleaseAssetSelector
import io.astrbot.android.core.CompanionReleaseCandidate
import io.astrbot.android.core.CompanionReleasePager
import io.astrbot.android.core.DeltaPatchDescriptor
import io.astrbot.android.core.CompanionReleaseSelector
import io.astrbot.android.core.CompanionVersion
import io.astrbot.android.core.UpdateMultiSourcePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Cancellable GitHub release-list fetcher. Uses OkHttp enqueue + invokeOnCancellation so a
 * cancelled check aborts the socket immediately instead of waiting for the 20s call timeout.
 */
internal class CompanionReleaseFetcher(
    private val client: OkHttpClient,
    private val releasesUrl: String,
    private val releasePage: String,
    private val currentVersion: String,
    private val userAgent: String,
) {
    suspend fun fetch(): CompanionUpdateResult {
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<CompanionReleaseCandidate>()
        var page = 1
        var lastHttpCode: Int? = null
        while (true) {
            val request = Request.Builder().url("$releasesUrl&page=$page")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", userAgent)
                .build()
            val response = executeCancellable(request)
            try {
                val code = response.code
                lastHttpCode = code
                if (code == 401) {
                    return CompanionUpdateResult("error", "GitHub 返回 HTTP 401：未授权或请求被拒绝，请稍后重试",
                        releaseUrl = releasePage, checkedAtMillis = now, httpCode = code)
                }
                if (code == 403 || code == 429) {
                    val remaining = response.header("X-RateLimit-Remaining")
                    val reset = response.header("X-RateLimit-Reset")?.toLongOrNull()
                    val retryAfter = response.header("Retry-After")?.toLongOrNull()
                    val limited = code == 429 || remaining == "0" || retryAfter != null
                    val waitText = when {
                        retryAfter != null -> "，请 ${retryAfter} 秒后重试"
                        reset != null && reset * 1000L > now -> "，约 ${((reset * 1000L - now) / 60000L).coerceAtLeast(1)} 分钟后重置"
                        else -> ""
                    }
                    val message = if (limited) {
                        "GitHub API 限流（HTTP $code）$waitText；请稍后重试，或点击「前往 GitHub」打开发布页"
                    } else {
                        "GitHub 返回 HTTP $code：无权限或仓库不可访问，可打开发布页查看"
                    }
                    return CompanionUpdateResult("error", message, releaseUrl = releasePage,
                        checkedAtMillis = now, httpCode = code, rateLimited = limited)
                }
                if (code == 404) {
                    return CompanionUpdateResult("error", "检查更新失败：仓库或 Release 不存在（HTTP 404）",
                        releaseUrl = releasePage, checkedAtMillis = now, httpCode = code)
                }
                if (!response.isSuccessful) {
                    return CompanionUpdateResult("error", "检查更新失败：HTTP $code", releaseUrl = releasePage,
                        checkedAtMillis = now, httpCode = code)
                }
                val bodyText = response.body?.string().orEmpty()
                val array = runCatching { JSONArray(bodyText) }.getOrNull()
                    ?: return CompanionUpdateResult("error", "无法解析 GitHub Release 列表（第 $page 页）", releaseUrl = releasePage,
                        checkedAtMillis = now, httpCode = code)
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    candidates.add(
                        CompanionReleaseCandidate(
                            tag = json.optString("tag_name").trim(),
                            name = json.optString("name").trim(),
                            notes = json.optString("body").take(8000),
                            url = json.optString("html_url").ifBlank { releasePage },
                            prerelease = json.optBoolean("prerelease", false),
                            draft = json.optBoolean("draft", false),
                            assets = parseAssets(json),
                        ),
                    )
                }
                val link = response.header("Link")
                val received = array.length()
                val next = CompanionReleasePager.nextPage(link, page, received)
                if (next == null) break
                page = next
            } finally {
                response.close()
            }
        }
        val best = CompanionReleaseSelector.selectHighest(candidates)
            ?: return CompanionUpdateResult(
                "error",
                "未找到 1.0.x 版本线的 Release（已忽略 legacy tag 与 draft）；可打开发布页查看",
                releaseUrl = releasePage,
                checkedAtMillis = now,
                httpCode = lastHttpCode,
            )
        val tag = best.tag
        val name = best.name.ifBlank { tag }
        val hasUpdate = CompanionVersion.isNewer(tag, currentVersion)
        val selectedApk = if (hasUpdate) CompanionReleaseAssetSelector.selectArm64Apk(best.assets) else null
        val checksumUrl = selectedApk?.checksumUrl.orEmpty()
        // GitHub Release API asset `digest` (sha256:<hex>) is authoritative and needs no second
        // request (which may hit release-assets.githubusercontent.com after a 302). Fall back to
        // downloading the .sha256 asset body only when the API digest is absent/invalid.
        val apiDigestSha256 = selectedApk?.digestSha256.orEmpty()
        val checksumFromAsset = if (apiDigestSha256.isBlank() && checksumUrl.isNotBlank()) {
            fetchChecksum(checksumUrl, selectedApk?.name)
        } else {
            ""
        }
        val expectedSha256 = apiDigestSha256.ifBlank { checksumFromAsset }
        val patchAsset = if (hasUpdate && selectedApk != null) {
            best.assets.firstOrNull { DeltaPatchManifest.isManifestAsset(it.name) }
        } else null
        val deltaPatch = if (hasUpdate && selectedApk != null && patchAsset != null) {
            fetchDeltaPatch(patchAsset, tag, expectedSha256, selectedApk.downloadUrl)
        } else null
        return CompanionUpdateResult(
            state = if (hasUpdate) "update_available" else "up_to_date",
            message = if (hasUpdate) "发现新版本 $tag" else "当前已是最新版本（${tag.ifBlank { currentVersion }}）",
            hasUpdate = hasUpdate,
            latestVersion = tag.takeIf { it.isNotBlank() },
            latestName = name.takeIf { it.isNotBlank() },
            notes = best.notes,
            releaseUrl = best.url,
            downloadUrl = selectedApk?.downloadUrl.orEmpty(),
            downloadName = selectedApk?.name.orEmpty(),
            downloadSize = selectedApk?.size ?: 0L,
            expectedSha256 = expectedSha256,
            checkedAtMillis = now,
            httpCode = lastHttpCode,
            patchBaseVersion = deltaPatch?.baseVersion.orEmpty(),
            patchUrl = deltaPatch?.patchUrl.orEmpty(),
            patchAssetName = deltaPatch?.patchAssetName.orEmpty(),
            patchSha256 = deltaPatch?.patchSha256.orEmpty(),
            patchSize = deltaPatch?.patchSize ?: 0L,
            patchTargetSha256 = deltaPatch?.targetApkSha256.orEmpty(),
        )
    }

    private suspend fun fetchDeltaPatch(
        asset: CompanionReleaseAsset,
        targetVersion: String,
        expectedTargetSha256: String,
        apkDownloadUrl: String,
    ): DeltaPatchDescriptor? {
        val url = asset.downloadUrl
        if (!url.startsWith("https://") || url.length > 4096) return null
        if (!UpdateMultiSourcePolicy.isValidExpectedSha256(expectedTargetSha256)) return null
        return try {
            val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val response = executeCancellable(request)
            try {
                if (!response.isSuccessful) return null
                val body = response.body?.string().orEmpty()
                if (body.length > DeltaPatchManifest.MAX_MANIFEST_BYTES) return null
                DeltaPatchManifest.parse(
                    jsonText = body,
                    currentVersion = currentVersion,
                    targetVersion = targetVersion,
                    expectedTargetSha256 = expectedTargetSha256,
                    apkDownloadUrl = apkDownloadUrl,
                )
            } finally {
                response.close()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseAssets(json: JSONObject): List<CompanionReleaseAsset> {
        val array = json.optJSONArray("assets") ?: return emptyList()
        val result = ArrayList<CompanionReleaseAsset>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val url = item.optString("browser_download_url").trim()
            if (name.isBlank() || url.isBlank()) continue
            result.add(
                CompanionReleaseAsset(
                    name = name,
                    downloadUrl = url,
                    size = item.optLong("size", 0L),
                    digest = item.optString("digest").trim(),
                ),
            )
        }
        return result
    }

    private suspend fun fetchChecksum(url: String, apkName: String?): String {
        if (!url.startsWith("https://") || url.length > 4096) return ""
        return try {
            val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val response = executeCancellable(request)
            try {
                if (!response.isSuccessful) return ""
                val body = response.body?.string().orEmpty().take(64 * 1024)
                CompanionReleaseAssetSelector.parseSha256Digest(body, apkName).orEmpty()
            } finally {
                response.close()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            ""
        }
    }

    private suspend fun executeCancellable(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }
}
