package com.aprouxdev.vocalhome.audio

/**
 * The frame assembly of [AudioRecordCapture]'s capture loop, without AudioRecord (A22).
 * PURE KOTLIN, so the [AudioCapture] frame contract is JVM-unit-testable.
 *
 * Reads through [read] (AudioRecord.read semantics: bytes read, or a negative error code) while
 * [isRunning], and delivers:
 * - every full frame of [frameSizeBytes] as a NEW array: `RecordingSession` keeps frame references
 *   in its pre-ready buffer, so a reused buffer would flush N copies of the latest 100 ms;
 * - then, once reading stops, the partial frame rounded down to an even size, when non-empty;
 * - nothing at all after [onError], which is only reported for a failure while still running.
 */
internal fun readPcmFrames(
    frameSizeBytes: Int,
    isRunning: () -> Boolean,
    read: (buffer: ByteArray, offset: Int, length: Int) -> Int,
    onFrame: (ByteArray) -> Unit,
    onError: (Throwable) -> Unit,
) {
    var buffer = ByteArray(frameSizeBytes)
    var filled = 0
    var failed = false
    try {
        while (isRunning()) {
            val n = read(buffer, filled, frameSizeBytes - filled)
            if (n < 0) {
                if (isRunning()) {
                    failed = true
                    onError(AudioCaptureException(permissionDenied = false, message = "read=$n"))
                }
                break
            }
            filled += n
            if (filled == frameSizeBytes) {
                onFrame(buffer)
                buffer = ByteArray(frameSizeBytes)
                filled = 0
            }
        }
    } catch (e: Exception) {
        if (isRunning()) {
            failed = true
            onError(e)
        }
    }
    // No frame may follow onError; otherwise the tail of the last word is kept.
    val tail = filled - filled % 2
    if (!failed && tail > 0) onFrame(buffer.copyOf(tail))
}
