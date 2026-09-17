package com.aprouxdev.vocalhome.net

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OkHttpTranscriptionClientTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpTranscriptionClient()
    private val connections = mutableListOf<TranscriptionConnection>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        connections.forEach { it.cancel() }
        server.shutdown()
    }

    private fun wsUrl(server: MockWebServer = this.server): String =
        server.url("/ws/audio").toString().replaceFirst("http://", "ws://")

    private fun connect(listener: TranscriptionListener, token: String = ""): TranscriptionConnection =
        client.connect(wsUrl(), token, listener).also { connections += it }

    /** Enqueues an upgrade, connects, and waits until both ends report the socket open. */
    private fun openSession(
        listener: RecordingListener,
        serverListener: ServerListener = ServerListener(),
    ): Pair<TranscriptionConnection, WebSocket> {
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        val connection = connect(listener)
        assertEquals(Event.Opened, listener.next())
        return connection to serverListener.sockets.take5s()
    }

    // ---- 1. Authorization header ----

    @Test
    fun upgradeCarriesBearerToken() {
        server.enqueue(MockResponse().withWebSocketUpgrade(ServerListener()))
        val listener = RecordingListener()

        connect(listener, token = "secret")

        val request = server.takeRequest(TIMEOUT_S, TimeUnit.SECONDS)!!
        assertEquals("Bearer secret", request.getHeader("Authorization"))
        assertEquals("/ws/audio", request.path)
        assertEquals(Event.Opened, listener.next())
    }

    @Test
    fun blankTokenSendsNoAuthorizationHeader() {
        server.enqueue(MockResponse().withWebSocketUpgrade(ServerListener()))
        val listener = RecordingListener()

        connect(listener, token = "   ")

        val request = server.takeRequest(TIMEOUT_S, TimeUnit.SECONDS)!!
        assertNull(request.getHeader("Authorization"))
        assertEquals(Event.Opened, listener.next())
    }

    // ---- 2. HTTP status on the upgrade ----

    @Test
    fun http401IsReportedAsUnauthorizedOnce() {
        server.enqueue(MockResponse().setResponseCode(401))
        val listener = RecordingListener()

        connect(listener, token = "wrong")

        assertEquals(Event.Failed(ConnectionFailure.Unauthorized), listener.next())
        listener.assertSilent()
    }

    @Test
    fun http500IsReportedAsHttpStatus() {
        server.enqueue(MockResponse().setResponseCode(500))
        val listener = RecordingListener()

        connect(listener)

        assertEquals(Event.Failed(ConnectionFailure.HttpStatus(500)), listener.next())
        listener.assertSilent()
    }

    @Test
    fun upgradeFailureMessageQuotingPeerDataIsBounded() {
        // OkHttp's ProtocolException quotes the whole bad Upgrade header value.
        server.enqueue(
            MockResponse()
                .setResponseCode(101)
                .setHeader("Connection", "Upgrade")
                .setHeader("Upgrade", "x".repeat(10_000)),
        )
        val listener = RecordingListener()

        connect(listener)

        val event = listener.next()
        assertTrue("expected a Network failure, got $event", event.isNetworkFailure())
        val message = ((event as Event.Failed).failure as ConnectionFailure.Network).message
        assertTrue("unbounded message (${message.length} chars)", message.length <= MAX_FAILURE_MESSAGE_CHARS)
        assertTrue(message.isNotEmpty())
        listener.assertSilent()
    }

    // ---- 3. Nominal exchange ----

    @Test
    fun nominalExchangeAndServerCloseIsEchoed() {
        val listener = RecordingListener()
        val serverListener = ServerListener()
        val (connection, serverSocket) = openSession(listener, serverListener)

        val start = ClientMessage.Start("s1", "device-1", PcmFormat(16_000), "fr-FR")
        assertTrue(connection.send(start))
        val startJson = JSONObject(serverListener.texts.take5s())
        assertEquals("start", startJson.getString("type"))
        assertEquals(1, startJson.getInt("protocolVersion"))
        assertEquals("s1", startJson.getString("sessionId"))
        assertEquals("device-1", startJson.getString("deviceId"))
        assertEquals(16_000, startJson.getJSONObject("format").getInt("sampleRate"))
        assertEquals("fr-FR", startJson.getString("language"))

        assertTrue(serverSocket.send("""{"type":"ready","sessionId":"s1","maxDurationMs":60000}"""))
        assertEquals(Event.Message(ServerMessage.Ready("s1", 60_000L)), listener.next())

        val frame = ByteArray(3200) { (it * 7).toByte() }
        assertTrue(connection.sendAudio(frame))
        assertArrayEquals(frame, serverListener.binaries.take5s().toByteArray())

        assertTrue(serverSocket.close(1000, "bye"))
        assertEquals(Event.Closed(1000, "bye"), listener.next())
        // The server only learns of the close frame the client sent back from onClosing.
        assertEquals(1000, serverListener.closeCodes.take5s())
        listener.assertSilent()
    }

    // ---- 4. Audio frame guard ----

    @Test
    fun sendAudioRejectsOddAndEmptyFrames() {
        val listener = RecordingListener()
        val (connection, _) = openSession(listener)

        assertThrows(IllegalArgumentException::class.java) { connection.sendAudio(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { connection.sendAudio(ByteArray(0)) }
        assertTrue(connection.sendAudio(ByteArray(2)))
    }

    // ---- 5. Transport failures ----

    @Test
    fun abruptServerDisconnectIsReportedOnceAsNetwork() {
        val listener = RecordingListener()
        val serverListener = ServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        connect(listener)
        assertEquals(Event.Opened, listener.next())
        serverListener.sockets.take5s()

        // Closes every accepted socket without a close frame.
        server.shutdown()

        val event = listener.next()
        assertTrue("expected a Network failure, got $event", event.isNetworkFailure())
        listener.assertSilent()
    }

    @Test
    fun shutDownServerIsReportedAsNetwork() {
        val deadServer = MockWebServer()
        deadServer.start()
        val url = wsUrl(deadServer)
        deadServer.shutdown()
        val listener = RecordingListener()

        client.connect(url, "secret", listener).also { connections += it }

        val event = listener.next()
        assertTrue("expected a Network failure, got $event", event.isNetworkFailure())
        listener.assertSilent()
    }

    // ---- 6. Cancel ----

    @Test
    fun noCallbackAfterCancelOnOpenSocket() {
        val listener = RecordingListener()
        val (connection, serverSocket) = openSession(listener)

        connection.cancel()
        serverSocket.send("""{"type":"done","sessionId":"s1"}""")

        listener.assertSilent()
        assertFalse(connection.send(ClientMessage.Stop("s1")))
        assertFalse(connection.sendAudio(ByteArray(2)))
        connection.close(1000, "after cancel")
        connection.cancel()
        listener.assertSilent()
    }

    @Test
    fun noCallbackAfterCancelWhileUpgradeIsPending() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val listener = RecordingListener()
        val connection = connect(listener)
        server.takeRequest(TIMEOUT_S, TimeUnit.SECONDS)!!

        connection.cancel()

        listener.assertSilent()
        connection.close(1000, null)
        listener.assertSilent()
    }

    // ---- 7. Unusable URL ----

    @Test
    fun invalidUrlFailsSynchronouslyWithoutThrowing() {
        val listener = RecordingListener()

        val connection = client.connect("not a url", "secret", listener)

        assertEquals(Event.Failed(ConnectionFailure.Network("invalid url")), listener.poll(0))
        assertFalse(connection.send(ClientMessage.Start("s1", "d", PcmFormat(16_000), null)))
        assertFalse(connection.sendAudio(ByteArray(2)))
        assertEquals(0L, connection.queuedBytes())
        assertFalse(connection.close(1000, null))
        connection.cancel()
        listener.assertSilent()
    }

    @Test
    fun tokenWithIllegalHeaderCharactersFailsWithoutThrowing() {
        val listener = RecordingListener()

        client.connect(wsUrl(), "bad\ntoken", listener)

        assertEquals(Event.Failed(ConnectionFailure.Network("invalid token")), listener.poll(0))
        assertEquals(0, server.requestCount)
    }

    // ---- 8. Frames that produce no callback ----

    @Test
    fun inboundBinaryAndUndecodableTextAreIgnored() {
        val listener = RecordingListener()
        val (_, serverSocket) = openSession(listener)

        assertTrue(serverSocket.send(byteArrayOf(1, 2, 3, 4).toByteString()))
        assertTrue(serverSocket.send("{"))
        assertTrue(serverSocket.send("""{"type":"unknown","sessionId":"s1"}"""))
        assertTrue(serverSocket.send("""{"type":"done","sessionId":"s1"}"""))

        // Callbacks are in wire order, so the sentinel arriving first proves the others were dropped.
        assertEquals(Event.Message(ServerMessage.Done("s1")), listener.next())
        listener.assertSilent()
    }

    // ---- 9. Shared client configuration ----

    @Test
    fun sharedClientConfiguration() {
        val shared = OkHttpTranscriptionClient.sharedClient()

        assertSame(shared, OkHttpTranscriptionClient.sharedClient())
        assertEquals(15_000, shared.pingIntervalMillis)
        assertEquals(Long.MAX_VALUE, shared.minWebSocketMessageToCompress)
        assertEquals(10_000, shared.connectTimeoutMillis)
        assertTrue(shared.retryOnConnectionFailure)
    }

    // ---- close() ----

    @Test
    fun clientCloseCompletesHandshakeWithOneClosedCallback() {
        val listener = RecordingListener()
        val serverListener = ServerListener()
        val (connection, _) = openSession(listener, serverListener)

        assertTrue(connection.close(1000, "done"))

        assertEquals(1000, serverListener.closeCodes.take5s())
        assertEquals(Event.Closed(1000, ""), listener.next())
        assertFalse(connection.send(ClientMessage.Stop("s1")))
        listener.assertSilent()
    }

    @Test
    fun closeHardCancelsWhenPeerNeverAnswers() {
        val listener = RecordingListener()
        val serverListener = ServerListener(echoClose = false)
        val (connection, serverSocket) = openSession(listener, serverListener)

        val startedAt = System.nanoTime()
        assertTrue(connection.close(1000, "network too slow"))
        assertEquals(1000, serverListener.closeCodes.take5s())

        val event = listener.next()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("expected a Network failure, got $event", event.isNetworkFailure())
        assertTrue("hard cancel fired after only $elapsedMs ms", elapsedMs >= ProtocolV1.CLOSE_GRACE_MS)
        listener.assertSilent()
        // Lets MockWebServer's connection handler finish so shutdown() does not wait on it.
        serverSocket.close(1000, null)
    }

    @Test
    fun closeNeverThrowsOnBadArguments() {
        val listener = RecordingListener()
        val serverListener = ServerListener()
        val (connection, _) = openSession(listener, serverListener)

        assertFalse(connection.close(999, null))
        assertTrue(connection.close(1001, "é".repeat(200)))

        assertEquals(1001, serverListener.closeCodes.take5s())
        // ServerListener answers every close with 1000.
        assertEquals(Event.Closed(1000, ""), listener.next())
    }

    // ---- Listener isolation ----

    @Test
    fun throwingListenerDoesNotFailTheSocket() {
        val events = RecordingListener()
        val listener = object : TranscriptionListener by events {
            override fun onOpen() {
                events.onOpen()
                throw IllegalStateException("boom")
            }
        }
        val serverListener = ServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        connect(listener)
        assertEquals(Event.Opened, events.next())
        val serverSocket = serverListener.sockets.take5s()

        assertTrue(serverSocket.send("""{"type":"partial","sessionId":"s1","text":"still alive"}"""))

        assertEquals(Event.Message(ServerMessage.Partial("s1", "still alive")), events.next())
    }

    // ---- Helpers ----

    private sealed interface Event {
        data object Opened : Event

        data class Message(val message: ServerMessage) : Event

        data class Closed(val code: Int, val reason: String) : Event

        data class Failed(val failure: ConnectionFailure) : Event
    }

    private fun Event.isNetworkFailure(): Boolean =
        this is Event.Failed && failure is ConnectionFailure.Network

    private class RecordingListener : TranscriptionListener {
        private val events = LinkedBlockingQueue<Event>()

        override fun onOpen() {
            events.add(Event.Opened)
        }

        override fun onMessage(message: ServerMessage) {
            events.add(Event.Message(message))
        }

        override fun onClosed(code: Int, reason: String) {
            events.add(Event.Closed(code, reason))
        }

        override fun onFailure(failure: ConnectionFailure) {
            events.add(Event.Failed(failure))
        }

        fun poll(timeoutMs: Long): Event? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun next(): Event = events.poll(TIMEOUT_S, TimeUnit.SECONDS)
            ?: throw AssertionError("no callback within $TIMEOUT_S s")

        fun assertSilent() {
            val event = events.poll(QUIET_MS, TimeUnit.MILLISECONDS)
            assertNull("unexpected callback $event", event)
        }
    }

    private class ServerListener(private val echoClose: Boolean = true) : WebSocketListener() {
        val sockets = LinkedBlockingQueue<WebSocket>()
        val texts = LinkedBlockingQueue<String>()
        val binaries = LinkedBlockingQueue<ByteString>()
        val closeCodes = LinkedBlockingQueue<Int>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets.add(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            texts.add(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            binaries.add(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closeCodes.add(code)
            if (echoClose) webSocket.close(1000, null)
        }
    }

    private companion object {
        const val TIMEOUT_S = 5L
        const val QUIET_MS = 300L

        fun <T : Any> BlockingQueue<T>.take5s(): T =
            poll(TIMEOUT_S, TimeUnit.SECONDS) ?: throw AssertionError("server saw nothing within $TIMEOUT_S s")
    }
}
