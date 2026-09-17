package com.aprouxdev.vocalhome.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingWakeLockTimeoutTest {

    @Test
    fun coversMaxDurationPlusStopTimeoutPlusMargin() {
        assertEquals(100_000L, recordingWakeLockTimeoutMs(60_000L))
        assertEquals(40_000L + 3_600_000L, recordingWakeLockTimeoutMs(3_600_000L))
    }

    @Test
    fun hugeServerMaxDuration_isCappedFarBelowHandlerOverflow() {
        val hundredYearsMs = 100L * 365 * 24 * 60 * 60_000L
        for (maxDurationMs in listOf(Long.MAX_VALUE, Long.MAX_VALUE - 40_000L, 1_000_000_000_000_000L)) {
            val timeout = recordingWakeLockTimeoutMs(maxDurationMs)
            assertEquals(MAX_RECORDING_WAKE_LOCK_MS + 40_000L, timeout)
            // Handler.postDelayed computes uptimeMillis() + timeout: it must not wrap.
            assertTrue(Long.MAX_VALUE - timeout > hundredYearsMs)
        }
    }

    @Test
    fun negativeInputNeverYieldsAShorterTimeout() {
        assertEquals(40_000L, recordingWakeLockTimeoutMs(-1L))
    }
}
