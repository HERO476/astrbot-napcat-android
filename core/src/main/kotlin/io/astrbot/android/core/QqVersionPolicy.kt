package io.astrbot.android.core

/** Pure helpers for Linux QQ build display and update prompt decisions. */
object QqVersionPolicy {
    fun buildOf(version: String?): Int? {
        val text = version?.trim().orEmpty()
        if (text.isEmpty()) return null
        val suffix = text.substringAfterLast('-', text)
        return suffix.toIntOrNull()
    }

    /**
     * Only prompt for an update when the installed build is below every verified build.
     * A verified older build such as the 3.2.32-51802 mirror must not be flagged merely
     * because a newer official package exists as a backup download source.
     */
    fun isUpdateAvailable(installedVersion: String?, verifiedBuilds: Set<Int>): Boolean {
        val build = buildOf(installedVersion) ?: return false
        val minimum = verifiedBuilds.minOrNull() ?: return false
        return build < minimum
    }

    fun isCompatible(version: String?, compatibilitySet: Set<String>, minimumBuild: Int): Boolean {
        val text = version?.trim().orEmpty()
        if (text.isEmpty()) return false
        return text in compatibilitySet || (buildOf(text) ?: 0) >= minimumBuild
    }
}
