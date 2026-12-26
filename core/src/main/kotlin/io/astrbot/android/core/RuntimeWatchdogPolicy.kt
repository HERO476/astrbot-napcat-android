package io.astrbot.android.core

enum class WatchdogTarget { NONE, ASTRBOT, NAPCAT }

data class WatchdogDecision(val target: WatchdogTarget = WatchdogTarget.NONE, val reason: String = "healthy")

data class WatchdogInput(
    val busy: Boolean = false,
    val videoProcessing: Boolean = false,
    val accountGuardPaused: Boolean = false,
    val recentRestartCount: Int = 0,
    val maxRestartsPerHour: Int = RuntimeWatchdogPolicy.MAX_RESTARTS_PER_HOUR,
    val astrBotDesired: Boolean = false,
    val astrBotProcess: ProcessState = ProcessState.STOPPED,
    val astrBotHealth: HealthState = HealthState.UNKNOWN,
    /** How long the process has stayed RUNNING with startup complete / stable health. */
    val astrBotStableForMs: Long = 0L,
    val astrBotStableThresholdMs: Long = RuntimeWatchdogPolicy.STABLE_BEFORE_STALE_MS,
    val observationAgeMs: Long? = null,
    val observationStaleMs: Long = RuntimeWatchdogPolicy.OBSERVATION_STALE_MS,
    /** Whether the current launch nonce has produced at least one successful observation. */
    val observationEverSucceeded: Boolean = false,
    /** Remaining grace after the first successful observation; must be <= 0 to judge stale. */
    val observationFirstSuccessGraceMs: Long = 0L,
    /** Gap between two watchdog ticks; large gaps mean sleep/Doze/OEM freeze. */
    val tickGapMs: Long = 0L,
    val tickGapSkipMs: Long = RuntimeWatchdogPolicy.TICK_GAP_SKIP_MS,
    /** Screen interaction state; only used as the "just turned screen on" grace signal. */
    val isInteractive: Boolean = true,
    /** Remaining grace after screen-on / user-present / Doze-exit; never stop checking when 0. */
    val interactionGraceRemainingMs: Long = 0L,
    val napCatDesired: Boolean = false,
    val napCatRunning: Boolean = false,
    val napCatStarting: Boolean = false,
    val napCatOnline: Boolean = false,
    val napCatOneBotListening: Boolean = false,
    val oneBotState: OneBotState = OneBotState.UNKNOWN,
    val oneBotDisconnectedForMs: Long = 0L,
    val oneBotDisconnectThresholdMs: Long = RuntimeWatchdogPolicy.ONE_BOT_DISCONNECT_MS,
)

object RuntimeWatchdogPolicy {
    const val INTERVAL_MS = 60_000L
    const val OBSERVATION_STALE_MS = 30_000L
    const val ONE_BOT_DISCONNECT_MS = 120_000L
    const val VIDEO_PROCESSING_GRACE_MS = 120_000L
    const val MAX_RESTARTS_PER_HOUR = 2
    const val RESTART_WINDOW_MS = 3_600_000L
    const val STABLE_BEFORE_STALE_MS = 120_000L
    const val FIRST_OBSERVATION_GRACE_MS = 30_000L
    const val TICK_GAP_SKIP_MS = 120_000L
    const val INTERACTION_GRACE_MS = 90_000L

    fun decide(input: WatchdogInput): WatchdogDecision {
        // A tick gap over two minutes means the service itself was asleep/frozen; never
        // interpret that gap as an AstrBot event-loop stall.
        if (input.tickGapMs > input.tickGapSkipMs) return WatchdogDecision(reason = "tick_gap_doze")
        if (input.busy) return WatchdogDecision(reason = "busy")
        if (input.accountGuardPaused) return WatchdogDecision(reason = "account_guard")
        if (input.videoProcessing) return WatchdogDecision(reason = "video_processing")
        if (input.recentRestartCount >= input.maxRestartsPerHour) return WatchdogDecision(reason = "restart_budget")
        if (input.astrBotDesired) {
            when (input.astrBotProcess) {
                ProcessState.CRASHED, ProcessState.STOPPED ->
                    return WatchdogDecision(WatchdogTarget.ASTRBOT, "astrbot_exited")
                ProcessState.RUNNING -> {
                    val healthStable = input.astrBotHealth == HealthState.AVAILABLE ||
                        input.astrBotHealth == HealthState.DISABLED
                    val stableEnough = healthStable &&
                        input.astrBotStableForMs >= input.astrBotStableThresholdMs
                    if (stableEnough) {
                        // Never judge stale before this launch nonce has succeeded once, during
                        // the 30s first-observation grace, or during screen-on/Doze-exit grace.
                        if (!input.observationEverSucceeded) {
                            return WatchdogDecision(reason = "observation_never_succeeded")
                        }
                        if (input.observationFirstSuccessGraceMs > 0L) {
                            return WatchdogDecision(reason = "observation_grace")
                        }
                        if (input.interactionGraceRemainingMs > 0L) {
                            return WatchdogDecision(reason = "interaction_grace")
                        }
                        val age = input.observationAgeMs
                        if (age == null || age !in 0..input.observationStaleMs) {
                            return WatchdogDecision(WatchdogTarget.ASTRBOT, "event_loop_stale")
                        }
                    }
                }
                else -> Unit
            }
        }
        if (input.napCatDesired) {
            if (!input.napCatRunning && !input.napCatStarting) {
                return WatchdogDecision(WatchdogTarget.NAPCAT, "napcat_exited")
            }
            if (input.napCatRunning && !input.napCatStarting && input.napCatOnline) {
                val disconnected = !input.napCatOneBotListening || input.oneBotState == OneBotState.DISCONNECTED
                if (disconnected && input.oneBotDisconnectedForMs >= input.oneBotDisconnectThresholdMs) {
                    return WatchdogDecision(WatchdogTarget.NAPCAT, "onebot_disconnected")
                }
            }
        }
        return WatchdogDecision()
    }
}
