package com.aprouxdev.vocalhome.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolCodecTest {

    private fun encoded(message: ClientMessage): JSONObject = JSONObject(ProtocolCodec.encode(message))

    // ---- Encoding ----

    @Test
    fun startCarriesEveryField() {
        val json = encoded(
            ClientMessage.Start(
                sessionId = "8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10",
                deviceId = "3c1d7e52-0000-4000-8000-000000000000",
                format = PcmFormat(sampleRate = 16_000),
                language = "fr-FR",
            ),
        )

        assertEquals("start", json.getString("type"))
        assertEquals(1, json.getInt("protocolVersion"))
        assertEquals("8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10", json.getString("sessionId"))
        assertEquals("3c1d7e52-0000-4000-8000-000000000000", json.getString("deviceId"))
        val format = json.getJSONObject("format")
        assertEquals("pcm_s16le", format.getString("encoding"))
        assertEquals(16_000, format.getInt("sampleRate"))
        assertEquals(1, format.getInt("channels"))
        assertEquals(3, format.length())
        assertEquals("fr-FR", json.getString("language"))
        assertEquals(6, json.length())
    }

    @Test
    fun startUsesTheCapturedSampleRate() {
        val json = encoded(ClientMessage.Start("s", "d", PcmFormat(sampleRate = 48_000), null))

        assertEquals(48_000, json.getJSONObject("format").getInt("sampleRate"))
    }

    @Test
    fun startLanguageIsPresentWhenSetAndAbsentWhenNull() {
        val withLanguage = encoded(ClientMessage.Start("s", "d", PcmFormat(16_000), "en-US"))
        val withoutLanguage = encoded(ClientMessage.Start("s", "d", PcmFormat(16_000), null))

        assertEquals("en-US", withLanguage.getString("language"))
        assertFalse(withoutLanguage.has("language"))
        assertEquals(5, withoutLanguage.length())
    }

    @Test
    fun stopShape() {
        val json = encoded(ClientMessage.Stop("sid-1"))

        assertEquals("stop", json.getString("type"))
        assertEquals("sid-1", json.getString("sessionId"))
        assertEquals(2, json.length())
    }

    @Test
    fun cancelShape() {
        val json = encoded(ClientMessage.Cancel("sid-2"))

        assertEquals("cancel", json.getString("type"))
        assertEquals("sid-2", json.getString("sessionId"))
        assertEquals(2, json.length())
    }

    // ---- Decoding: ready ----

    @Test
    fun readyWithMaxDuration() {
        assertEquals(
            ServerMessage.Ready("s1", 45_000L),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":45000}"""),
        )
    }

    @Test
    fun readyWithoutUsableMaxDurationGivesNull() {
        assertEquals(
            ServerMessage.Ready("s1", null),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1"}"""),
        )
        assertEquals(
            ServerMessage.Ready("s1", null),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":0}"""),
        )
        assertEquals(
            ServerMessage.Ready("s1", null),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":-1000}"""),
        )
        assertEquals(
            ServerMessage.Ready("s1", null),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":"60000"}"""),
        )
        assertEquals(
            ServerMessage.Ready("s1", null),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":null}"""),
        )
    }

    @Test
    fun readyWithLargeMaxDurationIsKeptVerbatim() {
        assertEquals(
            ServerMessage.Ready("s1", 3_600_000_000L),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":3600000000}"""),
        )
    }

    // ---- Decoding: partial / final / done ----

    @Test
    fun partialFinalAndDone() {
        assertEquals(
            ServerMessage.Partial("s1", "allume la lumière du"),
            ProtocolCodec.decode("""{"type":"partial","sessionId":"s1","text":"allume la lumière du"}"""),
        )
        assertEquals(
            ServerMessage.Final("s1", "allume la lumière du salon"),
            ProtocolCodec.decode("""{"type":"final","sessionId":"s1","text":"allume la lumière du salon"}"""),
        )
        assertEquals(
            ServerMessage.Done("s1"),
            ProtocolCodec.decode("""{"type":"done","sessionId":"s1"}"""),
        )
    }

    @Test
    fun missingTextBecomesEmpty() {
        assertEquals(
            ServerMessage.Final("s1", ""),
            ProtocolCodec.decode("""{"type":"final","sessionId":"s1"}"""),
        )
        assertEquals(
            ServerMessage.Partial("s1", ""),
            ProtocolCodec.decode("""{"type":"partial","sessionId":"s1"}"""),
        )
        assertEquals(
            ServerMessage.Final("s1", ""),
            ProtocolCodec.decode("""{"type":"final","sessionId":"s1","text":null}"""),
        )
    }

    @Test
    fun nonStringTextIsTreatedAsMissingInsteadOfThrowing() {
        assertEquals(
            ServerMessage.Partial("s1", ""),
            ProtocolCodec.decode("""{"type":"partial","sessionId":"s1","text":42}"""),
        )
    }

    // ---- Decoding: error ----

    @Test
    fun errorWithExplicitFatalTrue() {
        assertEquals(
            ServerMessage.Error("s1", "bad_format", "sampleRate 8000 not supported", fatal = true),
            ProtocolCodec.decode(
                """
                {"type":"error","sessionId":"s1","code":"bad_format",
                 "message":"sampleRate 8000 not supported","fatal":true}
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun errorWithExplicitFatalFalse() {
        assertEquals(
            ServerMessage.Error("s1", "bad_format", "m", fatal = false),
            ProtocolCodec.decode(
                """{"type":"error","sessionId":"s1","code":"bad_format","message":"m","fatal":false}""",
            ),
        )
    }

    @Test
    fun errorWithoutFatalDefaultsToNonFatalOnlyForTooLong() {
        assertEquals(
            ServerMessage.Error("s1", "too_long", "limit", fatal = false),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1","code":"too_long","message":"limit"}"""),
        )
        assertEquals(
            ServerMessage.Error("s1", "bad_format", "odd", fatal = true),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1","code":"bad_format","message":"odd"}"""),
        )
    }

    @Test
    fun errorWithNonBooleanFatalIsTreatedAsMissing() {
        assertEquals(
            ServerMessage.Error("s1", "too_long", "", fatal = false),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1","code":"too_long","fatal":"true"}"""),
        )
        assertEquals(
            ServerMessage.Error("s1", "internal", "", fatal = true),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1","code":"internal","fatal":0}"""),
        )
        assertEquals(
            ServerMessage.Error("s1", "timeout", "", fatal = true),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1","code":"timeout","fatal":null}"""),
        )
    }

    @Test
    fun errorWithoutCodeOrMessageUsesDefaults() {
        assertEquals(
            ServerMessage.Error("s1", "internal", "", fatal = true),
            ProtocolCodec.decode("""{"type":"error","sessionId":"s1"}"""),
        )
    }

    @Test
    fun errorWithoutSessionIdHasNullSessionId() {
        assertEquals(
            ServerMessage.Error(null, "timeout", "no start", fatal = true),
            ProtocolCodec.decode("""{"type":"error","code":"timeout","message":"no start","fatal":true}"""),
        )
    }

    @Test
    fun jsonNullSessionIdIsNullNotTheStringNull() {
        val decoded = ProtocolCodec.decode(
            """{"type":"error","sessionId":null,"code":"timeout","message":"no start","fatal":true}""",
        )

        assertEquals(ServerMessage.Error(null, "timeout", "no start", fatal = true), decoded)
        assertNull(decoded!!.sessionId)
    }

    // ---- Decoding: rejects ----

    @Test
    fun unknownOrMissingTypeAndMalformedInputGiveNull() {
        assertNull(ProtocolCodec.decode("""{"type":"hello","sessionId":"s1"}"""))
        assertNull(ProtocolCodec.decode("""{"sessionId":"s1","text":"x"}"""))
        assertNull(ProtocolCodec.decode("""{"type":null}"""))
        assertNull(ProtocolCodec.decode("""{"type":7}"""))
        assertNull(ProtocolCodec.decode("{"))
        assertNull(ProtocolCodec.decode("[]"))
        assertNull(ProtocolCodec.decode(""))
        assertNull(ProtocolCodec.decode("not json"))
    }

    @Test
    fun textFrameAboveTheSizeCapIsDroppedUnparsed() {
        fun finalOfLength(length: Int): String {
            val prefix = """{"type":"final","sessionId":"s1","text":""""
            val suffix = """"}"""
            return prefix + "a".repeat(length - prefix.length - suffix.length) + suffix
        }
        val atCap = finalOfLength(ProtocolCodec.MAX_TEXT_FRAME_CHARS)
        val aboveCap = finalOfLength(ProtocolCodec.MAX_TEXT_FRAME_CHARS + 1)

        assertEquals(ProtocolCodec.MAX_TEXT_FRAME_CHARS, atCap.length)
        assertTrue(ProtocolCodec.decode(atCap) is ServerMessage.Final)
        assertNull(ProtocolCodec.decode(aboveCap))
    }

    @Test
    fun longTranscriptsWithinTheDocumentedClientLimitStillDecode() {
        // A23: 20 chars/s of speech, every character \uXXXX-escaped (6 JSON chars each), for 2 h.
        fun escapedFinal(text: String): String = buildString {
            append("""{"type":"final","sessionId":"s1","text":"""")
            text.forEach { append("\\u").append(it.code.toString(16).padStart(4, '0')) }
            append(""""}""")
        }

        val oneHourOfFrench = "allume la lumière du salon ".repeat(3_600 * 20 / 27)
        val frenchFrame = """{"type":"final","sessionId":"s1","text":"""" +
            oneHourOfFrench.replace("è", "\\u00e8") + """"}"""
        val twoHoursOfEscapedSpeech = "привет мир ".repeat(2 * 3_600 * 20 / 11)
        val worstCaseFrame = escapedFinal(twoHoursOfEscapedSpeech)

        // Both are above the 64 000-char cap A18 used to apply.
        assertTrue(frenchFrame.length > 64_000)
        assertTrue(worstCaseFrame.length > 800_000)
        assertEquals(ServerMessage.Final("s1", oneHourOfFrench), ProtocolCodec.decode(frenchFrame))
        assertEquals(ServerMessage.Final("s1", twoHoursOfEscapedSpeech), ProtocolCodec.decode(worstCaseFrame))
    }

    @Test
    fun deeplyNestedFrameGivesNullInsteadOfThrowing() {
        val depth = 20_000
        val nested = """{"type":"done","sessionId":"s1","x":""" + "[".repeat(depth) + "]".repeat(depth) + "}"

        assertNull(ProtocolCodec.decode(nested))
    }

    @Test
    fun errorCodeAndMessageAreBounded() {
        val code = "c".repeat(1_000)
        val message = "m".repeat(10_000)
        val decoded = ProtocolCodec.decode(
            """{"type":"error","sessionId":"s1","code":"$code","message":"$message","fatal":true}""",
        ) as ServerMessage.Error

        assertEquals(code.take(ProtocolCodec.MAX_ERROR_CODE_CHARS), decoded.code)
        assertEquals(message.take(ProtocolCodec.MAX_ERROR_MESSAGE_CHARS), decoded.message)
        assertTrue(decoded.fatal)
    }

    @Test
    fun unknownFieldsAreIgnored() {
        assertEquals(
            ServerMessage.Done("s1"),
            ProtocolCodec.decode("""{"type":"done","sessionId":"s1","extra":{"nested":[1,2,3]},"flag":true}"""),
        )
        assertEquals(
            ServerMessage.Ready("s1", 60_000L),
            ProtocolCodec.decode("""{"type":"ready","sessionId":"s1","maxDurationMs":60000,"model":"large"}"""),
        )
    }
}
