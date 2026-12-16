package io.github.hero476.astrbot.core.runtime

import io.github.hero476.astrbot.core.logging.LogStore
import io.github.hero476.astrbot.core.model.OperationOutcome
import io.github.hero476.astrbot.core.model.RuntimeCommand
import io.github.hero476.astrbot.core.model.RuntimeEvent
import io.github.hero476.astrbot.core.model.RuntimeSnapshot
import io.github.hero476.astrbot.core.model.RuntimeState
import io.github.hero476.astrbot.core.model.RuntimeStateMachine
import io.github.hero476.astrbot.core.model.TransitionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程监督器：驱动 RuntimeStateMachine，负责启动/停止、就绪信号等待、超时与取消。
 */
class RuntimeEngine(
    private val launcher: GuestLauncher,
    private val prepareRootfs: suspend () -> Boolean,
    private val logStore: LogStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS,
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
    private val script: String = DEFAULT_SCRIPT,
    clock: () -> Long = { System.currentTimeMillis() },
) {
    private sealed interface StartOutcome {
        data object Ready : StartOutcome
        data class Failed(val reason: String) : StartOutcome
        data object Stopped : StartOutcome
    }

    private class Session {
        val startOutcome = CompletableDeferred<StartOutcome>()
        val finished = CompletableDeferred<Unit>()
        val stopRequested = AtomicBoolean(false)
        val ready = AtomicBoolean(false)
        @Volatile var process: GuestProcess? = null
        @Volatile var job: Job? = null
    }

    private val machine = RuntimeStateMachine(nowMillis = clock)
    private val transitionLock = Mutex()
    private val mutableSnapshot = MutableStateFlow(machine.snapshot)
    val snapshot: StateFlow<RuntimeSnapshot> = mutableSnapshot.asStateFlow()

    @Volatile
    private var activeSession: Session? = null

    suspend fun execute(command: RuntimeCommand): OperationOutcome = when (command) {
        RuntimeCommand.StartTest -> start()
        RuntimeCommand.Stop -> stop()
        RuntimeCommand.Reset -> reset()
    }

    suspend fun start(): OperationOutcome {
        val transition = dispatch(RuntimeEvent.StartRequested)
        if (!transition.accepted) {
            return OperationOutcome(false, "当前状态 ${transition.snapshot.state} 不允许启动")
        }
        logStore.append(TAG, "phase0: 请求启动测试运行时")
        val session = Session()
        activeSession = session
        session.job = scope.launch { runSession(session) }

        val outcome = withTimeoutOrNull(startTimeoutMs) { session.startOutcome.await() }
        if (outcome == null) {
            val failed = dispatch(RuntimeEvent.StartFailed("启动超时（${startTimeoutMs}ms 内未收到就绪信号）"))
            if (!failed.accepted && mutableSnapshot.value.state == RuntimeState.RUNNING) {
                return OperationOutcome(true, "启动成功")
            }
            logStore.append(TAG, "phase0: 启动超时，结束测试进程")
            session.stopRequested.set(true)
            val proc = session.process
            runCatching { proc?.terminate() }
            scope.launch {
                delay(1_000)
                runCatching { proc?.kill() }
            }
            session.startOutcome.complete(StartOutcome.Failed("启动超时"))
            return OperationOutcome(false, "启动超时（${startTimeoutMs}ms 内未就绪）")
        }
        return when (outcome) {
            StartOutcome.Ready -> OperationOutcome(true, "PRoot 测试运行时已就绪")
            is StartOutcome.Failed -> OperationOutcome(false, outcome.reason)
            StartOutcome.Stopped -> OperationOutcome(false, "启动已被取消")
        }
    }

    suspend fun stop(): OperationOutcome {
        val transition = dispatch(RuntimeEvent.StopRequested)
        if (!transition.accepted) {
            return OperationOutcome(false, "当前状态 ${transition.snapshot.state} 不允许停止")
        }
        logStore.append(TAG, "phase0: 请求停止测试运行时")
        val session = activeSession
        if (session == null) {
            dispatch(RuntimeEvent.Exited(0, expected = true))
            return OperationOutcome(true, "已停止")
        }
        session.stopRequested.set(true)
        runCatching { session.process?.terminate() }
        val exited = withTimeoutOrNull(stopTimeoutMs) { session.finished.await() } != null
        if (!exited) {
            logStore.append(TAG, "phase0: 停止超时（${stopTimeoutMs}ms），强制结束进程")
            runCatching { session.process?.kill() }
            dispatch(RuntimeEvent.StopTimeout)
            session.startOutcome.complete(StartOutcome.Failed("启动已被取消"))
            session.job?.cancel()
            return OperationOutcome(false, "停止超时，已强制结束进程")
        }
        val state = mutableSnapshot.value.state
        return if (state == RuntimeState.STOPPED) {
            OperationOutcome(true, "已停止")
        } else {
            OperationOutcome(false, mutableSnapshot.value.failure ?: "停止后状态异常: $state")
        }
    }

    suspend fun reset(): OperationOutcome {
        val transition = dispatch(RuntimeEvent.Reset)
        return if (transition.accepted) {
            OperationOutcome(true, "已重置为 Stopped")
        } else {
            OperationOutcome(false, "当前状态 ${transition.snapshot.state} 不允许重置")
        }
    }

    fun shutdown() {
        activeSession?.let { session ->
            session.stopRequested.set(true)
            runCatching { session.process?.kill() }
        }
        scope.cancel()
    }

    private suspend fun runSession(session: Session) {
        try {
            logStore.append(TAG, "phase0: 校验/解压最小 rootfs ...")
            val prepared = try {
                prepareRootfs()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logStore.append(TAG, "rootfs 准备异常: ${t.message ?: t.javaClass.simpleName}")
                false
            }
            if (session.stopRequested.get()) {
                finishWithoutProcess(session)
                return
            }
            if (!prepared) {
                failStart(session, "rootfs 准备失败")
                return
            }
            logStore.append(TAG, "phase0: 启动 PRoot 测试进程 ...")
            val process = try {
                launcher.launch(script)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failStart(session, "PRoot 启动失败: ${t.message ?: t.javaClass.simpleName}")
                return
            }
            session.process = process
            if (session.stopRequested.get()) {
                runCatching { process.terminate() }
            }
            coroutineScope {
                val watcher = launch { watchOutput(process, session) }
                val exitCode = try {
                    process.awaitExit()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logStore.append(TAG, "等待进程退出失败: ${t.message ?: t.javaClass.simpleName}")
                    -1
                }
                val drained = withTimeoutOrNull(STREAM_DRAIN_TIMEOUT_MS) { watcher.join() } != null
                if (!drained) watcher.cancel()
                val expected = session.stopRequested.get() || mutableSnapshot.value.state == RuntimeState.STOPPING
                logStore.append(TAG, "phase0: 测试进程退出（exit=$exitCode）")
                dispatch(RuntimeEvent.Exited(exitCode, expected))
                session.startOutcome.complete(StartOutcome.Failed("进程在就绪前退出（exit=$exitCode）"))
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                if (session.stopRequested.get() && mutableSnapshot.value.state == RuntimeState.STOPPING) {
                    dispatch(RuntimeEvent.Exited(0, expected = true))
                }
            }
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                failStart(session, "运行时异常: ${t.message ?: t.javaClass.simpleName}")
            }
        } finally {
            session.finished.complete(Unit)
            if (activeSession === session) activeSession = null
        }
    }

    private suspend fun watchOutput(process: GuestProcess, session: Session) {
        try {
            process.output.collect { line ->
                logStore.append("proot", line)
                if (!session.ready.get() && line.contains(READY_MARKER)) {
                    session.ready.set(true)
                    val transition = dispatch(RuntimeEvent.Started)
                    if (transition.accepted) {
                        session.startOutcome.complete(StartOutcome.Ready)
                    } else {
                        session.startOutcome.complete(
                            StartOutcome.Failed("状态机拒绝就绪信号（当前 ${transition.snapshot.state}）"),
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logStore.append(TAG, "读取 PRoot 输出失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private suspend fun finishWithoutProcess(session: Session) {
        logStore.append(TAG, "phase0: 启动过程已被取消")
        dispatch(RuntimeEvent.Exited(0, expected = true))
        session.startOutcome.complete(StartOutcome.Stopped)
    }

    private suspend fun failStart(session: Session, reason: String) {
        logStore.append(TAG, "phase0: $reason")
        dispatch(RuntimeEvent.StartFailed(reason))
        session.startOutcome.complete(StartOutcome.Failed(reason))
    }

    private suspend fun dispatch(event: RuntimeEvent): TransitionResult = transitionLock.withLock {
        val before = machine.snapshot
        val result = machine.transition(event)
        if (result.accepted) {
            mutableSnapshot.value = result.snapshot
            val suffix = result.snapshot.failure?.let { " failure=$it" }.orEmpty()
            logStore.append("state", "${before.state} -> ${result.snapshot.state}$suffix")
        }
        result
    }

    companion object {
        const val TAG = "runtime"
        const val READY_MARKER = "PHASE0_PROOT_READY"
        const val DEFAULT_START_TIMEOUT_MS = 30_000L
        const val DEFAULT_STOP_TIMEOUT_MS = 3_000L
        private const val STREAM_DRAIN_TIMEOUT_MS = 2_000L

        val DEFAULT_SCRIPT: String = """
            echo PHASE0_PROOT_START
            uname -a
            id
            cat /etc/os-release
            echo $READY_MARKER
            while true; do sleep 30; done
        """.trimIndent()
    }
}
