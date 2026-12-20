package io.astrbot.android.core

/**
 * Ordered fallback chain for opening the unknown-sources install permission page.
 * Each level is only included when the platform reports a handler via resolveActivity.
 */
enum class PermissionSettingsTarget(val action: String, val withPackage: Boolean) {
    UNKNOWN_APP_SOURCES_PACKAGE("android.settings.MANAGE_UNKNOWN_APP_SOURCES", true),
    UNKNOWN_APP_SOURCES("android.settings.MANAGE_UNKNOWN_APP_SOURCES", false),
    APPLICATION_DETAILS("android.settings.APPLICATION_DETAILS_SETTINGS", true),
    SECURITY_SETTINGS("android.settings.SECURITY_SETTINGS", false),
}

object PermissionFallbackPolicy {
    val ORDER: List<PermissionSettingsTarget> = listOf(
        PermissionSettingsTarget.UNKNOWN_APP_SOURCES_PACKAGE,
        PermissionSettingsTarget.UNKNOWN_APP_SOURCES,
        PermissionSettingsTarget.APPLICATION_DETAILS,
        PermissionSettingsTarget.SECURITY_SETTINGS,
    )

    fun resolvedOrder(hasHandler: (PermissionSettingsTarget) -> Boolean): List<PermissionSettingsTarget> =
        ORDER.filter { target -> runCatching { hasHandler(target) }.getOrDefault(false) }
}
