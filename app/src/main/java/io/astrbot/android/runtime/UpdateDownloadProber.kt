package io.astrbot.android.runtime

import io.astrbot.android.BuildConfig
import io.astrbot.android.core.UpdateDownloadAccelerationPolicy
import io.astrbot.android.core.UpdateDownloadCandidate
import io.astrbot.android.core.UpdateDownloadProbeInput
import io.astrbot.android.core.UpdateDownloadProbeOutcome
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Small Range probe used before DownloadManager starts: reads at most 64 KiB from each candidate
 * within a short timeout and validates status/Content-Range/Content-Length/non-HTML body.
 * No token or user data is sent; only public Release asset URLs are requested.
 */
internal object UpdateDownloadProber {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    suspend fun probe(candidate: UpdateDownloadCandidate, expectedSize: Long): UpdateDownloadProbeOutcome =
        probeWithClient(candidate, expectedSize, client)

    internal suspend fun probeWithClient(
        candidate: UpdateDownloadCandidate,
        expectedSize: Long,
        httpClient: OkHttpClient,
    ): UpdateDownloadProbeOutcome =
        suspendCancellableCoroutine { continuation ->
            val startedAt = System.nanoTime()
            val rangeLength = minOf(UpdateDownloadAccelerationPolicy.PROBE_BYTES.toLong(), expectedSize.coerceAtLeast(1L))
            val end = (rangeLength - 1L).coerceAtLeast(0L)
            val request = Request.Builder()
                .url(candidate.url)
                .header("User-Agent", "Companion/${BuildConfig.VERSION_NAME}")
                .header("Accept", "application/octet-stream")
                .header("Range", "bytes=0-$end")
                .build()
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(
                            UpdateDownloadProbeOutcome(
                                valid = false,
                                elapsedMs = elapsedMs(startedAt),
                                message = e.message ?: e.javaClass.simpleName,
                            ),
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use { resp ->
                            val body = resp.body
                            val limit = rangeLength.coerceAtMost(UpdateDownloadAccelerationPolicy.PROBE_BYTES.toLong()).toInt()
                            val buffer = ByteArray(limit.coerceAtLeast(1))
                            var read = 0
                            body?.byteStream()?.use { stream ->
                                while (read < limit) {
                                    val count = stream.read(buffer, read, limit - read)
                                    if (count < 0) break
                                    read += count
                                }
                            }
                            val prefix = if (read > 0) buffer.copyOf(minOf(read, 1024)) else null
                            val contentLength = body?.contentLength()?.takeIf { it >= 0L }
                            val contentType = resp.header("Content-Type") ?: body?.contentType()?.toString()
                            val validation = UpdateDownloadAccelerationPolicy.validateProbe(
                                UpdateDownloadProbeInput(
                                    statusCode = resp.code,
                                    contentRange = resp.header("Content-Range"),
                                    contentLength = contentLength,
                                    contentType = contentType,
                                    bodyPrefix = prefix,
                                    bodyBytesRead = read.toLong(),
                                ),
                                expectedSize = expectedSize,
                                requestedBytes = limit,
                            )
                            UpdateDownloadProbeOutcome(
                                valid = validation.valid,
                                elapsedMs = elapsedMs(startedAt),
                                message = validation.reason,
                            )
                        }
                    } catch (t: Throwable) {
                        UpdateDownloadProbeOutcome(
                            valid = false,
                            elapsedMs = elapsedMs(startedAt),
                            message = t.message ?: t.javaClass.simpleName,
                        )
                    }
                    if (continuation.isActive) continuation.resume(outcome)
                }
            })
        }

    private fun elapsedMs(startedAt: Long): Long =
        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
}
