package io.github.hero476.astrbot.core.model

enum class RuntimeState {
    STOPPED,
    STARTING,
    RUNNING,
    FAILED,
    STOPPING,
}

sealed interface RuntimeEvent {
    data object StartRequested : RuntimeEvent
    data object Started : RuntimeEvent
    data class StartFailed(val reason: String) : RuntimeEvent
    data object StopRequested : RuntimeEvent
    data object StopTimeout : RuntimeEvent
    data class Exited(val exitCode: Int, val expected: Boolean) : RuntimeEvent
    data object Reset : RuntimeEvent
}

data class RuntimeSnapshot(
    val state: RuntimeState = RuntimeState.STOPPED,
    val failure: String? = null,
    val exitCode: Int? = null,
    val rootfsReady: Boolean? = null,
    val startedAtMillis: Long? = null,
    val transitionedAtMillis: Long = 0L,
    val revision: Long = 0L,
) {
    val isBusy: Boolean get() = state == RuntimeState.STARTING || state == RuntimeState.STOPPING
    val canStart: Boolean get() = state == RuntimeState.STOPPED || state == RuntimeState.FAILED
    val canStop: Boolean get() = state == RuntimeState.STARTING || state == RuntimeState.RUNNING
    val canReset: Boolean get() = state == RuntimeState.FAILED
}

data class TransitionResult(
    val accepted: Boolean,
    val snapshot: RuntimeSnapshot,
)

/**
 * 纯状态机，不持有线程或 IO。所有转移由调用方串行执行。
 */
class RuntimeStateMachine(
    initial: RuntimeSnapshot = RuntimeSnapshot(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    var snapshot: RuntimeSnapshot = initial
        private set

    fun transition(event: RuntimeEvent): TransitionResult {
        val current = snapshot
        val next = when (event) {
            RuntimeEvent.StartRequested -> when (current.state) {
                RuntimeState.STOPPED, RuntimeState.FAILED -> current.copy(
                    state = RuntimeState.STARTING,
                    failure = null,
                    exitCode = null,
                    startedAtMillis = nowMillis(),
                )
                else -> null
            }

            RuntimeEvent.Started -> when (current.state) {
                RuntimeState.STARTING -> current.copy(state = RuntimeState.RUNNING)
                else -> null
            }

            is RuntimeEvent.StartFailed -> when (current.state) {
                RuntimeState.STARTING -> current.copy(
                    state = RuntimeState.FAILED,
                    failure = event.reason,
                )
                else -> null
            }

            RuntimeEvent.StopRequested -> when (current.state) {
                RuntimeState.STARTING, RuntimeState.RUNNING -> current.copy(state = RuntimeState.STOPPING)
                else -> null
            }

            RuntimeEvent.StopTimeout -> when (current.state) {
                RuntimeState.STOPPING -> current.copy(
                    state = RuntimeState.FAILED,
                    failure = "停止超时：进程未能按时退出",
                )
                else -> null
            }

            is RuntimeEvent.Exited -> when (current.state) {
                RuntimeState.STARTING -> if (event.expected) {
                    current.copy(state = RuntimeState.STOPPED, exitCode = event.exitCode)
                } else {
                    current.copy(
                        state = RuntimeState.FAILED,
                        failure = "启动阶段进程退出（exit=${event.exitCode}）",
                        exitCode = event.exitCode,
                    )
                }

                RuntimeState.RUNNING -> if (event.expected) {
                    current.copy(state = RuntimeState.STOPPED, exitCode = event.exitCode)
                } else {
                    current.copy(
                        state = RuntimeState.FAILED,
                        failure = "运行时异常退出（exit=${event.exitCode}）",
                        exitCode = event.exitCode,
                    )
                }

                RuntimeState.STOPPING -> current.copy(
                    state = RuntimeState.STOPPED,
                    exitCode = event.exitCode,
                )

                else -> null
            }

            RuntimeEvent.Reset -> when (current.state) {
                RuntimeState.FAILED -> current.copy(
                    state = RuntimeState.STOPPED,
                    failure = null,
                    exitCode = null,
                )
                else -> null
            }
        }
        if (next == null) return TransitionResult(false, current)
        val updated = next.copy(
            transitionedAtMillis = nowMillis(),
            revision = current.revision + 1,
        )
        snapshot = updated
        return TransitionResult(true, updated)
    }
}
