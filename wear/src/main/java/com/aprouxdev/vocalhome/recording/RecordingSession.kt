package com.aprouxdev.vocalhome.recording

import com.aprouxdev.vocalhome.audio.AudioCapture
import com.aprouxdev.vocalhome.audio.AudioCaptureException
import com.aprouxdev.vocalhome.net.ClientMessage
import com.aprouxdev.vocalhome.net.ConnectionFailure
import com.aprouxdev.vocalhome.net.PcmFormat
import com.aprouxdev.vocalhome.net.ProtocolV1
import com.aprouxdev.vocalhome.net.ServerMessage
import com.aprouxdev.vocalhome.net.TranscriptionClient
import com.aprouxdev.vocalhome.net.TranscriptionConnection
import com.aprouxdev.vocalhome.net.TranscriptionListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Settings snapshot a session runs with; later edits only apply to the next session. */
data class SessionConfig(
    val url: String,
    val token: String,
    val deviceId: String,
    /** null => the `language` field is omitted and the server default applies. */
    val language: String?,
)

/**
 * One recording: one microphone capture streamed over one WebSocket (protocol v1), driven by the
 * state machine of docs/wear-implementation-plan.md §2. Single use.
 *
 * PURE KOTLIN (no Android imports), so it runs in JVM unit tests.
 *
 * Threading: every field below is owned by the single coroutine draining [events]; capture and
 * transport callbacks only `trySend`. The one exception is [shutdown], which reads `@Volatile`
 * mirrors and writes the state flow directly (§2.6.5).
 */
class RecordingSession(
    private val config: SessionConfig,
    private val client: TranscriptionClient,
    private val audio: AudioCapture,
    /** Serial, blocking-tolerant. Prod: Dispatchers.IO.limitedParallelism(1); tests: backgroundScope. */
    private val scope: CoroutineScope,
    private val elapsedRealtime: () -> Long,
    newSessionId: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {},
) {
    private val sessionId: String = newSessionId()

    private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Preparing)

    /** Starts at [RecordingState.Preparing], so the service collector never clobbers the CAS. */
    val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)

    /** Set by [shutdown]: gates the loop's own [publish] and aborts the `Begin` handler. */
    private val dead = AtomicBoolean(false)

    /**
     * A19: serialises [publish]'s check-then-write with [shutdown] setting [dead], so no loop publish
     * of an ACTIVE state can land after the `Failed(Interrupted)` that [shutdown] publishes.
     */
    private val publishLock = Any()

    private var format = PcmFormat(ProtocolV1.PREFERRED_SAMPLE_RATE)
    private var backpressure = BackpressurePolicy(format)
    private var connection: TranscriptionConnection? = null
    private var startedAtElapsedMs = 0L

    private var socketOpen = false
    private var startSent = false
    private var readyReceived = false
    private var sendAllowed = true
    private var stopRequested = false
    private var stopping = false
    private var stopSent = false
    private var finalText: String? = null
    private var partialText = ""

    private var maxDurationMs = ProtocolV1.DEFAULT_MAX_DURATION_MS
    private var maxBytes = 0L
    private var sentBytes = 0L

    /** Diagnostics only (plan §2.2, §7.2 Q1): no transition reads it. */
    private var capturedBytes = 0L

    private val preReady = ArrayDeque<ByteArray>()
    private var preReadyBytes = 0L
    private var preReadyCapBytes = 0L

    private var readyTimer: Job? = null
    private var doneTimer: Job? = null
    private var maxDurationTimer: Job? = null

    // Mirrors for shutdown(), which runs on Main while the loop may be running.
    @Volatile
    private var vConnection: TranscriptionConnection? = null

    @Volatile
    private var vStartSent = false

    @Volatile
    private var vSendAllowed = true

    private val listener = object : TranscriptionListener {
        override fun onOpen() {
            events.trySend(Event.Opened)
        }

        override fun onMessage(message: ServerMessage) {
            events.trySend(Event.Message(message))
        }

        override fun onClosed(code: Int, reason: String) {
            events.trySend(Event.Closed(code, reason))
        }

        override fun onFailure(failure: ConnectionFailure) {
            events.trySend(Event.Failure(failure))
        }
    }

    init {
        scope.launch { drain() }
    }

    /** Thread-safe, non-blocking: posts `Begin`. Only the first call has an effect. */
    fun start() {
        if (started.compareAndSet(false, true)) events.trySend(Event.Begin)
    }

    /** Thread-safe, non-blocking. */
    fun stop() {
        events.trySend(Event.UserStop)
    }

    /** Thread-safe, non-blocking. */
    fun cancel() {
        events.trySend(Event.UserCancel)
    }

    /**
     * SYNCHRONOUS best effort, from `Service.onDestroy` on Main. Blocks for up to ~1 s in
     * `audio.stop()`. Publishes [RecordingError.Interrupted] when the session was still active.
     */
    fun shutdown() {
        synchronized(publishLock) {
            if (!dead.compareAndSet(false, true)) return
        }
        // Read after the lock: every loop publish has either landed already or will be dropped.
        val current = mutableState.value
        runCatching { audio.stop() }.onFailure { log("session $sessionId: audio.stop failed: $it") }
        if (current.isActive) {
            val conn = vConnection
            if (conn != null) {
                if (vStartSent && vSendAllowed) {
                    runCatching { conn.send(ClientMessage.Cancel(sessionId)) }
                }
                runCatching { conn.close(ProtocolV1.CLOSE_GOING_AWAY, "service destroyed") }
            }
            publishForced(RecordingState.Failed(RecordingError.Interrupted, partialOf(current)))
        }
        events.close()
    }

    // ---------------------------------------------------------------------------------------------
    // Event loop
    // ---------------------------------------------------------------------------------------------

    private suspend fun drain() {
        try {
            for (event in events) {
                if (dead.get() || !mutableState.value.isActive) return
                try {
                    handle(event)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    log("session $sessionId: internal error while handling ${describe(event)}: $t")
                    runCatching { teardownCancel("internal error") }
                    runCatching { audio.stop() }
                    publish(
                        RecordingState.Failed(
                            RecordingError.ProtocolViolation("internal"),
                            partialText,
                        ),
                    )
                    return
                }
                if (!mutableState.value.isActive) return
            }
        } finally {
            cancelTimers()
            events.cancel()
        }
    }

    private fun handle(event: Event) {
        // §2.6.0: evaluated in every active state, keyed on transport flags, never on the phase.
        when (event) {
            Event.Opened -> {
                onOpened()
                return
            }

            is Event.Failure -> if (!socketOpen) {
                onPreOpenFailure(event.failure)
                return
            }

            is Event.Audio -> {
                onAudio(event.frame)
                return
            }

            is Event.Message -> {
                val id = event.message.sessionId
                if (id != null && id != sessionId) {
                    log("session $sessionId: dropped ${describe(event)} for session $id")
                    return
                }
            }

            else -> Unit
        }

        when (mutableState.value) {
            RecordingState.Preparing -> onPreparing(event)
            is RecordingState.Connecting -> onConnecting(event)
            is RecordingState.Recording -> onRecording(event)
            is RecordingState.Finalizing -> onFinalizing(event)
            RecordingState.Idle, is RecordingState.Completed, is RecordingState.Failed -> Unit
        }
    }

    // §2.6.1
    private fun onPreparing(event: Event) {
        when (event) {
            Event.Begin -> begin()
            Event.UserStop, Event.UserCancel -> finishWith(RecordingState.Idle)
            else -> ignore(event)
        }
    }

    // §2.6.2
    private fun onConnecting(event: Event) {
        when (event) {
            is Event.Message -> when (val message = event.message) {
                is ServerMessage.Ready ->
                    if (!readyReceived) onReady(message.maxDurationMs) else ignore(event)

                is ServerMessage.Error ->
                    if (message.fatal) onFatalError(message) else ignore(event)

                else -> ignore(event)
            }

            Event.UserStop -> {
                // `start` is unaffected: the §2.6.0 Opened rule still sends it.
                stopRequested = true
                audio.stop()
                publish(RecordingState.Finalizing(sessionId, partialText))
            }

            Event.ReadyTimeout -> {
                teardownCancel("ready timeout")
                finishWith(RecordingState.Failed(RecordingError.ReadyTimeout))
            }

            is Event.Closed ->
                finishWith(RecordingState.Failed(RecordingError.ConnectionLost(event.code)))

            is Event.Failure ->
                finishWith(RecordingState.Failed(RecordingError.ConnectionLost(null)))

            Event.UserCancel -> {
                teardownCancel("cancel")
                finishWith(RecordingState.Idle)
            }

            is Event.AudioError -> {
                log("session $sessionId: capture failed: ${event.error}")
                teardownCancel("microphone error")
                finishWith(RecordingState.Failed(audioErrorFor(event.error)))
            }

            else -> ignore(event)
        }
    }

    // §2.6.3
    private fun onRecording(event: Event) {
        when (event) {
            is Event.Message -> when (val message = event.message) {
                is ServerMessage.Partial -> {
                    partialText = message.text
                    publishRecording()
                }

                is ServerMessage.Final -> {
                    if (finalText == null) finalText = message.text
                    beginStop()
                }

                is ServerMessage.Error -> when {
                    message.fatal -> onFatalError(message)
                    message.code == ProtocolV1.ERROR_TOO_LONG -> beginStop()
                    else -> ignore(event)
                }

                is ServerMessage.Done -> onDone()
                is ServerMessage.Ready -> ignore(event)
            }

            Event.UserStop, Event.MaxDurationTimeout -> beginStop()

            is Event.Closed -> finishWith(
                RecordingState.Failed(RecordingError.ConnectionLost(event.code), partialText),
            )

            is Event.Failure -> finishWith(
                RecordingState.Failed(RecordingError.ConnectionLost(null), partialText),
            )

            Event.UserCancel -> {
                teardownCancel("cancel")
                finishWith(RecordingState.Idle)
            }

            is Event.AudioError -> {
                log("session $sessionId: capture failed: ${event.error}")
                teardownCancel("microphone error")
                finishWith(RecordingState.Failed(audioErrorFor(event.error), partialText))
            }

            else -> ignore(event)
        }
    }

    // §2.6.4
    private fun onFinalizing(event: Event) {
        when (event) {
            Event.FinishStop -> sendStop()

            is Event.Message -> when (val message = event.message) {
                is ServerMessage.Ready ->
                    if (!readyReceived) onReady(message.maxDurationMs) else ignore(event)

                is ServerMessage.Partial -> {
                    partialText = message.text
                    publish(RecordingState.Finalizing(sessionId, partialText))
                }

                is ServerMessage.Final -> if (finalText == null) {
                    finalText = message.text
                    partialText = message.text
                    publish(RecordingState.Finalizing(sessionId, partialText))
                } else {
                    ignore(event)
                }

                is ServerMessage.Done -> onDone()

                is ServerMessage.Error ->
                    if (message.fatal) onFatalError(message) else ignore(event)
            }

            Event.DoneTimeout -> {
                connection?.close(ProtocolV1.CLOSE_NORMAL, "stop timeout")
                val text = finalText
                finishWith(
                    if (text != null) {
                        RecordingState.Completed(sessionId, text)
                    } else {
                        RecordingState.Failed(RecordingError.StopTimeout, partialText)
                    },
                )
            }

            is Event.Closed -> endAfterConnectionLoss(event.code)
            is Event.Failure -> endAfterConnectionLoss(null)

            Event.ReadyTimeout -> if (!readyReceived) {
                teardownCancel("ready timeout")
                finishWith(RecordingState.Failed(RecordingError.ReadyTimeout))
            } else {
                ignore(event)
            }

            Event.MaxDurationTimeout -> if (!stopping) beginStop() else ignore(event)

            Event.UserCancel -> {
                teardownCancel("cancel")
                finishWith(RecordingState.Idle)
            }

            // The tail is already out (beginStop's audio.stop() returned): never abort here.
            is Event.AudioError -> ignore(event)

            else -> ignore(event)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------------------------------

    private fun begin() {
        if (dead.get()) return
        val captured = try {
            audio.start(
                onFrame = { frame -> events.trySend(Event.Audio(frame)) },
                onError = { error -> events.trySend(Event.AudioError(error)) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Also reached when a concurrent shutdown() aborted the probe; publish is then a no-op.
            log("session $sessionId: audio.start failed: $e")
            val permissionDenied = e is SecurityException ||
                (e is AudioCaptureException && e.permissionDenied)
            finishWith(
                RecordingState.Failed(
                    if (permissionDenied) {
                        RecordingError.PermissionDenied
                    } else {
                        RecordingError.MicrophoneUnavailable
                    },
                ),
            )
            return
        }
        if (dead.get()) {
            // shutdown() won while start() was probing: this stop() really releases the mic, and
            // connect() must never run (it would leave an orphan socket).
            audio.stop()
            return
        }

        format = captured
        backpressure = BackpressurePolicy(captured)
        preReadyCapBytes = captured.bytesForMillis(ProtocolV1.READY_TIMEOUT_MS + PRE_READY_EXTRA_MS)
        startedAtElapsedMs = elapsedRealtime()
        log("session $sessionId: capturing at ${captured.sampleRate} Hz, connecting")

        val conn = client.connect(config.url, config.token, listener)
        connection = conn
        vConnection = conn
        if (dead.get()) {
            // shutdown() may have read vConnection just before it was written.
            conn.cancel()
            return
        }
        readyTimer = arm(ProtocolV1.READY_TIMEOUT_MS, Event.ReadyTimeout)
        publish(RecordingState.Connecting(sessionId, startedAtElapsedMs))
    }

    private fun onOpened() {
        socketOpen = true
        if (!startSent && sendAllowed) {
            connection?.send(
                ClientMessage.Start(sessionId, config.deviceId, format, config.language),
            )
            startSent = true
            vStartSent = true
        }
    }

    private fun onPreOpenFailure(failure: ConnectionFailure) {
        log("session $sessionId: connection failed before opening: $failure")
        val error = when (failure) {
            ConnectionFailure.Unauthorized -> RecordingError.Unauthorized
            is ConnectionFailure.HttpStatus ->
                RecordingError.ConnectionFailed("HTTP ${failure.code}")

            is ConnectionFailure.Network -> RecordingError.ConnectionFailed(failure.message)
        }
        finishWith(RecordingState.Failed(error))
    }

    /** §2.4: the one rule that governs every audio frame. */
    private fun onAudio(frame: ByteArray) {
        capturedBytes += frame.size
        when {
            !readyReceived -> bufferPreReady(frame)

            !stopSent -> {
                sendAudio(frame)
                // The backpressure transition only exists in Recording, i.e. while !stopping.
                if (!stopping && failIfNetworkTooSlow()) return
                if (!stopping && sentBytes >= maxBytes) beginStop()
            }

            else -> Unit // after `stop`: dropped
        }
    }

    private fun bufferPreReady(frame: ByteArray) {
        if (preReadyBytes + frame.size > preReadyCapBytes) {
            log("session $sessionId: pre-ready buffer overflow ($preReadyBytes bytes)")
            preReady.clear()
            preReadyBytes = 0L
            teardownCancel("ready timeout")
            finishWith(RecordingState.Failed(RecordingError.ReadyTimeout))
            return
        }
        preReady.addLast(frame)
        preReadyBytes += frame.size
    }

    /**
     * Sends [frame] truncated so [sentBytes] never exceeds [maxBytes], rounded down to an even
     * length; a zero-length remainder is never sent. Returns the number of bytes accepted.
     */
    private fun sendAudio(frame: ByteArray): Long {
        val remaining = maxBytes - sentBytes
        if (remaining <= 0L) return 0L
        var length = if (frame.size.toLong() > remaining) remaining.toInt() else frame.size
        length -= length % 2
        if (length <= 0) return 0L
        val payload = if (length == frame.size) frame else frame.copyOf(length)
        val conn = connection ?: return 0L
        if (!conn.sendAudio(payload)) {
            // Not a transition: the transport's onClosed/onFailure follows and drives it.
            log("session $sessionId: transport refused an audio frame")
            return 0L
        }
        sentBytes += length
        return length.toLong()
    }

    private fun failIfNetworkTooSlow(): Boolean {
        val conn = connection ?: return false
        val queued = conn.queuedBytes()
        if (!backpressure.isTooSlow(queued, elapsedRealtime())) return false
        log("session $sessionId: $queued bytes queued, network too slow")
        audio.stop()
        // The Cancel frame is best effort: it is queued behind the backlog (plan §2.6.3).
        teardownCancel("network too slow")
        finishWith(RecordingState.Failed(RecordingError.NetworkTooSlow, partialText))
        return true
    }

    /** A9: the single `ready` handler shared by Connecting and Finalizing. */
    private fun onReady(serverMaxDurationMs: Long?) {
        readyTimer?.cancel()
        readyTimer = null
        readyReceived = true
        // The server owns this value: used verbatim, default only when absent or <= 0.
        maxDurationMs =
            serverMaxDurationMs?.takeIf { it > 0L } ?: ProtocolV1.DEFAULT_MAX_DURATION_MS
        maxBytes = if (maxDurationMs > Long.MAX_VALUE / format.bytesPerSecond) {
            Long.MAX_VALUE
        } else {
            format.bytesForMillis(maxDurationMs)
        }

        var flushed = 0L
        while (preReady.isNotEmpty()) {
            flushed += sendAudio(preReady.removeFirst())
        }
        preReadyBytes = 0L
        backpressure.onFlush(flushed, elapsedRealtime())
        log(
            "session $sessionId: ready, maxDurationMs=$maxDurationMs, flushed $flushed bytes " +
                "(captured $capturedBytes)",
        )

        // A5: wall-clock backstop in case frames stop arriving.
        maxDurationTimer = arm(
            saturatedAdd(maxDurationMs, MAX_DURATION_GRACE_MS),
            Event.MaxDurationTimeout,
        )

        if (!stopRequested) publishRecording()
        if (stopRequested || sentBytes >= maxBytes) beginStop()
    }

    /**
     * Returns only once `audio.stop()` has returned, so every tail frame is queued on [events]
     * ahead of the `FinishStop` posted here.
     */
    private fun beginStop() {
        if (stopping) return
        stopping = true
        audio.stop()
        publish(RecordingState.Finalizing(sessionId, partialText))
        events.trySend(Event.FinishStop)
    }

    private fun sendStop() {
        if (stopSent || !readyReceived) {
            log("session $sessionId: ignored FinishStop (stopSent=$stopSent, ready=$readyReceived)")
            return
        }
        if (sendAllowed) connection?.send(ClientMessage.Stop(sessionId))
        stopSent = true
        doneTimer = arm(doneTimeoutMs(), Event.DoneTimeout)
    }

    /**
     * A16: `stop` is only enqueued, behind every audio byte OkHttp has not written yet (its queue is
     * FIFO), and the server cannot answer before it has read `stop`. The 10 s budget therefore
     * starts after that backlog, estimated at real-time upload speed and capped, so a large pre-ready
     * flush on a slow link does not turn a transcript the server would deliver into a StopTimeout.
     */
    private fun doneTimeoutMs(): Long {
        val pendingBytes = (connection?.queuedBytes() ?: 0L).coerceAtLeast(0L)
        val uploadMs = format.millisForBytes(pendingBytes).coerceAtMost(MAX_STOP_UPLOAD_ALLOWANCE_MS)
        return ProtocolV1.STOP_TIMEOUT_MS + uploadMs
    }

    private fun onDone() {
        doneTimer?.cancel()
        doneTimer = null
        connection?.close(ProtocolV1.CLOSE_NORMAL, "done")
        val text = finalText
        finishWith(
            if (text != null) {
                RecordingState.Completed(sessionId, text)
            } else {
                RecordingState.Failed(
                    RecordingError.ProtocolViolation("done without final"),
                    partialText,
                )
            },
        )
    }

    private fun onFatalError(error: ServerMessage.Error) {
        log("session $sessionId: fatal server error ${error.code}: ${error.message}")
        sendAllowed = false
        vSendAllowed = false
        // Nothing may be sent after a fatal error, not even a close frame.
        connection?.cancel()
        finishWith(
            RecordingState.Failed(RecordingError.Server(error.code, error.message), partialText),
        )
    }

    private fun endAfterConnectionLoss(code: Int?) {
        val text = finalText
        finishWith(
            if (text != null) {
                RecordingState.Completed(sessionId, text)
            } else {
                RecordingState.Failed(RecordingError.ConnectionLost(code), partialText)
            },
        )
    }

    /** §2.5 teardownCancel. */
    private fun teardownCancel(reason: String) {
        val conn = connection ?: return
        if (startSent && sendAllowed) {
            conn.send(ClientMessage.Cancel(sessionId))
            conn.close(ProtocolV1.CLOSE_NORMAL, reason)
        } else {
            conn.cancel()
        }
    }

    /** Every transition into a non-active state: timers cancelled, microphone stopped. */
    private fun finishWith(terminal: RecordingState) {
        cancelTimers()
        audio.stop()
        val detail = (terminal as? RecordingState.Failed)?.error?.toString() ?: ""
        log(
            "session $sessionId: -> ${terminal::class.simpleName} $detail " +
                "(captured=$capturedBytes, sent=$sentBytes)",
        )
        publish(terminal)
    }

    private fun publishRecording() {
        publish(
            RecordingState.Recording(sessionId, startedAtElapsedMs, maxDurationMs, partialText),
        )
    }

    private fun publish(newState: RecordingState) {
        synchronized(publishLock) {
            if (dead.get()) return
            mutableState.value = newState
        }
    }

    /** A11: only [shutdown] bypasses the `dead` guard. */
    private fun publishForced(newState: RecordingState) {
        mutableState.value = newState
    }

    private fun arm(delayMs: Long, event: Event): Job = scope.launch {
        delay(delayMs)
        events.trySend(event)
    }

    private fun cancelTimers() {
        readyTimer?.cancel()
        doneTimer?.cancel()
        maxDurationTimer?.cancel()
        readyTimer = null
        doneTimer = null
        maxDurationTimer = null
    }

    private fun ignore(event: Event) {
        log(
            "session $sessionId: ignored ${describe(event)} in " +
                "${mutableState.value::class.simpleName}",
        )
    }

    private fun describe(event: Event): String = when (event) {
        is Event.Message -> "Message(${event.message::class.simpleName})"
        else -> event::class.simpleName ?: "Event"
    }

    private fun audioErrorFor(error: Throwable): RecordingError =
        if (error is SecurityException ||
            (error is AudioCaptureException && error.permissionDenied)
        ) {
            RecordingError.PermissionDenied
        } else {
            RecordingError.MicrophoneUnavailable
        }

    private fun partialOf(state: RecordingState): String = when (state) {
        is RecordingState.Recording -> state.partialText
        is RecordingState.Finalizing -> state.partialText
        else -> ""
    }

    private fun saturatedAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private sealed interface Event {
        data object Begin : Event
        data object Opened : Event
        data class Message(val message: ServerMessage) : Event
        data class Closed(val code: Int, val reason: String) : Event
        data class Failure(val failure: ConnectionFailure) : Event
        class Audio(val frame: ByteArray) : Event
        class AudioError(val error: Throwable) : Event
        data object UserStop : Event
        data object FinishStop : Event
        data object UserCancel : Event
        data object ReadyTimeout : Event
        data object DoneTimeout : Event
        data object MaxDurationTimeout : Event
    }

    private companion object {
        /** Pre-ready buffer cap is READY_TIMEOUT_MS plus this margin (plan §2.2). */
        const val PRE_READY_EXTRA_MS = 2_000L

        /** A5: the backstop fires this long after `maxDurationMs` of wall-clock time. */
        const val MAX_DURATION_GRACE_MS = 2_000L

        /**
         * A16: cap on the upload allowance added to the done timer. The largest backlog the session
         * can queue is the whole pre-ready buffer plus the 2 s backpressure limit.
         */
        const val MAX_STOP_UPLOAD_ALLOWANCE_MS =
            ProtocolV1.READY_TIMEOUT_MS + PRE_READY_EXTRA_MS + ProtocolV1.MAX_PENDING_AUDIO_MS
    }
}

/**
 * Decides when the outgoing queue means "network too slow". The one-off pre-ready flush earns an
 * allowance equal to the flushed bytes, which decays at half real time; once the queue drains to
 * the limit the allowance is gone for good, so a later stall trips within ~2 s.
 */
internal class BackpressurePolicy(
    private val format: PcmFormat,
    private val maxPendingMs: Long = ProtocolV1.MAX_PENDING_AUDIO_MS,
) {
    private var flushedBytes = 0L
    private var flushedAtMs = 0L

    fun onFlush(bytes: Long, nowMs: Long) {
        flushedBytes = bytes
        flushedAtMs = nowMs
    }

    fun isTooSlow(queuedBytes: Long, nowMs: Long): Boolean {
        val limit = format.bytesForMillis(maxPendingMs)
        if (queuedBytes <= limit) {
            flushedBytes = 0L
            return false
        }
        val drained = (nowMs - flushedAtMs) * format.bytesPerSecond / 2000L
        val allowance = (flushedBytes - drained).coerceAtLeast(0L)
        return queuedBytes > limit + allowance
    }
}
