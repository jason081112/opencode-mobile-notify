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
        if (sessionId.isNullOrBlank()) return "$base/"
        // The v2 web UI routes conversations as /server/<serverKey>/session/<id>, where
        // serverKey is the base36 FNV-1a hash of the server URL (see its encode module).
        return "$base/server/${ServerKey.of(base)}/session/${Uri.encode(sessionId)}"
    }

    /**
     * Opens the /api/event SSE stream and calls [onEvent] with each `data:` payload.
     * A read timeout is set instead of 0: if the server sends nothing (no events, no
     * heartbeat) for [READ_TIMEOUT_MS], readLine throws and the caller's reconnect loop
     * opens a fresh stream, so a half-dead socket cannot silently stall the listener.
     */
    fun streamEvents(
        baseUrl: String,
        password: String,
        readTimeoutMs: Long = 90_000L,
        onEvent: (String) -> Boolean,
    ) {
        val url = URL("${Prefs.normalizeUrl(baseUrl)}/api/event")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("Authorization", basicAuthHeader(password))
        conn.connectTimeout = 10_000
        conn.readTimeout = readTimeoutMs.toInt() // heartbeat/keep-alive watchdog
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
                        // Comments like ": heartbeat" reset the read timeout implicitly
                        // (any byte arrival counts) and are otherwise ignored.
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
        val body = fetchJson(baseUrl, password, "/api/session") ?: return emptyList()
        return SessionListParser.parse(body)
    }

    /**
     * Messages endpoint. `?order=desc` makes the array newest-first (index 0), which
     * the parsers rely on; appended with `&` if other params are added later.
     */
    private fun messagesPath(sessionId: String): String {
        val base = "/api/session/${Uri.encode(sessionId)}/message"
        return "$base?order=desc"
    }

    /**
     * Latest assistant answer text of one session, trimmed for a notification body.
     * Returns null when there is nothing usable (calls fail silently).
     */
    fun fetchLastAnswer(
        baseUrl: String,
        password: String,
        sessionId: String,
        maxChars: Int = 160,
    ): String? {
        val body = fetchJson(baseUrl, password, messagesPath(sessionId)) ?: return null
        val text = SessionListParser.parseLastAssistantText(body) ?: return null
        val flat = text.replace(Regex("\\s+"), " ").trim()
        if (flat.isEmpty()) return null
        return if (flat.length <= maxChars) flat else flat.take(maxChars).trimEnd() + "…"
    }

    /**
     * Full final answer of the newest turn plus its assistant message id: the first
     * assistant message that carries visible text. The id is used by the listen
     * service to deduplicate notifications.
     */
    fun fetchLatestAssistantMessage(
        baseUrl: String,
        password: String,
        sessionId: String,
    ): Pair<String, String>? {
        val body = fetchJson(baseUrl, password, messagesPath(sessionId)) ?: return null
        val msg = SessionListParser.parseLastAssistantMessage(body) ?: return null
        return msg.first to OpenCodeApi.normalize(msg.second)
    }

    /**
     * Full final answer of the newest turn: the last assistant message that carries
     * visible text (tool-only messages and folded tool output are skipped). No truncation
     * so the notification can expand to the complete reply.
     */
    fun fetchFinalAnswer(baseUrl: String, password: String, sessionId: String): String? {
        val body = fetchJson(baseUrl, password, messagesPath(sessionId)) ?: return null
        val text = SessionListParser.parseLastAssistantText(body) ?: return null
        val flat = normalize(text)
        return flat.ifEmpty { null }
    }

    /** Conversation title from /api/session/{id}, used as the notification title. */
    fun fetchSessionTitle(baseUrl: String, password: String, sessionId: String): String? {
        val body = fetchJson(baseUrl, password, "/api/session/$sessionId") ?: return null
        return SessionListParser.parseTitle(body)
    }

    /** Collapses whitespace and drops blank lines so notification text stays readable. */
    fun normalize(text: String): String =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()

    private fun fetchJson(baseUrl: String, password: String, path: String): String? {
        val url = URL("${Prefs.normalizeUrl(baseUrl)}$path")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Authorization", basicAuthHeader(password))
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
