package io.astrbot.android

import io.astrbot.android.core.DeltaPatchDescriptor
import io.astrbot.android.core.DeltaUpdatePolicy
import io.astrbot.android.core.UpdateDownloadAccelerationPolicy
import io.astrbot.android.core.UpdateMultiSourcePolicy
import org.json.JSONObject

/**
 * Parses the current Release's `patches.json` asset.
 *
 * Expected shape:
 * {
 *   "schema": 1, "targetVersion": "1.0.31",
 *   "targetApkSha256": "<64-hex>",
 *   "patches": [
 *     {"baseVersion": "1.0.30", "patchAsset": "BanXing-1.0.30-to-1.0.31.astp",
 *      "patchSha256": "<64-hex>", "patchSize": 1234567, "targetApkSha256": "<64-hex>"}
 *   ]
 * }
 * Only the first 3 baseline entries are considered; an installed version outside the list gets
 * no patch and falls back to the full APK.
 */
object DeltaPatchManifest {
    const val ASSET_NAME = "patches.json"
    const val MAX_MANIFEST_BYTES = 512 * 1024
    private val ASSET_NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,199}$")

    fun isManifestAsset(name: String): Boolean = name.trim().equals(ASSET_NAME, ignoreCase = true)

    fun isSafePatchAssetName(name: String): Boolean =
        ASSET_NAME_RE.matches(name) && !name.contains("..") && !name.contains('/') && !name.contains('\\')

    fun patchUrlFor(apkDownloadUrl: String, patchAssetName: String): String? {
        if (!isSafePatchAssetName(patchAssetName)) return null
        if (!UpdateDownloadAccelerationPolicy.isEligiblePublicReleaseUrl(apkDownloadUrl)) return null
        val baseDir = apkDownloadUrl.trim().substringBeforeLast('/', missingDelimiterValue = "")
        if (baseDir.isEmpty()) return null
        val url = "$baseDir/$patchAssetName"
        if (url.length > 4096 || !UpdateDownloadAccelerationPolicy.isEligiblePublicReleaseUrl(url)) return null
        return url
    }

    fun parse(
        jsonText: String,
        currentVersion: String,
        targetVersion: String,
        expectedTargetSha256: String,
        apkDownloadUrl: String,
    ): DeltaPatchDescriptor? {
        if (jsonText.isBlank() || jsonText.length > MAX_MANIFEST_BYTES) return null
        val expectedSha = expectedTargetSha256.trim().lowercase()
        if (!UpdateMultiSourcePolicy.isValidExpectedSha256(expectedSha)) return null
        val current = DeltaUpdatePolicy.normalizeVersion(currentVersion)
        val target = DeltaUpdatePolicy.normalizeVersion(targetVersion)
        if (current.isBlank() || target.isBlank()) return null
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        if (root.has("schema") && root.optInt("schema", -1) != 1) return null
        val rootTargetVersion = DeltaUpdatePolicy.normalizeVersion(root.optString("targetVersion"))
        if (rootTargetVersion.isNotBlank() && rootTargetVersion != target) return null
        val rootTargetSha = root.optString("targetApkSha256").trim().lowercase()
        if (rootTargetSha.isNotBlank() && rootTargetSha != expectedSha) return null
        val patches = root.optJSONArray("patches") ?: return null
        val limit = minOf(patches.length(), DeltaUpdatePolicy.MAX_BASELINE_PATCHES)
        for (index in 0 until limit) {
            val item = patches.optJSONObject(index) ?: continue
            val base = DeltaUpdatePolicy.normalizeVersion(item.optString("baseVersion"))
            if (base.isBlank() || base != current) continue
            val entryTargetSha = item.optString("targetApkSha256")
                .ifBlank { item.optString("targetSha256") }
                .trim().lowercase()
                .ifBlank { rootTargetSha }
            if (entryTargetSha != expectedSha) return null
            val patchSha = item.optString("patchSha256").trim().lowercase()
            if (!UpdateMultiSourcePolicy.isValidExpectedSha256(patchSha)) return null
            val patchSize = item.optLong("patchSize", 0L)
            if (patchSize <= 0L) return null
            val assetName = item.optString("patchAsset")
                .ifBlank { item.optString("patchAssetName") }
                .ifBlank { item.optString("assetName") }
                .trim()
            if (!isSafePatchAssetName(assetName)) return null
            val patchUrl = patchUrlFor(apkDownloadUrl, assetName) ?: return null
            return DeltaPatchDescriptor(
                baseVersion = base,
                patchAssetName = assetName,
                patchUrl = patchUrl,
                patchSha256 = patchSha,
                patchSize = patchSize,
                targetApkSha256 = entryTargetSha,
            )
        }
        return null
    }
}
