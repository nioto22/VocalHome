package com.aprouxdev.vocalhome.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * [TranscriptionClient] over an OkHttp WebSocket. Stateless apart from the shared [OkHttpClient]:
 * each [connect] creates one independent socket.
 *
 * Keep the package, class name, supertype and the no-argument constructibility
 * (`OkHttpTranscriptionClient()`), which Unit CORE depends on.
 */
class OkHttpTranscriptionClient(
    private val okHttpClient: OkHttpClient = sharedClient(),
    /** Pure JVM logging hook (no platform logger here): the service injects its own adapter. */
    private val log: (String) -> Unit = {},
) : TranscriptionClient {

    override fun connect(
        url: String,
        token: String,
        listener: TranscriptionListener,
    ): TranscriptionConnection {
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            return failSynchronously(listener, "invalid url", "rejected url: ${e.message}")
        }
        if (token.isNotBlank()) {
            try {
                builder.header("Authorization", "Bearer $token")
            } catch (e: IllegalArgumentException) {
                // The message would echo the offending header value, i.e. the secret.
                return failSynchronously(listener, "invalid token", "rejected token characters")
            }
        }
        val adapter = ListenerAdapter(listener, log)
        val webSocket = try {
            okHttpClient.newWebSocket(builder.build(), adapter)
        } catch (e: RuntimeException) {
            return failSynchronously(listener, failureMessage(e), "newWebSocket threw ${e.javaClass.simpleName}")
        }
        return OkHttpConnection(webSocket, adapter)
    }

    private fun failSynchronously(
        listener: TranscriptionListener,
        failureMessage: String,
        logMessage: String,
    ): TranscriptionConnection {
        log("connect: $logMessage")
        try {
            listener.onFailure(ConnectionFailure.Network(failureMessage))
        } catch (t: Throwable) {
            log("connect: listener.onFailure threw $t")
        }
        return InertConnection
    }

    companion object {
        private val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(ProtocolV1.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                // Bounds only the upgrade response: OkHttp clears the socket timeout once the
                // WebSocket is open, and a dead link is caught by the ping instead.
                .readTimeout(ProtocolV1.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(ProtocolV1.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
                // Raw PCM barely compresses; permessage-deflate would only burn watch CPU.
                .minWebSocketMessageToCompress(Long.MAX_VALUE)
                // retryOnConnectionFailure stays true: it also drives route fallback
                // (IPv6 -> IPv4, several A records) during the initial connect.
                .build()
        }

        /** Process-wide client, so every recording shares one connection pool and dispatcher. */
        fun sharedClient(): OkHttpClient = SHARED_CLIENT
    }
}

/** Runs the hard cancel of [TranscriptionConnection.close]. Daemon: it must never keep a JVM alive. */
private val graceExecutor: ScheduledThreadPoolExecutor by lazy {
    ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "vh-ws-close-grace").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
}

/** Returned when [OkHttpTranscriptionClient.connect] could not even create a socket. */
private object InertConnection : TranscriptionConnection {
    override fun send(message: ClientMessage): Boolean = false

    override fun sendAudio(frame: ByteArray): Boolean {
        requireValidAudioFrame(frame)
        return false
    }

    override fun queuedBytes(): Long = 0L

    override fun close(code: Int, reason: String?): Boolean = false

    override fun cancel() = Unit
}

/**
 * A18: transport messages can quote peer-controlled data (e.g. a bad `Upgrade` header value of up to
 * 256 KB) and end up in the UI and in its saved state, so they are bounded.
 */
internal const val MAX_FAILURE_MESSAGE_CHARS = 200

private fun failureMessage(t: Throwable): String =
    (t.message ?: t.javaClass.simpleName).take(MAX_FAILURE_MESSAGE_CHARS)

private fun requireValidAudioFrame(frame: ByteArray) {
    require(frame.isNotEmpty() && frame.size % 2 == 0) {
        "audio frame must have an even, non-zero size (got ${frame.size})"
    }
}

/**
 * RFC 6455 caps the close reason at 123 UTF-8 bytes and OkHttp throws above it. A UTF-16 char
 * encodes to at most 3 bytes (a surrogate pair to 4 for 2 chars), so 41 chars always fit.
 */
private const val MAX_CLOSE_REASON_CHARS = 41

private class OkHttpConnection(
    private val webSocket: WebSocket,
    private val adapter: ListenerAdapter,
) : TranscriptionConnection {

    override fun send(message: ClientMessage): Boolean {
        if (adapter.isCancelled) return false
        return webSocket.send(ProtocolCodec.encode(message))
    }

    override fun sendAudio(frame: ByteArray): Boolean {
        requireValidAudioFrame(frame)
        if (adapter.isCancelled) return false
        return webSocket.send(frame.toByteString())
    }

    override fun queuedBytes(): Long = webSocket.queueSize()

    override fun close(code: Int, reason: String?): Boolean {
        val accepted = try {
            webSocket.close(code, reason?.take(MAX_CLOSE_REASON_CHARS))
        } catch (e: IllegalArgumentException) {
            adapter.log("close($code) rejected: ${e.message}")
            false
        }
        adapter.armCloseGrace(webSocket)
        return accepted
    }

    override fun cancel() {
        adapter.markCancelled()
        webSocket.cancel()
    }
}

/**
 * Bridges OkHttp's [WebSocketListener] to [TranscriptionListener] and enforces its contract:
 * exactly one terminal callback, nothing after it, nothing at all once cancelled.
 *
 * Every delivery happens under [lock], and [markCancelled] takes the same lock, so once
 * [TranscriptionConnection.cancel] returns no callback can start. Listener callbacks are expected
 * to be non-blocking (CORE only posts to a channel), which keeps that lock uncontended.
 * OkHttp methods are never called while holding [lock].
 */
private class ListenerAdapter(
    private val listener: TranscriptionListener,
    val log: (String) -> Unit,
) : WebSocketListener() {

    private val lock = Any()
    private var terminated = false
    private var socketReleased = false
    private var graceTask: ScheduledFuture<*>? = null

    @Volatile
    var isCancelled = false
        private set

    fun markCancelled() {
        synchronized(lock) {
            isCancelled = true
            cancelGraceLocked()
        }
    }

    /**
     * Schedules the mandatory hard cancel after [ProtocolV1.CLOSE_GRACE_MS]. OkHttp's own fallback
     * is 60 s, and its outgoing queue is FIFO, so without this a close frame queued behind a large
     * audio backlog would keep the upload running long after the session ended. Disarmed as soon as
     * OkHttp reports the socket closed or failed.
     */
    fun armCloseGrace(webSocket: WebSocket) {
        synchronized(lock) {
            if (socketReleased || isCancelled || graceTask != null) return
            graceTask = graceExecutor.schedule(
                Runnable {
                    log("close grace of ${ProtocolV1.CLOSE_GRACE_MS} ms elapsed: cancelling socket")
                    webSocket.cancel()
                },
                ProtocolV1.CLOSE_GRACE_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        deliver("onOpen") { listener.onOpen() }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        // OkHttp's reader only catches Exception: an Error escaping here would kill the process.
        val message = try {
            ProtocolCodec.decode(text)
        } catch (t: Throwable) {
            log("text frame decoding threw $t")
            null
        }
        if (message == null) {
            log("ignored undecodable text frame (${text.length} chars)")
            return
        }
        deliver("onMessage") { listener.onMessage(message) }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        log("ignored inbound binary frame (${bytes.size} bytes)")
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        // OkHttp 4.12 does not answer a peer's close frame by itself: without this echo the socket
        // lingers until its internal 60 s cancel. 1000 is always a valid code to send, whereas the
        // received one may be a reserved value such as 1005.
        if (!isCancelled) {
            try {
                webSocket.close(ProtocolV1.CLOSE_NORMAL, null)
            } catch (e: IllegalArgumentException) {
                log("close echo rejected: ${e.message}")
            }
            armCloseGrace(webSocket)
        }
        deliverTerminal("onClosed($code)") { listener.onClosed(code, reason) }
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        releaseSocket()
        deliverTerminal("onClosed($code)") { listener.onClosed(code, reason) }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        releaseSocket()
        val failure = when {
            response == null -> ConnectionFailure.Network(failureMessage(t))
            response.code == 401 -> ConnectionFailure.Unauthorized
            // A 101 whose upgrade headers are wrong is not an HTTP status problem.
            response.code == 101 -> ConnectionFailure.Network(failureMessage(t))
            else -> ConnectionFailure.HttpStatus(response.code)
        }
        log("socket failure: ${failureMessage(t)} (${t.javaClass.simpleName}, HTTP ${response?.code})")
        deliverTerminal("onFailure($failure)") { listener.onFailure(failure) }
    }

    private fun releaseSocket() {
        synchronized(lock) {
            socketReleased = true
            cancelGraceLocked()
        }
    }

    private fun cancelGraceLocked() {
        graceTask?.cancel(false)
        graceTask = null
    }

    private fun deliver(what: String, block: () -> Unit) {
        synchronized(lock) {
            if (isCancelled || terminated) return
            invokeListener(what, block)
        }
    }

    private fun deliverTerminal(what: String, block: () -> Unit) {
        synchronized(lock) {
            if (isCancelled || terminated) return
            terminated = true
            invokeListener(what, block)
        }
    }

    /** An exception escaping a [WebSocketListener] would fail the socket, so it is contained here. */
    private fun invokeListener(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            log("listener $what threw $t")
        }
    }
}
