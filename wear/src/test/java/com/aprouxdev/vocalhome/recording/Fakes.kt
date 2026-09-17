package com.aprouxdev.vocalhome.recording

import com.aprouxdev.vocalhome.audio.AudioCapture
import com.aprouxdev.vocalhome.audio.AudioCaptureException
import com.aprouxdev.vocalhome.net.ClientMessage
import com.aprouxdev.vocalhome.net.PcmFormat
import com.aprouxdev.vocalhome.net.TranscriptionClient
import com.aprouxdev.vocalhome.net.TranscriptionConnection
import com.aprouxdev.vocalhome.net.TranscriptionListener

/**
 * Synchronous, never-blocking microphone. The session loop runs on the test thread under
 * StandardTestDispatcher, so nothing here may wait: a blocking fake would block the only thread
 * able to release it.
 */
class FakeAudioCapture(
    var format: PcmFormat = PcmFormat(16_000),
    /** Thrown by [start] when set. */
    var startFailure: Throwable? = null,
) : AudioCapture {
    var startCount = 0
        private set
    var stopCount = 0
        private set
    var capturing = false
        private set

    /** Delivered synchronously inside [stop], mirroring the real join contract. */
    var tailFrames: List<ByteArray> = emptyList()

    /** Delivered through onError inside [stop], after [tailFrames]. */
    var errorOnStop: Throwable? = null

    /**
     * Called from inside [start] before the fake publishes its running state, so a test can make
     * something happen "while start() is still probing". Plain call only, never a latch.
     */
    var onStartInvoked: (() -> Unit)? = null

    /**
     * What a start() that lost the race to stop() does: throw (the default, like the real capture)
     * or return normally with capture running, so the caller's own stop() must clean up.
     */
    var throwWhenStoppedDuringStart: Boolean = true

    private var stopped = false
    private var onFrame: ((ByteArray) -> Unit)? = null
    private var onError: ((Throwable) -> Unit)? = null

    override fun start(onFrame: (ByteArray) -> Unit, onError: (Throwable) -> Unit): PcmFormat {
        startCount++
        onStartInvoked?.invoke()
        startFailure?.let { throw it }
        if (stopped && throwWhenStoppedDuringStart) {
            throw AudioCaptureException(
                permissionDenied = false,
                message = "stopped before start completed",
            )
        }
        this.onFrame = onFrame
        this.onError = onError
        capturing = true
        return format
    }

    override fun stop() {
        stopCount++
        stopped = true
        if (!capturing) return
        capturing = false
        val frameSink = onFrame
        val tail = tailFrames
        tailFrames = emptyList()
        tail.forEach { frameSink?.invoke(it) }
        val error = errorOnStop
        errorOnStop = null
        if (error != null) onError?.invoke(error)
    }

    fun emit(frame: ByteArray) {
        checkNotNull(onFrame) { "start() has not succeeded" }.invoke(frame)
    }

    fun emitError(
        error: Throwable = AudioCaptureException(permissionDenied = false, message = "read=-3"),
    ) {
        checkNotNull(onError) { "start() has not succeeded" }.invoke(error)
    }
}

class FakeTranscriptionClient(
    val connection: FakeConnection = FakeConnection(),
) : TranscriptionClient {
    var url: String? = null
        private set
    var token: String? = null
        private set
    var listener: TranscriptionListener? = null
        private set
    var connectCount = 0
        private set

    /** Thrown by [connect] when set (off-contract, used to exercise the loop's catch-all). */
    var connectFailure: RuntimeException? = null

    /**
     * Called from inside [connect] just before the connection is returned, so a test can make
     * something happen "after connect() started but before the session stored the connection".
     */
    var onConnectInvoked: (() -> Unit)? = null

    override fun connect(
        url: String,
        token: String,
        listener: TranscriptionListener,
    ): TranscriptionConnection {
        connectCount++
        connectFailure?.let { throw it }
        this.url = url
        this.token = token
        this.listener = listener
        onConnectInvoked?.invoke()
        return connection
    }
}

class FakeConnection : TranscriptionConnection {
    /** Every [ClientMessage] and audio [ByteArray] handed to the transport, in order. */
    val sent: MutableList<Any> = mutableListOf()
    var queued: Long = 0L
    var sendReturns: Boolean = true
    val closeCalls: MutableList<Int> = mutableListOf()
    var cancelled: Boolean = false
        private set

    /** Thrown by [sendAudio] before anything is recorded. */
    var sendAudioFailure: RuntimeException? = null

    /** Thrown by [close] after the call is recorded. */
    var closeFailure: RuntimeException? = null

    val messages: List<ClientMessage> get() = sent.filterIsInstance<ClientMessage>()
    val audioFrames: List<ByteArray> get() = sent.filterIsInstance<ByteArray>()

    override fun send(message: ClientMessage): Boolean {
        sent += message
        return sendReturns
    }

    override fun sendAudio(frame: ByteArray): Boolean {
        sendAudioFailure?.let { throw it }
        sent += frame.copyOf()
        // Same guard as the real transport (NET).
        require(frame.isNotEmpty() && frame.size % 2 == 0) { "invalid frame size ${frame.size}" }
        return sendReturns
    }

    override fun queuedBytes(): Long = queued

    override fun close(code: Int, reason: String?): Boolean {
        closeCalls += code
        closeFailure?.let { throw it }
        return sendReturns
    }

    override fun cancel() {
        cancelled = true
    }
}
