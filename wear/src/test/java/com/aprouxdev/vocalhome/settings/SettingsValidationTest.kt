package com.aprouxdev.vocalhome.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsValidationTest {

    private fun settings(
        url: String = "wss://example.com/ws/audio",
        token: String = "",
        language: String = "",
    ) = BackendSettings(url = url, token = token, language = language)

    private fun validate(settings: BackendSettings, allowCleartext: Boolean = true): SettingsProblem? =
        SettingsRepository.validate(settings, allowCleartext)

    // ---- URL ----

    @Test
    fun cleartextUrl_isValidOnlyWhenCleartextIsAllowed() {
        val local = settings(url = "ws://10.0.2.2:8080/ws/audio")

        assertNull(validate(local, allowCleartext = true))
        assertEquals(SettingsProblem.CLEARTEXT_NOT_ALLOWED, validate(local, allowCleartext = false))
    }

    @Test
    fun secureUrl_isValidInBothModes() {
        val secure = settings(url = "wss://example.com/ws/audio")

        assertNull(validate(secure, allowCleartext = true))
        assertNull(validate(secure, allowCleartext = false))
    }

    @Test
    fun schemeIsCaseInsensitive() {
        assertNull(validate(settings(url = "WSS://example.com/ws/audio"), allowCleartext = false))
    }

    @Test
    fun emptyUrl_isEmptyUrl() {
        assertEquals(SettingsProblem.EMPTY_URL, validate(settings(url = "")))
        assertEquals(SettingsProblem.EMPTY_URL, validate(settings(url = "   ")))
    }

    @Test
    fun malformedOrUnsupportedUrls_areInvalidUrl() {
        val invalid = listOf("http://x/y", "https://example.com/ws/audio", "ws://", "foo", "ws:// bad")
        for (url in invalid) {
            assertEquals("url '$url'", SettingsProblem.INVALID_URL, validate(settings(url = url)))
            assertEquals(
                "url '$url' (release)",
                SettingsProblem.INVALID_URL,
                validate(settings(url = url), allowCleartext = false),
            )
        }
    }

    @Test
    fun portsTheTransportRejects_areInvalidUrl() {
        for (url in listOf(
            "ws://example.com:99999/ws/audio",
            "ws://example.com:65536/ws/audio",
            "wss://example.com:0/ws/audio",
        )) {
            assertEquals("url '$url'", SettingsProblem.INVALID_URL, validate(settings(url = url)))
        }
    }

    @Test
    fun hostsTheTransportAccepts_areValid() {
        assertNull(validate(settings(url = "ws://my_backend:8080/ws/audio")))
        assertNull(validate(settings(url = "wss://bücher.example/ws/audio"), allowCleartext = false))
        assertNull(validate(settings(url = "wss://example.com:65535/ws/audio"), allowCleartext = false))
    }

    /** validate() must accept exactly what OkHttpTranscriptionClient.connect() can open. */
    @Test
    fun validUrlIffOkHttpRequestBuilderAcceptsIt() {
        val urls = listOf(
            "ws://10.0.2.2:8080/ws/audio",
            "WSS://example.com/ws/audio",
            "ws://example.com:99999/ws/audio",
            "ws://example.com:0/ws/audio",
            "ws://my_backend:8080/ws/audio",
            "wss://bücher.example/ws/audio",
            "ws://",
            "ws:// bad",
            "wss://[::1]:8443/ws/audio",
            "wss://exa mple.com/ws/audio",
        )
        for (url in urls) {
            val okHttpAccepts = runCatching { okhttp3.Request.Builder().url(url) }.isSuccess
            val valid = validate(settings(url = url)) == null
            assertEquals("url '$url'", okHttpAccepts, valid)
        }
    }

    @Test
    fun surroundingWhitespace_isTrimmed() {
        assertNull(validate(settings(url = "  wss://example.com/ws/audio \n")))
        assertNull(validate(settings(url = "\tws://10.0.2.2:8080/ws/audio  ", token = "  abc  ")))
    }

    // ---- Token ----

    @Test
    fun tokenWithControlCharacter_isInvalidToken() {
        assertEquals(SettingsProblem.INVALID_TOKEN, validate(settings(token = "abc\ndef")))
    }

    @Test
    fun tokenWithNonAsciiCharacter_isInvalidToken() {
        assertEquals(SettingsProblem.INVALID_TOKEN, validate(settings(token = "sécret")))
    }

    @Test
    fun asciiToken_isValid() {
        assertNull(validate(settings(token = "eyJhbGciOi.JIUzI1NiJ9-abc_DEF~123+/=")))
        assertNull(validate(settings(token = "")))
    }

    // ---- Language ----

    @Test
    fun blankLanguage_isValid() {
        assertNull(validate(settings(language = "")))
        assertNull(validate(settings(language = "  ")))
    }

    @Test
    fun wellFormedLanguageTags_areValid() {
        assertNull(validate(settings(language = "fr-FR")))
        assertNull(validate(settings(language = "en")))
    }

    @Test
    fun malformedLanguageTags_areInvalidLanguage() {
        assertEquals(SettingsProblem.INVALID_LANGUAGE, validate(settings(language = "fr_FR")))
        assertEquals(SettingsProblem.INVALID_LANGUAGE, validate(settings(language = "f")))
    }

    // ---- Precedence ----

    @Test
    fun urlProblem_isReportedBeforeTokenAndLanguageProblems() {
        assertEquals(
            SettingsProblem.INVALID_URL,
            validate(settings(url = "foo", token = "a\nb", language = "f")),
        )
        assertEquals(
            SettingsProblem.CLEARTEXT_NOT_ALLOWED,
            validate(settings(url = "ws://host/ws/audio", token = "a\nb"), allowCleartext = false),
        )
        assertEquals(
            SettingsProblem.INVALID_TOKEN,
            validate(settings(token = "a\nb", language = "f")),
        )
    }
}
