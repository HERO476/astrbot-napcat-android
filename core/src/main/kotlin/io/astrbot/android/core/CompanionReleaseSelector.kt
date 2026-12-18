package io.astrbot.android.core

data class CompanionReleaseCandidate(
    val tag: String,
    val name: String = "",
    val notes: String = "",
    val url: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
)

/**
 * Selects the newest release from the App's own v1.0.x line.
 * The repository also contains legacy v1.5.2-napcat-home-* tags and GitHub's "latest" marker
 * points at those old builds, so selection is done locally from the release list.
 */
object CompanionReleaseSelector {
    private val APP_LINE = Regex("""^[vV]?1\.0\.\d+(?:[-+].*)?$""")

    fun isAppLineTag(tag: String): Boolean = APP_LINE.matches(tag.trim())

    fun selectHighest(releases: List<CompanionReleaseCandidate>): CompanionReleaseCandidate? =
        releases.filter { !it.draft && isAppLineTag(it.tag) }
            .maxWithOrNull { a, b -> CompanionVersion.compare(a.tag, b.tag) ?: 0 }
}
