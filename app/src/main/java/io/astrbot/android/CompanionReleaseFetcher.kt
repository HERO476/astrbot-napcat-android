package io.astrbot.android

import io.astrbot.android.core.CompanionReleaseAsset
import io.astrbot.android.core.CompanionReleaseAssetSelector
import io.astrbot.android.core.CompanionReleaseCandidate
import io.astrbot.android.core.CompanionReleasePager
import io.astrbot.android.core.CompanionReleaseSelector
import io.astrbot.android.core.CompanionVersion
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
    suspend fun fetch(authToken: String?): CompanionUpdateResult {
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<CompanionReleaseCandidate>()
        var page = 1
        var lastHttpCode: Int? = null
        while (true) {
            val builder = Request.Builder().url("$releasesUrl&page=$page")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", userAgent)
            if (!authToken.isNullOrBlank()) builder.header("Authorization", "Bearer $authToken")
            val response = executeCancellable(builder.build())
            try {
                val code = response.code
                lastHttpCode = code
                if (code == 401) {
                    return CompanionUpdateResult("error", "GitHub 返回 HTTP 401：Token 无效或已过期", releaseUrl = releasePage,
                        checkedAtMillis = now, httpCode = code)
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
                        "GitHub API 限流（HTTP $code）$waitText；可稍后重试，或填写 Token 提高限额"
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
        val expectedSha256 = if (checksumUrl.isNotBlank()) {
            fetchChecksum(checksumUrl, authToken, selectedApk?.name)
        } else {
            ""
        }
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
        )
    }

    private fun parseAssets(json: JSONObject): List<CompanionReleaseAsset> {
        val array = json.optJSONArray("assets") ?: return emptyList()
        val result = ArrayList<CompanionReleaseAsset>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("name").trim()
            val url = item.optString("browser_download_url").trim()
            if (name.isBlank() || url.isBlank()) continue
            result.add(CompanionReleaseAsset(name = name, downloadUrl = url, size = item.optLong("size", 0L)))
        }
        return result
    }

    private suspend fun fetchChecksum(url: String, authToken: String?, apkName: String?): String {
        if (!url.startsWith("https://") || url.length > 4096) return ""
        return try {
            val builder = Request.Builder().url(url).header("User-Agent", userAgent)
            if (!authToken.isNullOrBlank()) builder.header("Authorization", "Bearer $authToken")
            val response = executeCancellable(builder.build())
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
