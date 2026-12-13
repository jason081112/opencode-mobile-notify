package io.github.jason081112.opencode.notify

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted settings: server base URL, password, and optional session filter.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("opencode_notify", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = sp.getString(KEY_BASE_URL, DEFAULT_BASE_URL)?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_BASE_URL, normalizeUrl(value)).apply()

    var password: String
        get() = sp.getString(KEY_PASSWORD, "") ?: ""
        set(value) = sp.edit().putString(KEY_PASSWORD, value).apply()

    /** Empty string means "listen to all sessions". */
    var sessionId: String
        get() = sp.getString(KEY_SESSION, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_SESSION, value.trim()).apply()

    /** Show new answers as chat bubbles (Android 11+ only; ignored elsewhere). */
    var bubble: Boolean
        get() = sp.getBoolean(KEY_BUBBLE, false)
        set(value) = sp.edit().putBoolean(KEY_BUBBLE, value).apply()

    /** True once the app has asked the system to exempt us from battery optimisation. */
    var batteryAsked: Boolean
        get() = sp.getBoolean(KEY_BATTERY_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_BATTERY_ASKED, value).apply()

    fun isConfigured(): Boolean = baseUrl.isNotBlank() && password.isNotBlank()

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:49374"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_PASSWORD = "password"
        private const val KEY_SESSION = "session_id"
        private const val KEY_BUBBLE = "bubble"
        private const val KEY_BATTERY_ASKED = "battery_asked"

        fun normalizeUrl(raw: String): String {
            var url = raw.trim()
            if (url.isEmpty()) return url
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "http://$url"
            }
            return url.trimEnd('/')
        }
    }
}
