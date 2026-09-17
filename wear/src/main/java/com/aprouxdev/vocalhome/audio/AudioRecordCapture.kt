package com.aprouxdev.vocalhome.audio

import android.annotation.SuppressLint
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.aprouxdev.vocalhome.net.PcmFormat
import com.aprouxdev.vocalhome.net.ProtocolV1
import java.nio.ByteOrder
import kotlin.math.max

/**
 * [AudioCapture] on top of [AudioRecord]: PCM16 mono, ~100 ms frames, read on a dedicated
 * `vh-audio` thread that is also the only place the record is released.
 *
 * Race handling with [stop] (see [AudioCapture.stop]): the configuration probe runs outside [lock]
 * and the record/thread are published under it at the very end, so either [stop] wins and [start]
 * releases the microphone itself, or [start] wins and [stop] sees a real record and thread.
 */
class AudioRecordCapture : AudioCapture {
    private val lock = Any()

    @Volatile
    private var stopped = false

    @Volatile
    private var running = false

    private var record: AudioRecord? = null
    private var thread: Thread? = null

    // The service checks RECORD_AUDIO first; a SecurityException is still mapped below.
    @SuppressLint("MissingPermission")
    override fun start(onFrame: (ByteArray) -> Unit, onError: (Throwable) -> Unit): PcmFormat {
        for (rate in ProtocolV1.CAPTURE_SAMPLE_RATES) {
            val minBuffer = AudioRecord.getMinBufferSize(
                rate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) continue
            val format = PcmFormat(sampleRate = rate)
            for (source in SOURCES) {
                if (stopped) throw stoppedDuringStart()
                val rec = open(source, format, minBuffer) ?: continue
                synchronized(lock) {
                    if (stopped) {
                        runCatching { rec.stop() }
                        rec.release()
                        throw stoppedDuringStart()
                    }
                    running = true
                    record = rec
                    thread = Thread(
                        { captureLoop(rec, format, onFrame, onError) },
                        THREAD_NAME,
                    ).also { it.start() }
                }
                Log.i(TAG, "capturing at $rate Hz from source $source")
                return format
            }
        }
        throw AudioCaptureException(
            permissionDenied = false,
            message = "no AudioRecord configuration could be started",
        )
    }

    override fun stop() {
        stopped = true
        val (r, t) = synchronized(lock) { record to thread }
        if (r == null) return // start() has not published: it releases the record itself
        running = false
        runCatching { r.stop() } // unblocks the pending read
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (t.isAlive) Log.w(TAG, "capture thread still alive after ${JOIN_TIMEOUT_MS} ms")
        }
    }

    /** Returns a started, recording [AudioRecord], or null when this combination is unusable. */
    @SuppressLint("MissingPermission")
    private fun open(source: Int, format: PcmFormat, minBuffer: Int): AudioRecord? {
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setSampleRate(format.sampleRate)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(max(minBuffer, format.frameSizeBytes * 4))
                .build()
        } catch (e: UnsupportedOperationException) {
            Log.d(TAG, "source $source @ ${format.sampleRate} Hz unsupported: $e")
            return null
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "source $source @ ${format.sampleRate} Hz rejected: $e")
            return null
        } catch (e: SecurityException) {
            throw AudioCaptureException(
                permissionDenied = true,
                message = "RECORD_AUDIO not granted",
                cause = e,
            )
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            rec.release()
            return null
        } catch (e: SecurityException) {
            rec.release()
            throw AudioCaptureException(
                permissionDenied = true,
                message = "RECORD_AUDIO not granted",
                cause = e,
            )
        }
        // Another app holding the microphone leaves the record initialised but not recording.
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { rec.stop() }
            rec.release()
            return null
        }
        return rec
    }

    private fun captureLoop(
        rec: AudioRecord,
        format: PcmFormat,
        onFrame: (ByteArray) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
                Log.e(TAG, "native byte order is big-endian: PCM will not be pcm_s16le")
            }
            readPcmFrames(
                frameSizeBytes = format.frameSizeBytes,
                isRunning = { running },
                read = { buffer, offset, length -> rec.read(buffer, offset, length) },
                onFrame = onFrame,
                onError = onError,
            )
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun stoppedDuringStart() = AudioCaptureException(
        permissionDenied = false,
        message = "stopped before start completed",
    )

    private companion object {
        const val TAG = "AudioRecordCapture"
        const val THREAD_NAME = "vh-audio"
        const val JOIN_TIMEOUT_MS = 1_000L

        /** ASR-tuned source first (no AGC / noise suppression), plain microphone as fallback. */
        val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
    }
}
