package io.astrbot.android.core

/**
 * One-time, idempotent cleanup for the legacy in-app-update GitHub Token.
 * Removes only the single legacy key from CompanionSecretStore (never clear()), so Provider API
 * keys and other unrelated secrets remain intact. Failures never throw into app startup.
 */
object LegacyUpdateTokenMigration {
    const val LEGACY_GITHUB_TOKEN_KEY = "github_token"

    /**
     * Returns true only when the legacy key removal ran and the done flag commit succeeded.
     * If markDone returns false (SharedPreferences commit failed), done stays unmarked for retry.
     */
    fun runOnce(
        isDone: () -> Boolean,
        markDone: () -> Boolean,
        remove: (String) -> Unit,
    ): Boolean {
        if (runCatching { isDone() }.getOrDefault(false)) return false
        val removed = runCatching { remove(LEGACY_GITHUB_TOKEN_KEY) }
        if (removed.isFailure) return false
        return runCatching { markDone() }.getOrDefault(false)
    }
}
