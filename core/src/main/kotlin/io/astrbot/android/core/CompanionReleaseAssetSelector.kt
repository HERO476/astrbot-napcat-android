package io.astrbot.android.core

data class CompanionReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: Long = 0L,
)

data class SelectedCompanionApk(
    val name: String,
    val downloadUrl: String,
    val size: Long,
    val checksumName: String? = null,
    val checksumUrl: String? = null,
)

/** Selects the arm64-v8a APK asset from a Release and its optional `.sha256` checksum asset. */
object CompanionReleaseAssetSelector {
    fun selectArm64Apk(assets: List<CompanionReleaseAsset>): SelectedCompanionApk? {
        val https = assets.filter { it.downloadUrl.startsWith("https://") && it.downloadUrl.length <= 4096 }
        val apk = https.filter { it.name.endsWith(".apk", ignoreCase = true) }
            .firstOrNull { asset ->
                val name = asset.name.lowercase()
                name.contains("arm64-v8a") || name.contains("arm64") || name.contains("aarch64") || name.contains("v8a")
            } ?: return null
        val checksum = selectChecksumAsset(apk.name, https)
        return SelectedCompanionApk(
            name = apk.name,
            downloadUrl = apk.downloadUrl,
            size = apk.size.coerceAtLeast(0L),
            checksumName = checksum?.name,
            checksumUrl = checksum?.downloadUrl,
        )
    }

    fun selectChecksumAsset(apkName: String, assets: List<CompanionReleaseAsset>): CompanionReleaseAsset? {
        val sha = assets.filter { it.downloadUrl.startsWith("https://") && it.name.endsWith(".sha256", ignoreCase = true) }
        val base = apkName.substringBeforeLast('.', apkName)
        return sha.firstOrNull { it.name.equals("$apkName.sha256", ignoreCase = true) }
            ?: sha.firstOrNull { it.name.equals("$base.sha256", ignoreCase = true) }
            ?: sha.singleOrNull()
    }

    /**
     * Accepts "hex  filename", "SHA256 (file) = hex" or a bare digest; returns lowercase 64-hex.
     * When the checksum file lists multiple APKs, the line naming [apkName] wins; otherwise the
     * first 64-hex digest in the file is used.
     */
    fun parseSha256Digest(text: String, apkName: String? = null): String? {
        val digest = Regex("(?i)\\b[a-f0-9]{64}\\b")
        val target = apkName?.trim()?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
        if (target != null) {
            text.lineSequence().forEach { line ->
                if (line.contains(target, ignoreCase = true)) {
                    digest.find(line)?.let { return it.value.lowercase() }
                }
            }
        }
        return digest.find(text)?.value?.lowercase()
    }
}
