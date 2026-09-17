package com.aprouxdev.vocalhome.recording

import com.aprouxdev.vocalhome.settings.SettingsProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Every way a recording can fail. Unit UI maps each case in one exhaustive `when`. */
sealed interface RecordingError {
    /** RECORD_AUDIO not granted, or revoked mid-session. */
    data object PermissionDenied : RecordingError

    /** No AudioRecord source/sample-rate combination could be initialised or started. */
    data object MicrophoneUnavailable : RecordingError

    /** startService / startForeground refused (app not visible; API 31+/34+ rules). */
    data object ForegroundNotAllowed : RecordingError

    /** Stored backend settings are unusable. */
    data class InvalidSettings(val problem: SettingsProblem) : RecordingError

    /** HTTP 401 on the upgrade. */
    data object Unauthorized : RecordingError

    /** Any other transport failure before the socket opened (incl. non-101 HTTP status). */
    data class ConnectionFailed(val detail: String) : RecordingError

    /** Socket connect + start -> ready did not complete within ProtocolV1.READY_TIMEOUT_MS. */
    data object ReadyTimeout : RecordingError

    /** Fatal `error` message from the backend. */
    data class Server(val code: String, val message: String) : RecordingError

    /**
     * More than ~2 s of audio pending in the outgoing queue. `cancel` is sent BEST EFFORT only:
     * OkHttp's outgoing queue is FIFO, so the `cancel` frame sits behind the very backlog that
     * tripped the check and the 2 s hard cancel of `TranscriptionConnection.close` usually kills
     * the socket first. The real contract towards the backend is an abrupt disconnect.
     */
    data object NetworkTooSlow : RecordingError

    /**
     * No `final` + `done` within 10 s of `stop`, counted after the audio still queued behind `stop`
     * (estimated at real-time rate, at most +16 s; plan A16).
     */
    data object StopTimeout : RecordingError

    /** Socket closed or failed after it had opened. */
    data class ConnectionLost(val code: Int?) : RecordingError

    /** The backend broke the contract (e.g. `done` without `final`). */
    data class ProtocolViolation(val detail: String) : RecordingError

    /** The service was destroyed while a session was active. */
    data object Interrupted : RecordingError
}

/**
 * Process-wide recording state. PURE KOTLIN so the session state machine is JVM-unit-testable.
 *
 * Active: Preparing, Connecting, Recording, Finalizing.
 * Non-active: Idle (also the state after a user cancel), Completed, Failed.
 */
sealed interface RecordingState {
    /** True while the app holds (or is about to hold) the mic and/or the socket. */
    val isActive: Boolean get() = false

    /** True for a result the UI may show and dismiss. */
    val isTerminal: Boolean get() = false

    data object Idle : RecordingState

    /** Start accepted; the service has not opened the microphone yet. Gives instant UI feedback. */
    data object Preparing : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** Mic capturing into the pre-ready buffer; socket connecting or awaiting `ready`. */
    data class Connecting(
        val sessionId: String,
        /** SystemClock.elapsedRealtime() when capture started; the UI ticks locally from it. */
        val startedAtElapsedMs: Long,
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** `ready` received; audio streaming live. */
    data class Recording(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val maxDurationMs: Long,
        val partialText: String = "",
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** Stop requested (user, max duration, `too_long`): mic closed, awaiting `final` + `done`. */
    data class Finalizing(
        val sessionId: String,
        val partialText: String = "",
    ) : RecordingState {
        override val isActive: Boolean get() = true
    }

    /** `final` + `done` received. The transcript may be empty when nothing was recognised. */
    data class Completed(
        val sessionId: String,
        val transcript: String,
    ) : RecordingState {
        override val isTerminal: Boolean get() = true
    }

    data class Failed(
        val error: RecordingError,
        /** Last partial, shown for context when there is one. */
        val partialText: String = "",
    ) : RecordingState {
        override val isTerminal: Boolean get() = true
    }
}

/**
 * Single process-wide source of truth, read by the UI, the Tile, the Complication and the service
 * notification. Writers:
 * - RecordingCommands: Idle/terminal -> Preparing (atomic), and Preparing -> Failed when the
 *   service cannot be started;
 * - RecordingService: every other transition (mirroring its RecordingSession's state flow), plus
 *   the stale-Preparing repair;
 * - UI: [acknowledge] (terminal -> Idle).
 *
 * Nothing is persisted: a fresh process starts at Idle, which is correct because the session,
 * the microphone and the socket are all gone with it.
 */
object RecordingStateHolder {
    private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle)

    val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    fun update(newState: RecordingState) {
        mutableState.value = newState
    }

    /**
     * Atomically moves a non-active state to [RecordingState.Preparing]. Returns false when a
     * session is already active, which closes the double-tap window between two start triggers.
     */
    fun tryBeginPreparing(): Boolean {
        while (true) {
            val current = mutableState.value
            if (current.isActive) return false
            if (mutableState.compareAndSet(current, RecordingState.Preparing)) return true
        }
    }

    /** Clears a terminal result back to Idle. No-op for Idle and for active states. */
    fun acknowledge() {
        mutableState.update { current -> if (current.isTerminal) RecordingState.Idle else current }
    }
}
