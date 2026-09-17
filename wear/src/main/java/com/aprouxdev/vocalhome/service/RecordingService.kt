package com.aprouxdev.vocalhome.service

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.aprouxdev.vocalhome.audio.AudioRecordCapture
import com.aprouxdev.vocalhome.net.OkHttpTranscriptionClient
import com.aprouxdev.vocalhome.net.ProtocolV1
import com.aprouxdev.vocalhome.recording.RecordingCommands
import com.aprouxdev.vocalhome.recording.RecordingError
import com.aprouxdev.vocalhome.recording.RecordingSession
import com.aprouxdev.vocalhome.recording.RecordingState
import com.aprouxdev.vocalhome.recording.RecordingStateHolder
import com.aprouxdev.vocalhome.recording.SessionConfig
import com.aprouxdev.vocalhome.settings.SettingsRepository
import com.aprouxdev.vocalhome.shortcut.Shortcuts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/**
 * Microphone foreground service owning at most one [RecordingSession] at a time.
 *
 * Driven only by [RecordingCommands] intents. Started with startService (never
 * startForegroundService), so every pre-check may bail out before startForeground.
 * Mirrors the session's state into [RecordingStateHolder] from a Main collector.
 */
class RecordingService : LifecycleService() {

    private lateinit var sessionScope: CoroutineScope
    private lateinit var notifications: RecordingNotifications
    private lateinit var wakeLock: PowerManager.WakeLock

    private var session: RecordingSession? = null
    private var collectorJob: Job? = null
    private var lastPhase: KClass<*>? = null
    private var wasActive = false
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        // Serial and blocking-tolerant: AudioRecord probing and joins never run on Main.
        sessionScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO.limitedParallelism(1, SESSION_DISPATCHER_NAME),
        )
        notifications = RecordingNotifications(this)
        notifications.ensureChannel()
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
        // Optional warm-up (A3): the first SharedPreferences read blocks until the file is loaded.
        sessionScope.launch {
            runCatching {
                val repository = SettingsRepository.get(this@RecordingService)
                repository.load()
                repository.deviceId()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        when (intent?.action) {
            RecordingCommands.ACTION_START -> startSession()
            RecordingCommands.ACTION_STOP -> {
                val current = session
                if (current != null) current.stop() else repairStale()
            }

            RecordingCommands.ACTION_CANCEL -> {
                val current = session
                if (current != null) current.cancel() else repairStale()
            }

            else -> repairStale()
        }
        // A sticky restart would try to start a microphone FGS from the background (fails on 34+).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val current = session
        if (current != null) {
            if (current.state.value.isActive) {
                // Blocks Main for up to ~1 s (bounded capture-thread join): accepted.
                current.shutdown()
            }
            // The collector's scope is being cancelled, and a terminal state it has not dispatched
            // yet would otherwise leave the holder wedged at an active state: mirror it directly.
            // shutdown() guarantees a non-active state (A19); never mirror an active one regardless.
            val last = current.state.value
            RecordingStateHolder.update(
                if (last.isActive) RecordingState.Failed(RecordingError.Interrupted) else last,
            )
            Shortcuts.requestRefresh(this)
        }
        session = null
        collectorJob?.cancel()
        collectorJob = null
        releaseWakeLock()
        sessionScope.cancel()
        super.onDestroy()
    }

    private fun startSession() {
        val existing = session
        if (existing != null && existing.state.value.isActive) {
            // A8: repair a holder that another writer may have left at Preparing.
            RecordingStateHolder.update(existing.state.value)
            return
        }
        // A START can arrive after the previous session went terminal but before its collector
        // ran finish(): never keep two collectors writing lastPhase/wasActive.
        collectorJob?.cancel()
        collectorJob = null
        session = null
        lastPhase = null
        wasActive = false

        if (!RecordingCommands.hasMicPermission(this)) {
            fail(RecordingError.PermissionDenied)
            return
        }

        // Bounded one-time read on Main (A3): settings must be known before startForeground.
        val repository = SettingsRepository.get(this)
        val settings = repository.load()
        SettingsRepository.validate(settings, repository.allowCleartext)?.let { problem ->
            fail(RecordingError.InvalidSettings(problem))
            return
        }
        val normalized = settings.normalized()

        try {
            // Platform overload (API 29+, minSdk is 30): androidx.core resolves to 1.10.1, whose
            // ServiceCompat has no startForeground (added in 1.12.0).
            startForeground(
                RecordingNotifications.NOTIFICATION_ID,
                notifications.build(RecordingState.Preparing),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground refused", e)
            fail(RecordingError.ForegroundNotAllowed)
            return
        } catch (e: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException (API 31+).
            Log.w(TAG, "startForeground refused", e)
            fail(RecordingError.ForegroundNotAllowed)
            return
        }

        wakeLock.acquire(INITIAL_WAKE_LOCK_TIMEOUT_MS)

        val newSession = RecordingSession(
            config = SessionConfig(
                url = normalized.url,
                token = normalized.token,
                deviceId = repository.deviceId(),
                language = normalized.languageOrNull,
            ),
            client = OkHttpTranscriptionClient(log = { Log.d(TAG, it) }),
            audio = AudioRecordCapture(),
            scope = sessionScope,
            elapsedRealtime = SystemClock::elapsedRealtime,
            log = { Log.d(TAG, it) },
        )
        session = newSession

        collectorJob = lifecycleScope.launch {
            // transformWhile completes the collector at the first non-active state; the flow
            // starts at Preparing (active), so the first emission is never taken as terminal.
            newSession.state
                .transformWhile<RecordingState, RecordingState> { state ->
                    emit(state)
                    state.isActive
                }
                .collect { state -> onSessionState(newSession, state) }
        }
        newSession.start()
    }

    /**
     * Runs on Main. StateFlow conflates, so phases can be skipped: nothing here assumes every
     * phase is observed, and every action is idempotent.
     */
    private fun onSessionState(owner: RecordingSession, state: RecordingState) {
        if (owner !== session) return
        RecordingStateHolder.update(state)
        if (state::class != lastPhase) {
            if (state is RecordingState.Recording) {
                // A4: cover a server maxDurationMs longer than the initial timeout.
                wakeLock.acquire(recordingWakeLockTimeoutMs(state.maxDurationMs))
            }
            notifications.update(state)
            lastPhase = state::class
        }
        if (state.isActive != wasActive) {
            Shortcuts.requestRefresh(this)
            wasActive = state.isActive
        }
        if (!state.isActive) finish(owner)
    }

    /** Pre-foreground failure: nothing to stop-foreground. */
    private fun fail(error: RecordingError) {
        RecordingStateHolder.update(RecordingState.Failed(error))
        releaseWakeLock()
        stopSelf(lastStartId)
    }

    private fun finish(owner: RecordingSession) {
        if (owner !== session) return
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        session = null
        lastPhase = null
        wasActive = false
        Shortcuts.requestRefresh(this)
        // The start id keeps a newer, already-queued START from being killed.
        stopSelf(lastStartId)
    }

    /**
     * A STOP/CANCEL with no live session (start lost, or cancelled during Preparing) must never
     * leave the UI wedged at Preparing. With no session in this service, any other active holder
     * state is stale too (A19): nothing will ever move it again, and it would block every start.
     */
    private fun repairStale() {
        when (RecordingStateHolder.state.value) {
            RecordingState.Preparing -> RecordingStateHolder.update(RecordingState.Idle)
            is RecordingState.Connecting,
            is RecordingState.Recording,
            is RecordingState.Finalizing ->
                RecordingStateHolder.update(RecordingState.Failed(RecordingError.Interrupted))

            RecordingState.Idle, is RecordingState.Completed, is RecordingState.Failed -> Unit
        }
        stopSelf(lastStartId)
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock.isHeld) wakeLock.release() }
    }

    private companion object {
        const val TAG = "RecordingService"
        const val SESSION_DISPATCHER_NAME = "vh-session"
        const val WAKE_LOCK_TAG = "VocalHome:recording"
        const val INITIAL_WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
    }
}

/** Covers the 2 s max-duration backstop and the done timer's upload allowance (A16, <= 16 s). */
private const val WAKE_LOCK_MARGIN_MS = 30_000L

/** A17: far below the range where the Handler arithmetic overflows. */
internal const val MAX_RECORDING_WAKE_LOCK_MS = 24 * 60 * 60_000L

/**
 * A4 + A17: timeout of the wake lock re-acquired when `Recording` starts.
 *
 * `WakeLock.acquire(timeout)` posts its releaser with `Handler.postDelayed`, which computes
 * `uptimeMillis() + timeout` without an overflow check: a timeout near Long.MAX_VALUE (a server
 * `maxDurationMs` used as an "unlimited" sentinel) wraps to a past time and releases the lock at once.
 * The server value is therefore capped here (the session itself still uses it verbatim).
 */
internal fun recordingWakeLockTimeoutMs(maxDurationMs: Long): Long =
    maxDurationMs.coerceIn(0L, MAX_RECORDING_WAKE_LOCK_MS) + ProtocolV1.STOP_TIMEOUT_MS + WAKE_LOCK_MARGIN_MS
