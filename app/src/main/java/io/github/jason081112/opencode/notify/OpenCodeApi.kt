package io.github.jason081112.opencode.notify

import android.net.Uri
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Minimal OpenCode HTTP client: builds the web URL and talks to the SSE endpoint.
 * Only uses HttpURLConnection + a hand-rolled Basic auth header, so there are no
 * extra dependencies beyond androidx/material.
 */
object OpenCodeApi {

    fun basicAuthHeader(password: String): String {
        val raw = "opencode:$password"
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        return "Basic $encoded"
    }

    /** URL of the web conversation view for a session (or the root when null/blank). */
    fun sessionUrl(baseUrl: String, sessionId: String?): String {
        val base = Prefs.normalizeUrl(baseUrl)
        return if (sessionId.isNullOrBlank()) "$base/" else "$base/session/${Uri.encode(sessionId)}"
    }

    /**
     * Opens the /api/event SSE stream and calls [onEvent] with each `data:` payload.
     * Blocks until the stream ends or [onEvent] returns false.
     */
    fun streamEvents(
        baseUrl: String,
        password: String,
        onEvent: (String) -> Boolean,
    ) {
        val url = URL("${Prefs.normalizeUrl(baseUrl)}/api/event")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("Authorization", basicAuthHeader(password))
        conn.connectTimeout = 10_000
        conn.readTimeout = 0 // SSE is long-lived
        try {
            val code = conn.responseCode
            if (code !in 200..299) return
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var data = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) {
                                val payload = data.toString()
                                data = StringBuilder()
                                if (!onEvent(payload)) return
                            }
                        }
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.substring(5).trimStart())
                        }
                        // Comments like ": heartbeat" are ignored.
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetches the list of sessions as raw JSON, returning pairs of (id, title) parsed loosely.
     */
    fun fetchSessions(baseUrl: String, password: String): List<Pair<String, String>> {
        val url = URL("${Prefs.normalizeUrl(baseUrl)}/api/session")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Authorization", basicAuthHeader(password))
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        try {
            if (conn.responseCode !in 200..299) return emptyList()
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return SessionListParser.parse(body)
        } finally {
            conn.disconnect()
        }
    }
}
