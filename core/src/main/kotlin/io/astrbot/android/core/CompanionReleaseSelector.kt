package io.astrbot.android.core

data class CompanionReleaseCandidate(
    val tag: String,
    val name: String = "",
    val notes: String = "",
    val url: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: List<CompanionReleaseAsset> = emptyList(),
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
            .maxWithOrNull { a, b ->
                val versionOrder = CompanionVersion.compare(a.tag, b.tag) ?: 0
                if (versionOrder != 0) versionOrder
                else when {
                    a.prerelease == b.prerelease -> 0
                    a.prerelease -> -1 // stable release wins over prerelease with the same version
                    else -> 1
                }
            }
}

/** Pagination helper for GitHub's /releases?per_page=100 endpoint. */
object CompanionReleasePager {
    const val PAGE_SIZE = 100
    const val MAX_PAGES = 10

    /** Returns the next page number to fetch, or null when there are no more pages. */
    fun nextPage(linkHeader: String?, currentPage: Int, received: Int, pageSize: Int = PAGE_SIZE, maxPages: Int = MAX_PAGES): Int? {
        if (currentPage >= maxPages) return null
        // Link rel=next is authoritative even when the current page is short (GitHub can cap pages).
        if (!linkHeader.isNullOrBlank()) {
            return if (linkHeader.contains("rel=\"next\"", ignoreCase = true)) currentPage + 1 else null
        }
        if (received < pageSize) return null
        return currentPage + 1
    }
}
