package com.aprouxdev.vocalhome.recording

import com.aprouxdev.vocalhome.audio.AudioCaptureException
import com.aprouxdev.vocalhome.net.ClientMessage
import com.aprouxdev.vocalhome.net.ConnectionFailure
import com.aprouxdev.vocalhome.net.PcmFormat
import com.aprouxdev.vocalhome.net.ServerMessage
import com.aprouxdev.vocalhome.net.TranscriptionListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SESSION_ID = "8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10"
private const val URL = "wss://backend.test/ws/audio"
private const val TOKEN = "secret"
private const val DEVICE_ID = "3c1d7e52-device"
private const val LANGUAGE = "fr-FR"
private const val FRAME_16K = 3200

private val PCM_16K = PcmFormat(16_000)
private val PCM_48K = PcmFormat(48_000)

private fun frame(fill: Int, size: Int = FRAME_16K): ByteArray = ByteArray(size) { fill.toByte() }

private fun startMessage(): ClientMessage =
    ClientMessage.Start(SESSION_ID, DEVICE_ID, PCM_16K, LANGUAGE)

private fun assertAudio(expected: ByteArray, actual: Any?) {
    assertTrue("expected an audio frame, got $actual", actual is ByteArray)
    assertArrayEquals(expected, actual as ByteArray)
}

/** Drives one session on the TestScope's virtual clock. Every input is followed by runCurrent(). */
@OptIn(ExperimentalCoroutinesApi::class)
private class Harness(private val test: TestScope, format: PcmFormat) {
    val audio = FakeAudioCapture(format)
    val connection = FakeConnection()
    val client = FakeTranscriptionClient(connection)
    val session = RecordingSession(
        config = SessionConfig(URL, TOKEN, DEVICE_ID, LANGUAGE),
        client = client,
        audio = audio,
        scope = test.backgroundScope,
        elapsedRealtime = { test.testScheduler.currentTime },
        newSessionId = { SESSION_ID },
    )

    val state: RecordingState get() = session.state.value
    val listener: TranscriptionListener
        get() = checkNotNull(client.listener) { "connect() not called" }

    fun step() {
        test.runCurrent()
    }

    fun advance(millis: Long) {
        test.advanceTimeBy(millis)
        test.runCurrent()
    }

    fun begin() {
        session.start()
        step()
    }

    fun open() {
        listener.onOpen()
        step()
    }

    fun server(message: ServerMessage) {
        listener.onMessage(message)
        step()
    }

    fun ready(maxDurationMs: Long? = null) {
        server(ServerMessage.Ready(SESSION_ID, maxDurationMs))
    }

    fun emit(vararg frames: ByteArray) {
        frames.forEach { audio.emit(it) }
        step()
    }

    fun userStop() {
        session.stop()
        step()
    }

    fun userCancel() {
        session.cancel()
        step()
    }

    /** Preparing -> Connecting -> Recording with no pre-ready audio. */
    fun toRecording(maxDurationMs: Long? = null) {
        begin()
        open()
        ready(maxDurationMs)
    }

    fun stopCount(): Int = connection.messages.count { it is ClientMessage.Stop }
    fun cancelCount(): Int = connection.messages.count { it is ClientMessage.Cancel }
}

private fun TestScope.harness(format: PcmFormat = PCM_16K): Harness = Harness(this, format)

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingSessionTest {

    // 1
    @Test
    fun happyPath_buffersUntilReady_flushesInOrder_tailBeforeStop_completes() = runTest {
        val h = harness()
        assertEquals(RecordingState.Preparing, h.state)

        h.begin()
        assertEquals(1, h.client.connectCount)
        assertEquals(URL, h.client.url)
        assertEquals(TOKEN, h.client.token)
        assertEquals(RecordingState.Connecting(SESSION_ID, 0L), h.state)

        val a = frame(1)
        val b = frame(2)
        h.emit(a, b)
        assertTrue("no audio before open", h.connection.sent.isEmpty())

        h.open()
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)

        val c = frame(3)
        h.emit(c)
        assertEquals("no audio before ready", 1, h.connection.sent.size)

        h.ready()
        assertEquals(RecordingState.Recording(SESSION_ID, 0L, 60_000L, ""), h.state)
        assertEquals(4, h.connection.sent.size)
        assertAudio(a, h.connection.sent[1])
        assertAudio(b, h.connection.sent[2])
        assertAudio(c, h.connection.sent[3])

        val d = frame(4)
        h.emit(d)
        assertEquals(5, h.connection.sent.size)
        assertAudio(d, h.connection.sent[4])

        h.server(ServerMessage.Partial(SESSION_ID, "allume"))
        assertEquals(RecordingState.Recording(SESSION_ID, 0L, 60_000L, "allume"), h.state)
        h.server(ServerMessage.Partial(SESSION_ID, "allume la"))
        assertEquals(RecordingState.Recording(SESSION_ID, 0L, 60_000L, "allume la"), h.state)

        val tail = frame(5, size = 1600)
        h.audio.tailFrames = listOf(tail)
        h.userStop()
        assertEquals(7, h.connection.sent.size)
        assertAudio(tail, h.connection.sent[5])
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent[6])
        assertFalse(h.audio.capturing)
        assertEquals(RecordingState.Finalizing(SESSION_ID, "allume la"), h.state)

        h.server(ServerMessage.Partial(SESSION_ID, "allume la lumière"))
        assertEquals(RecordingState.Finalizing(SESSION_ID, "allume la lumière"), h.state)
        h.server(ServerMessage.Partial(SESSION_ID, "allume la lumière du"))
        assertEquals(RecordingState.Finalizing(SESSION_ID, "allume la lumière du"), h.state)

        h.server(ServerMessage.Final(SESSION_ID, "allume la lumière du salon"))
        assertTrue(h.connection.closeCalls.isEmpty())
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Completed(SESSION_ID, "allume la lumière du salon"), h.state)
        assertFalse(h.connection.cancelled)
        assertEquals(7, h.connection.sent.size)

        // Every timer died with the session.
        h.advance(120_000L)
        assertEquals(RecordingState.Completed(SESSION_ID, "allume la lumière du salon"), h.state)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(7, h.connection.sent.size)
    }

    // 2
    @Test
    fun ready_withoutMaxDuration_defaultsTo60s() = runTest {
        val h = harness()
        h.toRecording(maxDurationMs = null)
        assertEquals(60_000L, (h.state as RecordingState.Recording).maxDurationMs)
    }

    @Test
    fun ready_withMaxDuration_isUsedVerbatim() = runTest {
        val h = harness()
        h.toRecording(maxDurationMs = 600_000L)
        assertEquals(600_000L, (h.state as RecordingState.Recording).maxDurationMs)
    }

    // 3a
    @Test
    fun stopAfterOpenedBeforeReady_finalizesImmediately_thenFlushesAndStops() = runTest {
        val h = harness()
        h.begin()
        h.open()
        val a = frame(1)
        h.emit(a)
        val tail = frame(2, size = 800)
        h.audio.tailFrames = listOf(tail)

        h.userStop()
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertFalse(h.audio.capturing)
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)

        h.ready()
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertEquals(4, h.connection.sent.size)
        assertEquals(startMessage(), h.connection.sent[0])
        assertAudio(a, h.connection.sent[1])
        assertAudio(tail, h.connection.sent[2])
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent[3])

        h.server(ServerMessage.Final(SESSION_ID, "ok"))
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "ok"), h.state)
        assertEquals(listOf(1000), h.connection.closeCalls)
    }

    // 3b
    @Test
    fun stopBeforeOpened_stillSendsStart_thenFlushesAndStops() = runTest {
        val h = harness()
        h.begin()
        val a = frame(1)
        h.emit(a)

        h.userStop()
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertTrue(h.connection.sent.isEmpty())

        h.open()
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)

        h.ready()
        assertEquals(3, h.connection.sent.size)
        assertAudio(a, h.connection.sent[1])
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent[2])

        h.server(ServerMessage.Final(SESSION_ID, "salut"))
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "salut"), h.state)
    }

    // 3c
    @Test
    fun preOpenFailureAfterStop_isUnauthorized_notConnectionLost() = runTest {
        val h = harness()
        h.begin()
        h.userStop()
        h.listener.onFailure(ConnectionFailure.Unauthorized)
        h.step()
        assertEquals(RecordingState.Failed(RecordingError.Unauthorized), h.state)
    }

    // 4
    @Test
    fun maxDuration_truncatesToEvenBytes_skipsEmptyRemainder_stopsOnce() = runTest {
        val h = harness()
        h.toRecording(maxDurationMs = 250L) // 8000 bytes at 16 kHz
        val frames = Array(4) { frame(it + 1) }
        h.emit(*frames)

        val audio = h.connection.audioFrames
        assertEquals(listOf(3200, 3200, 1600), audio.map { it.size })
        assertEquals(8000, audio.sumOf { it.size })
        assertArrayEquals(frames[2].copyOf(1600), audio[2])
        assertTrue("no empty frame", audio.none { it.isEmpty() })
        assertEquals(1, h.stopCount())
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
    }

    // A5
    @Test
    fun maxDuration_wallClockBackstop_stopsWhenFramesStopArriving() = runTest {
        val h = harness()
        h.toRecording(maxDurationMs = 1_000L)

        h.advance(2_999L)
        assertEquals(0, h.stopCount())
        assertTrue(h.state is RecordingState.Recording)

        h.advance(1L)
        assertEquals(1, h.stopCount())
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
    }

    // 5
    @Test
    fun stopTimeout_withoutFinal_failsAfter10s() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        assertEquals(1, h.stopCount())

        h.advance(9_999L)
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertTrue(h.connection.closeCalls.isEmpty())

        h.advance(1L)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Failed(RecordingError.StopTimeout), h.state)
    }

    @Test
    fun stopTimeout_withFinal_completes() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        h.server(ServerMessage.Final(SESSION_ID, "presque"))

        h.advance(10_000L)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Completed(SESSION_ID, "presque"), h.state)
    }

    // 6
    @Test
    fun readyTimeout_beforeOpened_cancelsSocketAndSendsNothing() = runTest {
        val h = harness()
        h.begin()

        h.advance(11_999L)
        assertTrue(h.state is RecordingState.Connecting)

        h.advance(1L)
        assertEquals(RecordingState.Failed(RecordingError.ReadyTimeout), h.state)
        assertTrue(h.connection.cancelled)
        assertTrue(h.connection.sent.isEmpty())
        assertTrue(h.connection.closeCalls.isEmpty())
        assertFalse(h.audio.capturing)
    }

    @Test
    fun readyTimeout_afterOpened_sendsCancelThenClose() = runTest {
        val h = harness()
        h.begin()
        h.open()

        h.advance(12_000L)
        assertEquals(RecordingState.Failed(RecordingError.ReadyTimeout), h.state)
        assertEquals(listOf(startMessage(), ClientMessage.Cancel(SESSION_ID)), h.connection.sent)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.connection.cancelled)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun preReadyOverflow_actsAsReadyTimeout() = runTest {
        val h = harness()
        h.begin()
        h.open()

        // Cap = 14 s at 16 kHz = 448 000 bytes = 140 frames.
        h.emit(*Array(140) { frame(1) })
        assertTrue(h.state is RecordingState.Connecting)

        h.emit(frame(2))
        assertEquals(RecordingState.Failed(RecordingError.ReadyTimeout), h.state)
        assertEquals(listOf(startMessage(), ClientMessage.Cancel(SESSION_ID)), h.connection.sent)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.audio.capturing)
    }

    // 7
    @Test
    fun preOpenFailure_unauthorized_isNotRetried() = runTest {
        val h = harness()
        h.begin()
        h.listener.onFailure(ConnectionFailure.Unauthorized)
        h.step()
        assertEquals(RecordingState.Failed(RecordingError.Unauthorized), h.state)

        h.advance(30_000L)
        assertEquals(1, h.client.connectCount)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun preOpenFailure_httpStatusAndNetwork_areConnectionFailed() = runTest {
        val http = harness()
        http.begin()
        http.listener.onFailure(ConnectionFailure.HttpStatus(500))
        http.step()
        assertEquals(RecordingState.Failed(RecordingError.ConnectionFailed("HTTP 500")), http.state)

        val network = harness()
        network.begin()
        network.listener.onFailure(ConnectionFailure.Network("connection refused"))
        network.step()
        assertEquals(
            RecordingState.Failed(RecordingError.ConnectionFailed("connection refused")),
            network.state,
        )
    }

    @Test
    fun failureAfterOpened_isConnectionLost() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.listener.onFailure(ConnectionFailure.Network("reset"))
        h.step()
        assertEquals(RecordingState.Failed(RecordingError.ConnectionLost(null)), h.state)
    }

    // 8
    @Test
    fun fatalErrorDuringRecording_cancelsSocket_sendsNothingMore() = runTest {
        val h = harness()
        h.toRecording()
        h.emit(frame(1))
        val sentBefore = h.connection.sent.size

        h.server(
            ServerMessage.Error(SESSION_ID, "transcription_failed", "engine down", fatal = true),
        )
        assertTrue(h.connection.cancelled)
        assertEquals(
            RecordingState.Failed(RecordingError.Server("transcription_failed", "engine down")),
            h.state,
        )
        assertFalse(h.audio.capturing)

        h.session.stop()
        h.session.cancel()
        h.advance(30_000L)
        assertEquals(sentBefore, h.connection.sent.size)
        assertTrue(h.connection.closeCalls.isEmpty())
    }

    @Test
    fun fatalErrorDuringConnecting_cancelsSocket_sendsNothingMore() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.emit(frame(1))

        h.server(ServerMessage.Error(null, "bad_format", "sampleRate not supported", fatal = true))
        assertTrue(h.connection.cancelled)
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)
        assertTrue(h.connection.closeCalls.isEmpty())
        assertEquals(
            RecordingState.Failed(RecordingError.Server("bad_format", "sampleRate not supported")),
            h.state,
        )
    }

    // 9
    @Test
    fun nonFatalTooLong_stopsAndFinalizes() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Error(SESSION_ID, "too_long", "limit reached", fatal = false))
        assertEquals(1, h.stopCount())
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
    }

    @Test
    fun nonFatalUnknownError_isIgnored() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Error(SESSION_ID, "slow_down", "whatever", fatal = false))
        assertTrue(h.state is RecordingState.Recording)
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)
    }

    // 10
    @Test
    fun networkTooSlow_cancelsAndFails() = runTest {
        val h = harness()
        h.toRecording()

        h.connection.queued = 64_000L // exactly 2 s at 16 kHz: not above the limit
        h.emit(frame(1))
        assertTrue(h.state is RecordingState.Recording)

        h.connection.queued = 64_002L
        h.emit(frame(2))
        assertEquals(RecordingState.Failed(RecordingError.NetworkTooSlow), h.state)
        assertEquals(ClientMessage.Cancel(SESSION_ID), h.connection.sent.last())
        assertEquals(1, h.cancelCount())
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun networkTooSlow_preReadyFlushIsNotMistakenForASlowNetwork() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.emit(*Array(50) { frame(1) }) // 5 s buffered before ready
        h.ready()
        assertEquals(50, h.connection.audioFrames.size)

        h.connection.queued = 160_000L // the whole flush is still queued
        h.emit(frame(2))
        assertTrue(h.state is RecordingState.Recording)
    }

    // 11
    @Test
    fun backpressure_flushAllowanceDoesNotTripThenDecays() {
        val policy = BackpressurePolicy(PCM_16K)
        policy.onFlush(160_000L, nowMs = 1_000L)
        assertFalse(policy.isTooSlow(160_000L, nowMs = 1_000L))
        // Allowance decays at half real time (16 bytes/ms at 16 kHz): 144 000 left after 1 s.
        assertFalse(policy.isTooSlow(150_000L, nowMs = 2_000L))
        // Allowance fully decayed after 10 s while the queue stayed above the limit.
        assertTrue(policy.isTooSlow(150_000L, nowMs = 11_000L))
    }

    @Test
    fun backpressure_allowanceIsGoneOnceTheQueueDrainsToTheLimit() {
        val policy = BackpressurePolicy(PCM_16K)
        policy.onFlush(160_000L, nowMs = 0L)
        assertFalse(policy.isTooSlow(64_000L, nowMs = 500L))
        assertTrue(policy.isTooSlow(64_002L, nowMs = 600L))
    }

    @Test
    fun backpressure_thresholdsAt16kAnd48k() {
        val p16 = BackpressurePolicy(PCM_16K)
        p16.onFlush(0L, nowMs = 0L)
        assertFalse(p16.isTooSlow(64_000L, nowMs = 0L))
        assertTrue(p16.isTooSlow(64_002L, nowMs = 0L))

        val p48 = BackpressurePolicy(PCM_48K)
        p48.onFlush(0L, nowMs = 0L)
        assertFalse(p48.isTooSlow(192_000L, nowMs = 0L))
        assertTrue(p48.isTooSlow(192_002L, nowMs = 0L))
    }

    @Test
    fun bytesForMillis_isAlwaysEven() {
        assertEquals(440L, PcmFormat(44_100).bytesForMillis(5L))
        assertEquals(8_000L, PCM_16K.bytesForMillis(250L))
        assertEquals(448_000L, PCM_16K.bytesForMillis(14_000L))
    }

    // 12
    @Test
    fun userCancelDuringRecording_sendsCancelAndCloses() = runTest {
        val h = harness()
        h.toRecording()
        h.userCancel()
        assertEquals(ClientMessage.Cancel(SESSION_ID), h.connection.sent.last())
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Idle, h.state)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun userCancelWhileConnectingBeforeOpened_cancelsSocketSilently() = runTest {
        val h = harness()
        h.begin()
        h.userCancel()
        assertTrue(h.connection.cancelled)
        assertTrue(h.connection.sent.isEmpty())
        assertEquals(RecordingState.Idle, h.state)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun userStopBeforeBeginIsDrained_goesIdleWithoutOpeningAnything() = runTest {
        val h = harness()
        h.session.stop()
        h.session.start()
        h.step()
        assertEquals(RecordingState.Idle, h.state)
        assertEquals(0, h.audio.startCount)
        assertEquals(0, h.client.connectCount)
    }

    // 13
    @Test
    fun connectionClosedDuringRecording_isConnectionLostWithPartial() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Partial(SESSION_ID, "bonjour"))
        h.listener.onClosed(1011, "internal")
        h.step()
        assertEquals(
            RecordingState.Failed(RecordingError.ConnectionLost(1011), "bonjour"),
            h.state,
        )
        assertFalse(h.audio.capturing)
    }

    @Test
    fun connectionClosedDuringFinalizing_afterFinal_completes() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        h.server(ServerMessage.Final(SESSION_ID, "bonjour"))
        h.listener.onClosed(1000, "")
        h.step()
        assertEquals(RecordingState.Completed(SESSION_ID, "bonjour"), h.state)
    }

    @Test
    fun connectionClosedDuringFinalizing_withoutFinal_isConnectionLost() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        h.server(ServerMessage.Partial(SESSION_ID, "bon"))
        h.listener.onClosed(1011, "")
        h.step()
        assertEquals(RecordingState.Failed(RecordingError.ConnectionLost(1011), "bon"), h.state)
    }

    // 14
    @Test
    fun setupFailure_permissionDenied_neverConnects() = runTest {
        val h = harness()
        h.audio.startFailure = AudioCaptureException(permissionDenied = true, message = "denied")
        h.begin()
        assertEquals(RecordingState.Failed(RecordingError.PermissionDenied), h.state)
        assertEquals(0, h.client.connectCount)
    }

    @Test
    fun setupFailure_microphoneUnavailable_neverConnects() = runTest {
        val h = harness()
        h.audio.startFailure = AudioCaptureException(permissionDenied = false, message = "busy")
        h.begin()
        assertEquals(RecordingState.Failed(RecordingError.MicrophoneUnavailable), h.state)
        assertEquals(0, h.client.connectCount)
    }

    // 15
    @Test
    fun doneWithoutFinal_fromRecording_isProtocolViolation() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(
            RecordingState.Failed(RecordingError.ProtocolViolation("done without final")),
            h.state,
        )
    }

    @Test
    fun doneWithoutFinal_fromFinalizing_isProtocolViolation() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(
            RecordingState.Failed(RecordingError.ProtocolViolation("done without final")),
            h.state,
        )
    }

    @Test
    fun secondFinal_isIgnored() = runTest {
        val h = harness()
        h.toRecording()
        h.userStop()
        h.server(ServerMessage.Final(SESSION_ID, "first"))
        h.server(ServerMessage.Final(SESSION_ID, "second"))
        assertEquals(RecordingState.Finalizing(SESSION_ID, "first"), h.state)
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "first"), h.state)
    }

    @Test
    fun earlyFinalDuringRecording_finalizesThenCompletesOnDone() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Final(SESSION_ID, "early"))
        assertTrue(h.state is RecordingState.Finalizing)
        assertEquals(1, h.stopCount())
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "early"), h.state)
    }

    // 16
    @Test
    fun shutdownWhileActive_cancelsClosesGoingAway_andNothingIsPublishedAfter() = runTest {
        val h = harness()
        h.toRecording()
        h.emit(frame(1))

        h.session.shutdown()
        assertEquals(ClientMessage.Cancel(SESSION_ID), h.connection.sent.last())
        assertEquals(listOf(1001), h.connection.closeCalls)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
        assertFalse(h.audio.capturing)
        val sentAfterShutdown = h.connection.sent.size

        h.listener.onMessage(ServerMessage.Final(SESSION_ID, "late"))
        h.listener.onMessage(ServerMessage.Done(SESSION_ID))
        h.session.stop()
        h.step()
        h.advance(30_000L)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
        assertEquals(sentAfterShutdown, h.connection.sent.size)
        assertEquals(listOf(1001), h.connection.closeCalls)
    }

    @Test
    fun shutdownWhileAudioStartInFlight_neverConnects_andReleasesTheMicrophone() = runTest {
        val h = harness()
        h.audio.onStartInvoked = { h.session.shutdown() }
        h.begin()

        // Either §2.6.1 row is fine: start() throws, or returns and the handler stops the mic.
        assertEquals(0, h.client.connectCount)
        assertTrue(h.audio.stopCount >= 1)
        assertFalse(h.audio.capturing)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
    }

    @Test
    fun shutdownWhileAudioStartInFlight_startReturnsAnyway_neverConnects() = runTest {
        val h = harness()
        h.audio.throwWhenStoppedDuringStart = false
        h.audio.onStartInvoked = { h.session.shutdown() }
        h.begin()

        assertEquals(0, h.client.connectCount)
        assertTrue(h.audio.stopCount >= 1)
        assertFalse(h.audio.capturing)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
    }

    @Test
    fun messagesForAnotherSession_areDropped_nullSessionIdIsAccepted() = runTest {
        val h = harness()
        h.toRecording()

        h.server(ServerMessage.Partial("another-session", "not ours"))
        h.server(ServerMessage.Done("another-session"))
        assertEquals(RecordingState.Recording(SESSION_ID, 0L, 60_000L, ""), h.state)
        assertTrue(h.connection.closeCalls.isEmpty())

        h.server(ServerMessage.Partial(null, "hello"))
        assertEquals(RecordingState.Recording(SESSION_ID, 0L, 60_000L, "hello"), h.state)
    }

    @Test
    fun audioErrorDuringRecording_cancelsAndFails() = runTest {
        val h = harness()
        h.toRecording()
        h.audio.emitError()
        h.step()
        assertEquals(ClientMessage.Cancel(SESSION_ID), h.connection.sent.last())
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Failed(RecordingError.MicrophoneUnavailable), h.state)
    }

    @Test
    fun audioErrorDuringFinalizing_isIgnored_sessionStillCompletes() = runTest {
        val h = harness()
        h.toRecording()
        // Lands in the channel after the tail and just ahead of FinishStop.
        h.audio.errorOnStop = AudioCaptureException(permissionDenied = false, message = "read=-3")
        h.userStop()
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertEquals(1, h.stopCount())
        assertEquals(0, h.cancelCount())

        h.server(ServerMessage.Final(SESSION_ID, "fin"))
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "fin"), h.state)
    }

    // 17
    @Test
    fun stopThreeTimes_sendsOneStop_thenCancelSendsOneCancel() = runTest {
        val h = harness()
        h.toRecording()
        h.session.stop()
        h.session.stop()
        h.session.stop()
        h.step()
        assertEquals(1, h.stopCount())
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)

        h.userCancel()
        assertEquals(1, h.cancelCount())
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Idle, h.state)
    }

    // 18
    @Test
    fun handlerException_doesNotEscape_failsAsInternalProtocolViolation() = runTest {
        val h = harness()
        h.connection.sendAudioFailure = IllegalArgumentException("bad frame")
        h.toRecording()
        h.emit(frame(1))

        assertEquals(
            RecordingState.Failed(RecordingError.ProtocolViolation("internal")),
            h.state,
        )
        // teardownCancel: `start` was sent, so Cancel + close(1000) rather than cancel().
        assertEquals(ClientMessage.Cancel(SESSION_ID), h.connection.sent.last())
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun handlerException_whoseTeardownAlsoThrows_stillFails() = runTest {
        val h = harness()
        h.connection.sendAudioFailure = IllegalArgumentException("bad frame")
        h.connection.closeFailure = IllegalStateException("close exploded")
        h.toRecording()
        h.emit(frame(1))

        assertEquals(
            RecordingState.Failed(RecordingError.ProtocolViolation("internal")),
            h.state,
        )
        assertFalse(h.audio.capturing)
    }

    @Test
    fun handlerException_beforeAnyConnection_isNullSafe() = runTest {
        val h = harness()
        h.client.connectFailure = IllegalStateException("connect exploded")
        h.begin()

        assertEquals(
            RecordingState.Failed(RecordingError.ProtocolViolation("internal")),
            h.state,
        )
        assertFalse(h.audio.capturing)
    }

    // ---- A16: the done timer starts after the upload backlog ----

    @Test
    fun stopTimeout_isExtendedByTheAudioStillQueuedBehindStop() = runTest {
        val h = harness()
        h.toRecording()
        h.connection.queued = 160_000L // 5 s of 16 kHz audio not yet written when `stop` is queued
        h.userStop()
        assertEquals(1, h.stopCount())

        h.advance(10_000L)
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertTrue(h.connection.closeCalls.isEmpty())

        h.advance(4_999L)
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)

        h.advance(1L)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertEquals(RecordingState.Failed(RecordingError.StopTimeout), h.state)
    }

    @Test
    fun stopBeforeReady_onASlowLink_stillCompletesAfterTheFlushUploads() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.emit(*Array(90) { frame(1) }) // 9 s spoken while connecting
        h.userStop()

        h.connection.queued = 288_000L // the whole flush is still queued behind `stop`
        h.ready()
        assertEquals(1, h.stopCount())

        // The server reads `stop` ~9 s later and needs a few more seconds to transcribe.
        h.advance(12_000L)
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        h.server(ServerMessage.Final(SESSION_ID, "allume la lumière"))
        h.server(ServerMessage.Done(SESSION_ID))
        assertEquals(RecordingState.Completed(SESSION_ID, "allume la lumière"), h.state)
    }

    @Test
    fun stopTimeout_uploadAllowanceIsCapped() = runTest {
        val h = harness()
        h.toRecording()
        h.connection.queued = 32_000_000L // 1000 s: a stalled socket
        h.userStop()

        h.advance(25_999L) // 10 s + the 16 s cap
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        h.advance(1L)
        assertEquals(RecordingState.Failed(RecordingError.StopTimeout), h.state)
    }

    // ---- A10: ReadyTimeout after a stop-before-ready ----

    @Test
    fun readyTimeout_afterStopBeforeReady_failsFromFinalizing() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.userStop()
        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)

        h.advance(12_000L)
        assertEquals(RecordingState.Failed(RecordingError.ReadyTimeout), h.state)
        assertEquals(listOf(startMessage(), ClientMessage.Cancel(SESSION_ID)), h.connection.sent)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun readyTimeout_queuedBehindReady_inFinalizing_isIgnored() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.userStop()

        advanceTimeBy(12_000L) // the ready timer is due but has not run yet
        h.listener.onMessage(ServerMessage.Ready(SESSION_ID, null))
        h.step() // channel: [Ready, ReadyTimeout, FinishStop]

        assertEquals(RecordingState.Finalizing(SESSION_ID, ""), h.state)
        assertEquals(1, h.stopCount())
        assertEquals(0, h.cancelCount())
        assertTrue(h.connection.closeCalls.isEmpty())
        assertFalse(h.connection.cancelled)
    }

    // ---- Captured format other than 16 kHz ----

    @Test
    fun capturedFormat48k_isAnnouncedAndDrivesByteAccounting() = runTest {
        val h = harness(PCM_48K)
        h.begin()
        h.open()
        assertEquals(
            listOf<Any>(ClientMessage.Start(SESSION_ID, DEVICE_ID, PCM_48K, LANGUAGE)),
            h.connection.sent,
        )

        h.ready(maxDurationMs = 150L) // 14 400 bytes at 48 kHz
        h.emit(frame(1, size = 9_600), frame(2, size = 9_600))
        assertEquals(listOf(9_600, 4_800), h.connection.audioFrames.map { it.size })
        assertEquals(1, h.stopCount())
    }

    @Test
    fun capturedFormat48k_backpressureLimitIsTwoSecondsAt48k() = runTest {
        val h = harness(PCM_48K)
        h.toRecording()

        h.connection.queued = 192_000L // 2 s at 48 kHz (would already trip at 16 kHz)
        h.emit(frame(1, size = 9_600))
        assertTrue(h.state is RecordingState.Recording)

        h.connection.queued = 192_002L
        h.emit(frame(2, size = 9_600))
        assertEquals(RecordingState.Failed(RecordingError.NetworkTooSlow), h.state)
    }

    // ---- §2.6 rows not covered above ----

    @Test
    fun fatalErrorDuringFinalizing_cancelsSocket_sendsNothingMore() = runTest {
        val h = harness()
        h.toRecording()
        h.server(ServerMessage.Partial(SESSION_ID, "allume"))
        h.userStop()
        val sentBefore = h.connection.sent.size
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())

        h.server(
            ServerMessage.Error(SESSION_ID, "transcription_failed", "engine down", fatal = true),
        )
        assertTrue(h.connection.cancelled)
        assertEquals(
            RecordingState.Failed(
                RecordingError.Server("transcription_failed", "engine down"),
                "allume",
            ),
            h.state,
        )

        h.advance(30_000L)
        assertEquals(sentBefore, h.connection.sent.size)
        assertTrue(h.connection.closeCalls.isEmpty())
    }

    @Test
    fun audioErrorDuringConnecting_cancelsAndFails() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.audio.emitError()
        h.step()

        assertEquals(RecordingState.Failed(RecordingError.MicrophoneUnavailable), h.state)
        assertEquals(listOf(startMessage(), ClientMessage.Cancel(SESSION_ID)), h.connection.sent)
        assertEquals(listOf(1000), h.connection.closeCalls)
        assertFalse(h.audio.capturing)
    }

    @Test
    fun connectionClosedDuringConnecting_isConnectionLostWithTheServerCode() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.listener.onClosed(1008, "policy")
        h.step()

        assertEquals(RecordingState.Failed(RecordingError.ConnectionLost(1008)), h.state)
        assertFalse(h.audio.capturing)

        h.advance(30_000L)
        assertEquals(listOf<Any>(startMessage()), h.connection.sent)
        assertTrue(h.connection.closeCalls.isEmpty())
    }

    // ---- §2.4: no audio after `stop` ----

    @Test
    fun audioFrameAfterStop_isDropped() = runTest {
        val h = harness()
        h.toRecording()
        h.emit(frame(1))
        h.userStop()
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())
        val framesBefore = h.connection.audioFrames.size

        // A capture thread that outlived the 1 s join delivers late frames.
        h.emit(frame(9), frame(9, size = 800))
        assertEquals(framesBefore, h.connection.audioFrames.size)
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())
    }

    @Test
    fun audioFrameAfterStop_onTheStopBeforeReadyPath_isDropped() = runTest {
        val h = harness()
        h.begin()
        h.open()
        h.emit(frame(1))
        h.userStop()
        h.ready()
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())
        val framesBefore = h.connection.audioFrames.size

        h.emit(frame(9))
        assertEquals(framesBefore, h.connection.audioFrames.size)
        assertEquals(ClientMessage.Stop(SESSION_ID), h.connection.sent.last())
    }

    // ---- shutdown() races with begin() ----

    @Test
    fun shutdownWhileConnectIsInFlight_cancelsTheNewSocket() = runTest {
        val h = harness()
        h.client.onConnectInvoked = { h.session.shutdown() }
        h.begin()

        assertEquals(1, h.client.connectCount)
        assertTrue(h.connection.cancelled)
        assertTrue(h.connection.sent.isEmpty())
        assertTrue(h.connection.closeCalls.isEmpty())
        assertFalse(h.audio.capturing)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
    }

    @Test
    fun shutdownWhileConnectingBeforeOpened_sendsNoCancel_closesGoingAway() = runTest {
        val h = harness()
        h.begin()
        h.session.shutdown()

        assertTrue(h.connection.sent.isEmpty())
        assertEquals(listOf(1001), h.connection.closeCalls)
        assertEquals(RecordingState.Failed(RecordingError.Interrupted), h.state)
    }

    // ---- BackpressurePolicy time base and decay rate ----

    @Test
    fun backpressure_allowanceDecaysAtExactlyHalfRealTime() {
        val policy = BackpressurePolicy(PCM_16K)
        policy.onFlush(160_000L, nowMs = 0L)
        // After 1 s: 16 000 bytes drained, limit 64 000 + allowance 144 000 = 208 000.
        assertFalse(policy.isTooSlow(208_000L, nowMs = 1_000L))
        assertTrue(policy.isTooSlow(208_002L, nowMs = 1_000L))
    }

    @Test
    fun networkTooSlow_flushAllowance_usesTheSessionClock() = runTest {
        advanceTimeBy(1_000_000L) // elapsedRealtime is never near 0 on a device
        val h = harness()
        h.begin()
        h.open()
        h.emit(*Array(50) { frame(1) })
        h.ready()

        h.connection.queued = 160_000L // the whole flush is still queued
        h.emit(frame(2))
        assertTrue(h.state is RecordingState.Recording)
    }

    // ---- A9: no Finalizing -> Recording -> Finalizing flicker ----

    @Test
    fun stopBeforeReady_neverPublishesRecording() = runTest {
        val h = harness()
        val published = mutableListOf<RecordingState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            h.session.state.collect { published += it }
        }

        h.begin()
        h.open()
        h.emit(frame(1))
        h.userStop()
        h.ready()
        assertEquals(1, h.stopCount())

        val firstFinalizing = published.indexOfFirst { it is RecordingState.Finalizing }
        assertTrue("Finalizing was never published: $published", firstFinalizing >= 0)
        assertTrue(
            "Recording published after Finalizing: $published",
            published.drop(firstFinalizing).none { it is RecordingState.Recording },
        )
    }
}
