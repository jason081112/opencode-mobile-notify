package io.github.jason081112.opencode.notify

import java.net.HttpURLConnection
import java.net.URL

/**
 * Small helper to ask the server whether a session is still running.
 * Uses /api/session/active which returns {"data":{"ses_x":{"type":"running"}}}.
 */
object ActivityProbe {

    fun runningSessions(baseUrl: String, password: String): Set<String> {
        val url = URL("${Prefs.normalizeUrl(baseUrl)}/api/session/active")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Authorization", OpenCodeApi.basicAuthHeader(password))
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        return try {
            if (conn.responseCode !in 200..299) emptySet()
            else {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val parsed = SessionListParser.parseActive(body)
                parsed
            }
        } catch (_: Exception) {
            emptySet()
        } finally {
            conn.disconnect()
        }
    }
}
