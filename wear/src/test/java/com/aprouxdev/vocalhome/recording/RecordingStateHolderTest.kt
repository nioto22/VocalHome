package com.aprouxdev.vocalhome.recording

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecordingStateHolderTest {

    private val activeStates: List<RecordingState> = listOf(
        RecordingState.Preparing,
        RecordingState.Connecting(sessionId = "s1", startedAtElapsedMs = 1_000L),
        RecordingState.Recording(
            sessionId = "s1",
            startedAtElapsedMs = 1_000L,
            maxDurationMs = 60_000L,
            partialText = "allume",
        ),
        RecordingState.Finalizing(sessionId = "s1", partialText = "allume la"),
    )

    private val terminalStates: List<RecordingState> = listOf(
        RecordingState.Completed(sessionId = "s1", transcript = "allume la lumière"),
        RecordingState.Completed(sessionId = "s2", transcript = ""),
        RecordingState.Failed(RecordingError.Unauthorized),
        RecordingState.Failed(RecordingError.ConnectionLost(1011), partialText = "allume"),
    )

    @Before
    fun resetHolder() {
        RecordingStateHolder.update(RecordingState.Idle)
    }

    @After
    fun leaveHolderIdle() {
        RecordingStateHolder.update(RecordingState.Idle)
    }

    @Test
    fun tryBeginPreparing_fromIdle_returnsTrueAndPublishesPreparing() {
        assertTrue(RecordingStateHolder.tryBeginPreparing())
        assertEquals(RecordingState.Preparing, RecordingStateHolder.state.value)
    }

    @Test
    fun tryBeginPreparing_secondCallWhilePreparing_returnsFalse() {
        assertTrue(RecordingStateHolder.tryBeginPreparing())

        assertFalse(RecordingStateHolder.tryBeginPreparing())
        assertEquals(RecordingState.Preparing, RecordingStateHolder.state.value)
    }

    @Test
    fun tryBeginPreparing_fromEveryActiveState_returnsFalseAndKeepsState() {
        for (active in activeStates) {
            RecordingStateHolder.update(active)

            assertFalse("from $active", RecordingStateHolder.tryBeginPreparing())
            assertEquals("from $active", active, RecordingStateHolder.state.value)
        }
    }

    @Test
    fun tryBeginPreparing_fromCompleted_returnsTrue() {
        RecordingStateHolder.update(RecordingState.Completed(sessionId = "s1", transcript = "ok"))

        assertTrue(RecordingStateHolder.tryBeginPreparing())
        assertEquals(RecordingState.Preparing, RecordingStateHolder.state.value)
    }

    @Test
    fun tryBeginPreparing_fromFailed_returnsTrue() {
        RecordingStateHolder.update(RecordingState.Failed(RecordingError.ReadyTimeout))

        assertTrue(RecordingStateHolder.tryBeginPreparing())
        assertEquals(RecordingState.Preparing, RecordingStateHolder.state.value)
    }

    @Test
    fun tryBeginPreparing_fromEveryTerminalState_returnsTrue() {
        for (terminal in terminalStates) {
            RecordingStateHolder.update(terminal)

            assertTrue("from $terminal", RecordingStateHolder.tryBeginPreparing())
            assertEquals("from $terminal", RecordingState.Preparing, RecordingStateHolder.state.value)
        }
    }

    @Test
    fun acknowledge_onIdle_isNoOp() {
        RecordingStateHolder.acknowledge()

        assertEquals(RecordingState.Idle, RecordingStateHolder.state.value)
    }

    @Test
    fun acknowledge_onEveryActiveState_isNoOp() {
        for (active in activeStates) {
            RecordingStateHolder.update(active)

            RecordingStateHolder.acknowledge()

            assertEquals("on $active", active, RecordingStateHolder.state.value)
        }
    }

    @Test
    fun acknowledge_onEveryTerminalState_clearsToIdle() {
        for (terminal in terminalStates) {
            RecordingStateHolder.update(terminal)

            RecordingStateHolder.acknowledge()

            assertEquals("on $terminal", RecordingState.Idle, RecordingStateHolder.state.value)
        }
    }

    @Test
    fun acknowledge_thenTryBeginPreparing_startsANewSession() {
        RecordingStateHolder.update(RecordingState.Failed(RecordingError.NetworkTooSlow))

        RecordingStateHolder.acknowledge()

        assertTrue(RecordingStateHolder.tryBeginPreparing())
        assertEquals(RecordingState.Preparing, RecordingStateHolder.state.value)
    }
}
