package com.aprouxdev.vocalhome.net

import org.json.JSONException
import org.json.JSONObject

/**
 * JSON codec for the text frames of protocol v1 (docs/websocket-protocol.md).
 *
 * Only `opt`/`has`-style accessors are used: `optString`/`optLong` return the literal "null" for a
 * JSON null on Android but the default in the reference org.json jar, and `getString` coerces
 * non-strings on Android but throws in the reference jar. The helpers below behave identically on
 * both, so the unit tests exercise what runs on the watch.
 */
internal object ProtocolCodec {

    fun encode(message: ClientMessage): String {
        val json = JSONObject()
        when (message) {
            is ClientMessage.Start -> {
                json.put("type", "start")
                json.put("protocolVersion", ProtocolV1.PROTOCOL_VERSION)
                json.put("sessionId", message.sessionId)
                json.put("deviceId", message.deviceId)
                json.put(
                    "format",
                    JSONObject()
                        .put("encoding", message.format.encoding)
                        .put("sampleRate", message.format.sampleRate)
                        .put("channels", message.format.channels),
                )
                if (message.language != null) json.put("language", message.language)
            }

            is ClientMessage.Stop -> {
                json.put("type", "stop")
                json.put("sessionId", message.sessionId)
            }

            is ClientMessage.Cancel -> {
                json.put("type", "cancel")
                json.put("sessionId", message.sessionId)
            }
        }
        return json.toString()
    }

    /**
     * A18 + A23: text frames longer than this (in UTF-16 units, JSON escapes included) are dropped
     * unparsed. Documented for the backend as a client limit (docs/websocket-protocol.md §2).
     *
     * `partial` is cumulative and `final` carries the whole transcript, so this bounds the longest
     * transcript the client can receive, and the server's `maxDurationMs` is unbounded. Speech is at
     * most ~20 chars/s, i.e. ~120 JSON chars/s even when the server `\uXXXX`-escapes every character
     * (Python's `json.dumps` default for non-ASCII): 1 000 000 chars is at least ~2.3 h of speech,
     * ~14 h without escaping. This is not the crash guard (the `StackOverflowError` catch below and
     * the transport adapter's `catch (Throwable)` are); it only bounds the parse cost and the text a
     * hostile frame can hand to the UI. OkHttp has already buffered the frame by then.
     */
    const val MAX_TEXT_FRAME_CHARS: Int = 1_000_000

    /** A18: `error.code` / `error.message` are shown in the UI and saved with its state: bounded. */
    const val MAX_ERROR_CODE_CHARS: Int = 64
    const val MAX_ERROR_MESSAGE_CHARS: Int = 200

    /**
     * Never throws. null for malformed JSON, a missing `type`, an unknown `type`, or a frame longer
     * than [MAX_TEXT_FRAME_CHARS].
     */
    fun decode(text: String): ServerMessage? {
        if (text.length > MAX_TEXT_FRAME_CHARS) return null
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return null
        } catch (e: StackOverflowError) {
            // Android's org.json recurses once per nesting level with no depth limit, so a deeply
            // nested frame overflows the OkHttp reader thread's stack. (The JVM jar used by the unit
            // tests converts that into a JSONException itself.)
            return null
        }
        val sessionId = json.str("sessionId")
        return when (json.str("type")) {
            "ready" -> ServerMessage.Ready(
                sessionId = sessionId,
                maxDurationMs = json.longOrNull("maxDurationMs")?.takeIf { it > 0 },
            )

            "partial" -> ServerMessage.Partial(sessionId, json.str("text") ?: "")

            "final" -> ServerMessage.Final(sessionId, json.str("text") ?: "")

            "error" -> {
                val code = (json.str("code") ?: ProtocolV1.ERROR_INTERNAL).take(MAX_ERROR_CODE_CHARS)
                ServerMessage.Error(
                    sessionId = sessionId,
                    code = code,
                    message = (json.str("message") ?: "").take(MAX_ERROR_MESSAGE_CHARS),
                    fatal = json.opt("fatal") as? Boolean ?: (code != ProtocolV1.ERROR_TOO_LONG),
                )
            }

            "done" -> ServerMessage.Done(sessionId)

            else -> null
        }
    }

    /** The string value of [key]; null when absent, JSON null, or not a string. */
    private fun JSONObject.str(key: String): String? = opt(key) as? String

    /** The numeric value of [key] truncated to a Long; null when absent, JSON null, or not a number. */
    private fun JSONObject.longOrNull(key: String): Long? = (opt(key) as? Number)?.toLong()
}
