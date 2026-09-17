package com.aprouxdev.vocalhome.net

/**
 * WebSocket protocol v1 model (docs/websocket-protocol.md).
 * PURE KOTLIN: no android.* imports, so NET and CORE stay JVM-unit-testable.
 * JSON encoding/decoding is owned by Unit NET (ProtocolCodec).
 */
object ProtocolV1 {
    const val PROTOCOL_VERSION: Int = 1
    const val ENCODING_PCM_S16LE: String = "pcm_s16le"
    const val PREFERRED_SAMPLE_RATE: Int = 16_000

    /** Capture attempts, in order. Server MUST accept 16000 and SHOULD accept 44100/48000. */
    val CAPTURE_SAMPLE_RATES: List<Int> = listOf(16_000, 48_000, 44_100)

    const val FRAME_DURATION_MS: Int = 100
    const val DEFAULT_MAX_DURATION_MS: Long = 60_000L

    /** Client ping period (protocol section 1). */
    const val PING_INTERVAL_MS: Long = 15_000L

    /**
     * Client waits this long for `final` + `done` after `stop` (protocol section 2.1), plus the audio
     * still queued behind `stop` at real-time rate (at most +16 s, plan A16).
     */
    const val STOP_TIMEOUT_MS: Long = 10_000L

    /** More than this much audio pending in the outgoing queue => cancel + "network too slow". */
    const val MAX_PENDING_AUDIO_MS: Long = 2_000L

    // ---- Local safeguards, not mandated by the protocol document ----

    /** OkHttp connect timeout for the HTTP upgrade. */
    const val CONNECT_TIMEOUT_MS: Long = 10_000L

    /**
     * Budget from connect() to `ready`. MUST stay strictly greater than [CONNECT_TIMEOUT_MS]:
     * otherwise a slow connect always surfaces as ReadyTimeout with no budget left for
     * start -> ready. It also bounds the pre-ready audio buffer.
     */
    const val READY_TIMEOUT_MS: Long = 12_000L

    /** After a graceful close(), the transport hard-cancels the socket if the peer stays silent. */
    const val CLOSE_GRACE_MS: Long = 2_000L

    const val CLOSE_NORMAL: Int = 1000
    const val CLOSE_GOING_AWAY: Int = 1001

    const val ERROR_TOO_LONG: String = "too_long"
    const val ERROR_INTERNAL: String = "internal"
}

/** Format announced in `start.format`. v1 is pcm_s16le, mono. */
data class PcmFormat(
    val sampleRate: Int,
    val channels: Int = 1,
    val encoding: String = ProtocolV1.ENCODING_PCM_S16LE,
) {
    /** 16-bit samples => 2 bytes per sample per channel. */
    val bytesPerSecond: Int get() = sampleRate * channels * 2

    /** ~100 ms frame, always even: 3200 @16k, 9600 @48k, 8820 @44.1k. */
    val frameSizeBytes: Int get() = sampleRate * ProtocolV1.FRAME_DURATION_MS / 1000 * channels * 2

    /** Bytes for [millis] of audio, rounded down to a whole sample so the count is always even. */
    fun bytesForMillis(millis: Long): Long {
        val raw = millis * bytesPerSecond / 1000L
        return raw - raw % (channels * 2L)
    }

    fun millisForBytes(bytes: Long): Long = bytes * 1000L / bytesPerSecond
}

/** Client -> server text messages. */
sealed interface ClientMessage {
    val sessionId: String

    data class Start(
        override val sessionId: String,
        val deviceId: String,
        val format: PcmFormat,
        /** BCP-47 tag; omitted from the JSON when null (server default applies). */
        val language: String?,
    ) : ClientMessage

    data class Stop(override val sessionId: String) : ClientMessage

    data class Cancel(override val sessionId: String) : ClientMessage
}

/** Server -> client text messages. Malformed JSON and unknown types are dropped by the codec. */
sealed interface ServerMessage {
    val sessionId: String?

    data class Ready(override val sessionId: String?, val maxDurationMs: Long?) : ServerMessage

    /** Replaces (never appends to) the previous partial. */
    data class Partial(override val sessionId: String?, val text: String) : ServerMessage

    data class Final(override val sessionId: String?, val text: String) : ServerMessage

    data class Error(
        override val sessionId: String?,
        val code: String,
        val message: String,
        val fatal: Boolean,
    ) : ServerMessage

    data class Done(override val sessionId: String?) : ServerMessage
}

/** Why the connection could not be established, or was lost, at transport level. */
sealed interface ConnectionFailure {
    /** The upgrade was answered with HTTP 401. */
    data object Unauthorized : ConnectionFailure

    /** The upgrade was answered with another non-101 HTTP status. */
    data class HttpStatus(val code: Int) : ConnectionFailure

    /** DNS/TCP/TLS/IO failure, missed pong, cleartext blocked, invalid URL, ... */
    data class Network(val message: String) : ConnectionFailure
}

/**
 * Callbacks run on OkHttp threads, in wire order, never concurrently for one connection.
 * [onOpen] is delivered at most once, before any [onMessage].
 * Exactly one terminal callback ([onClosed] or [onFailure]) is delivered, and nothing after it.
 * Nothing at all is delivered once [TranscriptionConnection.cancel] has been called.
 */
interface TranscriptionListener {
    fun onOpen()

    fun onMessage(message: ServerMessage)

    /** A close frame was received from the peer, or a client-initiated close handshake completed. */
    fun onClosed(code: Int, reason: String)

    fun onFailure(failure: ConnectionFailure)
}

/** Thread-safe, non-blocking handle on ONE WebSocket (one recording = one connection). */
interface TranscriptionConnection {
    /** Encodes and enqueues a text frame. False when the socket is closing, closed or failed. */
    fun send(message: ClientMessage): Boolean

    /** Enqueues a binary frame; [frame] must have an even, NON-ZERO size and is copied. */
    fun sendAudio(frame: ByteArray): Boolean

    /** Bytes enqueued but not yet written to the network (OkHttp WebSocket.queueSize()). */
    fun queuedBytes(): Long

    /**
     * Starts a graceful close handshake.
     *
     * The implementation MUST hard-cancel the socket after [ProtocolV1.CLOSE_GRACE_MS] if no
     * terminal callback has arrived by then, so no socket ever outlives its session. This matters
     * on the "network too slow" path: OkHttp's outgoing queue is FIFO, so the close frame can sit
     * behind megabytes of queued audio and would otherwise keep uploading for a long time.
     */
    fun close(code: Int, reason: String?): Boolean

    /** Releases the socket immediately and suppresses all further listener callbacks. Idempotent. */
    fun cancel()
}

fun interface TranscriptionClient {
    /**
     * Starts connecting asynchronously and returns immediately; never blocks and never throws.
     * Sends `Authorization: Bearer <token>` when [token] is not blank.
     * An unusable URL is reported as [ConnectionFailure.Network] through [listener], possibly
     * synchronously, and the returned connection is an inert, already-closed one.
     */
    fun connect(url: String, token: String, listener: TranscriptionListener): TranscriptionConnection
}
