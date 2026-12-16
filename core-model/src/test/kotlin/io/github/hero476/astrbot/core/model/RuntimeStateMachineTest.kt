package io.github.hero476.astrbot.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStateMachineTest {
    private fun machine() = RuntimeStateMachine(nowMillis = { 1000L })

    @Test
    fun normalLifecycle() {
        val machine = machine()
        assertEquals(RuntimeState.STOPPED, machine.snapshot.state)

        assertTrue(machine.transition(RuntimeEvent.StartRequested).accepted)
        assertEquals(RuntimeState.STARTING, machine.snapshot.state)
        assertEquals(1000L, machine.snapshot.startedAtMillis)

        assertTrue(machine.transition(RuntimeEvent.Started).accepted)
        assertEquals(RuntimeState.RUNNING, machine.snapshot.state)

        assertTrue(machine.transition(RuntimeEvent.StopRequested).accepted)
        assertEquals(RuntimeState.STOPPING, machine.snapshot.state)
        assertTrue(machine.snapshot.isBusy)
        assertFalse(machine.snapshot.canStop)

        assertTrue(machine.transition(RuntimeEvent.Exited(0, expected = true)).accepted)
        assertEquals(RuntimeState.STOPPED, machine.snapshot.state)
        assertEquals(0, machine.snapshot.exitCode)
        assertNull(machine.snapshot.failure)
    }

    @Test
    fun startFailureEntersFailedAndCanRestartOrReset() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        val result = machine.transition(RuntimeEvent.StartFailed("rootfs 缺失"))
        assertTrue(result.accepted)
        assertEquals(RuntimeState.FAILED, machine.snapshot.state)
        assertEquals("rootfs 缺失", machine.snapshot.failure)
        assertTrue(machine.snapshot.canStart)
        assertTrue(machine.snapshot.canReset)

        assertTrue(machine.transition(RuntimeEvent.Reset).accepted)
        assertEquals(RuntimeState.STOPPED, machine.snapshot.state)
        assertNull(machine.snapshot.failure)

        machine.transition(RuntimeEvent.StartRequested)
        machine.transition(RuntimeEvent.StartFailed("x"))
        assertTrue(machine.transition(RuntimeEvent.StartRequested).accepted)
        assertEquals(RuntimeState.STARTING, machine.snapshot.state)
        assertNull(machine.snapshot.failure)
    }

    @Test
    fun unexpectedExitFromRunningFails() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        machine.transition(RuntimeEvent.Started)
        val result = machine.transition(RuntimeEvent.Exited(137, expected = false))
        assertTrue(result.accepted)
        assertEquals(RuntimeState.FAILED, machine.snapshot.state)
        assertNotNull(machine.snapshot.failure)
        assertEquals(137, machine.snapshot.exitCode)
    }

    @Test
    fun expectedExitFromRunningStops() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        machine.transition(RuntimeEvent.Started)
        assertTrue(machine.transition(RuntimeEvent.Exited(0, expected = true)).accepted)
        assertEquals(RuntimeState.STOPPED, machine.snapshot.state)
    }

    @Test
    fun exitDuringStartingFailsUnlessExpected() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        val result = machine.transition(RuntimeEvent.Exited(2, expected = false))
        assertTrue(result.accepted)
        assertEquals(RuntimeState.FAILED, machine.snapshot.state)
        assertEquals(2, machine.snapshot.exitCode)

        val expectedMachine = machine()
        expectedMachine.transition(RuntimeEvent.StartRequested)
        assertTrue(expectedMachine.transition(RuntimeEvent.Exited(0, expected = true)).accepted)
        assertEquals(RuntimeState.STOPPED, expectedMachine.snapshot.state)
    }

    @Test
    fun stopDuringStartingWorks() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        assertTrue(machine.transition(RuntimeEvent.StopRequested).accepted)
        assertEquals(RuntimeState.STOPPING, machine.snapshot.state)
        assertTrue(machine.transition(RuntimeEvent.Exited(0, expected = true)).accepted)
        assertEquals(RuntimeState.STOPPED, machine.snapshot.state)
    }

    @Test
    fun stopTimeoutFails() {
        val machine = machine()
        machine.transition(RuntimeEvent.StartRequested)
        machine.transition(RuntimeEvent.Started)
        machine.transition(RuntimeEvent.StopRequested)
        val result = machine.transition(RuntimeEvent.StopTimeout)
        assertTrue(result.accepted)
        assertEquals(RuntimeState.FAILED, machine.snapshot.state)
        assertNotNull(machine.snapshot.failure)
        assertFalse(machine.snapshot.canStop)
    }

    @Test
    fun invalidTransitionsAreRejected() {
        val machine = machine()
        assertFalse(machine.transition(RuntimeEvent.Started).accepted)
        assertFalse(machine.transition(RuntimeEvent.StopRequested).accepted)
        assertFalse(machine.transition(RuntimeEvent.StopTimeout).accepted)
        assertFalse(machine.transition(RuntimeEvent.Reset).accepted)
        assertFalse(machine.transition(RuntimeEvent.Exited(0, true)).accepted)

        machine.transition(RuntimeEvent.StartRequested)
        assertFalse(machine.transition(RuntimeEvent.StartRequested).accepted)
        assertFalse(machine.transition(RuntimeEvent.StopTimeout).accepted)

        machine.transition(RuntimeEvent.Started)
        assertFalse(machine.transition(RuntimeEvent.Started).accepted)
        assertFalse(machine.transition(RuntimeEvent.Reset).accepted)
    }
}
