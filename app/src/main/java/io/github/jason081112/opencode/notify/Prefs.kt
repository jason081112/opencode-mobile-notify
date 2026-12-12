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

    fun isConfigured(): Boolean = baseUrl.isNotBlank() && password.isNotBlank()

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:49374"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_PASSWORD = "password"
        private const val KEY_SESSION = "session_id"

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
