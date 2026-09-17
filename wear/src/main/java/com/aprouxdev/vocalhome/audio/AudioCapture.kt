package com.aprouxdev.vocalhome.audio

import com.aprouxdev.vocalhome.net.PcmFormat

class AudioCaptureException(
    val permissionDenied: Boolean,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

interface AudioCapture {
    /**
     * Opens the microphone and starts capturing on a capture-owned thread. Blocking: it may try
     * several source/sample-rate combinations, so it must not be called on the main thread.
     *
     * [onFrame] receives little-endian PCM16 mono frames of ~100 ms; a final shorter frame with an
     * even size may be delivered while stopping. [onError] is called at most once, on a read
     * failure, and is followed by no further frames. Both callbacks run on the capture thread and
     * must not block.
     *
     * @return the format actually captured (16000 preferred, then 48000, then 44100).
     * @throws AudioCaptureException when no configuration could be initialised and started
     *   (a missing RECORD_AUDIO permission is reported with `permissionDenied = true`).
     */
    fun start(onFrame: (ByteArray) -> Unit, onError: (Throwable) -> Unit): PcmFormat

    /**
     * Stops and releases the microphone. Thread-safe and idempotent.
     *
     * Returns only once the capture thread has exited, so every tail frame has already been
     * delivered to [onFrame] when this returns and no callback fires afterwards. Bounded: it
     * unblocks the pending read first and then joins with a 1 s cap. The underlying AudioRecord is
     * released on the capture thread only, so a timed-out join can never race a pending read.
     *
     * A [stop] that happens BEFORE or DURING a [start] is also honoured: it latches a "stopped"
     * flag, and that [start] must then release whatever it opened and return (or throw) without
     * leaving the microphone capturing. Callers may therefore call [stop] from another thread while
     * [start] is still probing configurations, which is exactly what `RecordingSession.shutdown()`
     * does from `Service.onDestroy`. [stop] must never block behind an in-flight [start].
     */
    fun stop()
}
