package com.aprouxdev.vocalhome.settings

import android.content.Context
import android.content.SharedPreferences
import com.aprouxdev.vocalhome.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/** Backend settings editable on the watch. Defaults come from BuildConfig. */
data class BackendSettings(
    val url: String,
    val token: String,
    /** BCP-47 tag; blank means "omit `language`" so the server default applies. */
    val language: String,
) {
    fun normalized(): BackendSettings =
        BackendSettings(url.trim(), token.trim(), language.trim())

    /** Value for ClientMessage.Start.language. */
    val languageOrNull: String? get() = language.trim().ifBlank { null }

    companion object {
        fun defaults(): BackendSettings = BackendSettings(
            url = BuildConfig.DEFAULT_WS_URL,
            token = BuildConfig.DEFAULT_WS_TOKEN,
            language = "",
        )
    }
}

/** Why stored settings are unusable. The UI maps each case to a settings_error_* string. */
enum class SettingsProblem {
    EMPTY_URL,
    INVALID_URL,

    /** ws:// in a release build: the manifest blocks cleartext, so it could never connect. */
    CLEARTEXT_NOT_ALLOWED,

    /** Characters OkHttp would reject in an Authorization header value. */
    INVALID_TOKEN,
    INVALID_LANGUAGE,
}

/**
 * SharedPreferences-backed settings plus a persisted random deviceId. Process-wide singleton,
 * thread-safe. A running session keeps the snapshot it took at start; edits apply to the next one.
 *
 * [load], [save], [resetToDefaults] and [deviceId] all touch SharedPreferences, and the first
 * access in a process blocks until the prefs file has been read from disk, so UI callers should
 * invoke them off the main thread (`SettingsScreen` reads through `produceState`).
 * `RecordingService.startSession()` deliberately accepts that bounded one-time read on Main: the
 * file is tiny and the settings must be known before `startForeground`.
 */
class SettingsRepository private constructor(appContext: Context) {
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    /** Release builds require wss://; debug builds may use ws:// against a local backend. */
    val allowCleartext: Boolean get() = BuildConfig.DEBUG

    fun load(): BackendSettings {
        val defaults = BackendSettings.defaults()
        return BackendSettings(
            url = prefs.getString(KEY_URL, null) ?: defaults.url,
            token = prefs.getString(KEY_TOKEN, null) ?: defaults.token,
            language = prefs.getString(KEY_LANGUAGE, null) ?: defaults.language,
        )
    }

    /** Callers validate first with [validate]. */
    fun save(settings: BackendSettings) {
        val normalized = settings.normalized()
        synchronized(lock) {
            prefs.edit()
                .putString(KEY_URL, normalized.url)
                .putString(KEY_TOKEN, normalized.token)
                .putString(KEY_LANGUAGE, normalized.language)
                .apply()
        }
    }

    fun resetToDefaults() {
        synchronized(lock) {
            prefs.edit().remove(KEY_URL).remove(KEY_TOKEN).remove(KEY_LANGUAGE).apply()
        }
    }

    /** Stable random UUID generated on first access (never a hardware identifier). */
    fun deviceId(): String = synchronized(lock) {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }
        }
    }

    companion object {
        private const val PREFS_NAME = "vocalhome_settings"
        private const val KEY_URL = "backend_url"
        private const val KEY_TOKEN = "backend_token"
        private const val KEY_LANGUAGE = "backend_language"
        private const val KEY_DEVICE_ID = "device_id"

        private val LANGUAGE_TAG = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$")

        @Volatile
        private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }

        /**
         * PURE function (JVM-unit-testable): returns null when [settings] are usable.
         * Pass `repository.allowCleartext` (i.e. BuildConfig.DEBUG) for [allowCleartext].
         */
        fun validate(settings: BackendSettings, allowCleartext: Boolean): SettingsProblem? {
            val normalized = settings.normalized()
            val url = normalized.url
            if (url.isEmpty()) return SettingsProblem.EMPTY_URL
            // A21: parse exactly like the transport. OkHttp's Request.Builder.url(String) maps
            // ws:/wss: to http:/https: and then uses HttpUrl, which disagrees with java.net.URI on
            // ports (99999 accepted by URI) and hosts (underscore and IDN hosts rejected by URI).
            val secure = when {
                url.startsWith("wss:", ignoreCase = true) -> true
                url.startsWith("ws:", ignoreCase = true) -> false
                else -> return SettingsProblem.INVALID_URL
            }
            val httpUrl = if (secure) "https:${url.substring(4)}" else "http:${url.substring(3)}"
            if (httpUrl.toHttpUrlOrNull() == null) return SettingsProblem.INVALID_URL
            if (!secure && !allowCleartext) return SettingsProblem.CLEARTEXT_NOT_ALLOWED
            if (normalized.token.any { it.code < 0x20 || it.code > 0x7e }) {
                return SettingsProblem.INVALID_TOKEN
            }
            if (normalized.language.isNotEmpty() && !LANGUAGE_TAG.matches(normalized.language)) {
                return SettingsProblem.INVALID_LANGUAGE
            }
            return null
        }
    }
}
