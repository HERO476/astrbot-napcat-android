package io.astrbot.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import io.astrbot.android.core.PermissionSettingsTarget

/** Ordered system settings pages for the battery exemption, from app-specific request to app details. */
internal enum class BatteryOptimizationRoute(val action: String, val withPackage: Boolean) {
    REQUEST_EXEMPTION(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, true),
    OPTIMIZATION_LIST(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, false),
    APP_DETAILS(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true),
}

internal data class BatteryOptimizationLaunch(
    val route: BatteryOptimizationRoute?,
    val attempts: Int,
    val message: String?,
)

internal const val BATTERY_SETTINGS_FALLBACK_LIST_MESSAGE =
    "已打开系统电池优化列表，请切换到“所有应用”，找到“伴星”并设为“不限制”"
internal const val BATTERY_SETTINGS_FALLBACK_DETAILS_MESSAGE =
    "未找到电池优化页面，已打开应用详情，请进入“电池”选择“不限制”"
internal const val BATTERY_SETTINGS_UNAVAILABLE_MESSAGE =
    "无法打开电池优化设置，请手动前往：设置 → 应用 → 伴星 → 电池 → 不限制"

internal fun batteryOptimizationRoutes(alreadyExempt: Boolean): List<BatteryOptimizationRoute> =
    if (alreadyExempt) {
        listOf(BatteryOptimizationRoute.OPTIMIZATION_LIST, BatteryOptimizationRoute.APP_DETAILS)
    } else {
        BatteryOptimizationRoute.entries.toList()
    }

internal fun batteryOptimizationIntent(context: Context, route: BatteryOptimizationRoute): Intent {
    val intent = if (route.withPackage) {
        Intent(route.action, Uri.parse("package:${context.packageName}"))
    } else {
        Intent(route.action)
    }
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return intent
}

internal fun attemptBatteryOptimizationRoutes(
    routes: List<BatteryOptimizationRoute>,
    launch: (BatteryOptimizationRoute) -> Unit,
): Pair<BatteryOptimizationRoute?, Int> {
    for ((index, route) in routes.withIndex()) {
        try {
            launch(route)
            return route to (index + 1)
        } catch (_: ActivityNotFoundException) {
            // Older or customized ROMs may not export this settings page; try the next fallback.
        } catch (_: SecurityException) {
            // Some vendor pages require a system signature; try the next fallback.
        }
    }
    return null to routes.size
}

/**
 * Tries install-permission settings targets directly in order. Package visibility can hide these
 * pages from resolveActivity on Android 11+, but startActivity still works, so launch failures
 * (ActivityNotFoundException/SecurityException) drive the fallback instead of resolveActivity.
 */
internal fun attemptPermissionSettingsLaunch(
    targets: List<PermissionSettingsTarget>,
    launch: (PermissionSettingsTarget) -> Unit,
): Pair<PermissionSettingsTarget?, Int> {
    for ((index, target) in targets.withIndex()) {
        try {
            launch(target)
            return target to (index + 1)
        } catch (_: ActivityNotFoundException) {
            // The vendor ROM may not export this settings page; try the next fallback.
        } catch (_: SecurityException) {
            // Some vendor pages require a system signature; try the next fallback.
        } catch (_: IllegalStateException) {
            // Activity launcher may reject launch in an invalid lifecycle state; try the next fallback.
        }
    }
    return null to targets.size
}

internal fun openBatteryOptimizationSettings(
    context: Context,
    alreadyExempt: Boolean = false,
): BatteryOptimizationLaunch {
    val routes = batteryOptimizationRoutes(alreadyExempt)
    val (route, attempts) = attemptBatteryOptimizationRoutes(routes) { candidate ->
        context.startActivity(batteryOptimizationIntent(context, candidate))
    }
    val message = when (route) {
        BatteryOptimizationRoute.REQUEST_EXEMPTION -> null
        BatteryOptimizationRoute.OPTIMIZATION_LIST ->
            if (alreadyExempt) null else BATTERY_SETTINGS_FALLBACK_LIST_MESSAGE
        BatteryOptimizationRoute.APP_DETAILS -> BATTERY_SETTINGS_FALLBACK_DETAILS_MESSAGE
        null -> BATTERY_SETTINGS_UNAVAILABLE_MESSAGE
    }
    return BatteryOptimizationLaunch(route, attempts, message)
}
