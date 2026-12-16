package io.github.hero476.astrbot.core.runtime

import io.github.hero476.astrbot.core.logging.LogStore
import io.github.hero476.astrbot.core.model.RuntimeCommand
import io.github.hero476.astrbot.core.model.RuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeEngineTest {
    private class FakeProcess : GuestProcess {
        private val channel = Channel<String>(Channel.UNLIMITED)
        private val exit = CompletableDeferred<Int>()

        @Volatile var ignoreTerminate = false
        @Volatile var terminated = false
        @Volatile var killed = false

        override val output: Flow<String> = flow {
            for (line in channel) emit(line)
        }

        override suspend fun awaitExit(): Int = exit.await()

        fun emit(line: String) {
            channel.trySend(line)
        }

        fun finish(code: Int) {
            channel.close()
            exit.complete(code)
        }

        override fun terminate() {
            terminated = true
            if (!ignoreTerminate) finish(0)
        }

        override fun kill() {
            killed = true
            finish(137)
        }
    }

    private class FakeLauncher(
        private val onLaunch: (FakeProcess) -> Unit = {},
    ) : GuestLauncher {
        val processes = mutableListOf<FakeProcess>()

        override suspend fun launch(script: String): GuestProcess {
            val process = FakeProcess()
            processes += process
            onLaunch(process)
            return process
        }
    }

    private suspend fun awaitState(engine: RuntimeEngine, expected: RuntimeState, timeoutMs: Long = 2_000) {
        withTimeout(timeoutMs) {
            while (engine.snapshot.value.state != expected) delay(5)
        }
    }

    @Test
    fun fullLifecycleStoppedStartingRunningStoppingStopped() = runBlocking {
        val launcher = FakeLauncher { process ->
            process.emit("PHASE0_PROOT_START")
            process.emit("Linux aarch64")
            process.emit(RuntimeEngine.READY_MARKER)
        }
        val logStore = LogStore()
        val engine = RuntimeEngine(launcher, { true }, logStore)
        try {
            assertEquals(RuntimeState.STOPPED, engine.snapshot.value.state)
            val start = engine.execute(RuntimeCommand.StartTest)
            assertTrue(start.ok)
            assertEquals(RuntimeState.RUNNING, engine.snapshot.value.state)
            assertTrue(logStore.lines.value.any { it.text == "Linux aarch64" })

            val stop = engine.execute(RuntimeCommand.Stop)
            assertTrue(stop.ok)
            assertEquals(RuntimeState.STOPPED, engine.snapshot.value.state)
            assertEquals(0, engine.snapshot.value.exitCode)
            assertTrue(launcher.processes.single().terminated)

            val stateTransitions = logStore.lines.value
                .filter { it.source == "state" }
                .map { it.text.substringBefore(" failure=") }
            assertEquals(
                listOf(
                    "STOPPED -> STARTING",
                    "STARTING -> RUNNING",
                    "RUNNING -> STOPPING",
                    "STOPPING -> STOPPED",
                ),
                stateTransitions,
            )
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun earlyExitDuringStartingFails() = runBlocking {
        val launcher = FakeLauncher { process ->
            process.emit("PHASE0_PROOT_START")
            process.emit("proot error: exec failed")
            process.finish(3)
        }
        val engine = RuntimeEngine(launcher, { true }, LogStore(), startTimeoutMs = 2_000)
        try {
            val outcome = engine.execute(RuntimeCommand.StartTest)
            assertFalse(outcome.ok)
            assertEquals(RuntimeState.FAILED, engine.snapshot.value.state)
            assertNotNull(engine.snapshot.value.failure)
            assertEquals(3, engine.snapshot.value.exitCode)
            assertTrue(engine.execute(RuntimeCommand.Reset).ok)
            assertEquals(RuntimeState.STOPPED, engine.snapshot.value.state)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun rootfsPrepareFailureFails() = runBlocking {
        val launcher = FakeLauncher()
        val engine = RuntimeEngine(launcher, { false }, LogStore())
        try {
            val outcome = engine.execute(RuntimeCommand.StartTest)
            assertFalse(outcome.ok)
            assertEquals(RuntimeState.FAILED, engine.snapshot.value.state)
            assertTrue(launcher.processes.isEmpty())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun startTimeoutFailsAndTerminatesProcess() = runBlocking {
        val launcher = FakeLauncher()
        val engine = RuntimeEngine(launcher, { true }, LogStore(), startTimeoutMs = 200)
        try {
            val outcome = engine.execute(RuntimeCommand.StartTest)
            assertFalse(outcome.ok)
            assertTrue(outcome.message.contains("超时"))
            assertEquals(RuntimeState.FAILED, engine.snapshot.value.state)
            assertTrue(launcher.processes.single().terminated)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun stopTimeoutFailsAndKillsProcess() = runBlocking {
        val launcher = FakeLauncher { process ->
            process.ignoreTerminate = true
            process.emit(RuntimeEngine.READY_MARKER)
        }
        val engine = RuntimeEngine(launcher, { true }, LogStore(), stopTimeoutMs = 200)
        try {
            assertTrue(engine.execute(RuntimeCommand.StartTest).ok)
            val stop = engine.execute(RuntimeCommand.Stop)
            assertFalse(stop.ok)
            assertEquals(RuntimeState.FAILED, engine.snapshot.value.state)
            assertNotNull(engine.snapshot.value.failure)
            val process = launcher.processes.single()
            assertTrue(process.terminated)
            assertTrue(process.killed)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun stopCancelsStartDuringPreparation() = runBlocking {
        val prepareGate = CompletableDeferred<Unit>()
        val launcher = FakeLauncher { process -> process.emit(RuntimeEngine.READY_MARKER) }
        val engine = RuntimeEngine(launcher, {
            prepareGate.await()
            true
        }, LogStore())
        try {
            val startDeferred = async(Dispatchers.Default) { engine.execute(RuntimeCommand.StartTest) }
            awaitState(engine, RuntimeState.STARTING)

            val stopDeferred = async(Dispatchers.Default) { engine.execute(RuntimeCommand.Stop) }
            awaitState(engine, RuntimeState.STOPPING)
            assertTrue(launcher.processes.isEmpty())

            prepareGate.complete(Unit)
            val stop = stopDeferred.await()
            assertTrue(stop.ok)
            val start = startDeferred.await()
            assertFalse(start.ok)
            awaitState(engine, RuntimeState.STOPPED)
            assertTrue(launcher.processes.isEmpty())
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun unexpectedExitWhileRunningFails() = runBlocking {
        val launcher = FakeLauncher { process ->
            process.emit(RuntimeEngine.READY_MARKER)
        }
        val engine = RuntimeEngine(launcher, { true }, LogStore())
        try {
            assertTrue(engine.execute(RuntimeCommand.StartTest).ok)
            val process = launcher.processes.single()
            process.finish(139)
            awaitState(engine, RuntimeState.FAILED)
            assertEquals(139, engine.snapshot.value.exitCode)
            assertFalse(engine.execute(RuntimeCommand.Stop).ok)
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun stopRejectedWhenStopped() = runBlocking {
        val engine = RuntimeEngine(FakeLauncher(), { true }, LogStore())
        try {
            assertFalse(engine.execute(RuntimeCommand.Stop).ok)
            assertFalse(engine.execute(RuntimeCommand.Reset).ok)
        } finally {
            engine.shutdown()
        }
    }
}
