package io.github.jason081112.opencode.notify

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses /api/session responses. Handles both `{"data":[...]}` and a bare array.
 */
object SessionListParser {

    fun parse(body: String): List<Pair<String, String>> {
        val items = mutableListOf<Pair<String, String>>()
        try {
            val root = JSONObject(body)
            val arr = when (val d = root.opt("data")) {
                is JSONArray -> d
                is JSONObject -> d.optJSONArray("items") ?: JSONArray()
                else -> JSONArray()
            }
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isBlank()) continue
                val title = obj.optString("title")
                    .ifBlank { obj.optString("name") }
                    .ifBlank { id }
                items.add(id to title)
            }
        } catch (_: Exception) {
            // Fall back to a direct array parse.
            try {
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isNotBlank()) items.add(id to obj.optString("title").ifBlank { id })
                }
            } catch (_: Exception) {
                // ignore
            }
        }
        return items
    }

    /** Parses /api/session/active into the set of session ids that are currently running. */
    fun parseActive(body: String): Set<String> {
        val ids = mutableSetOf<String>()
        try {
            val obj = JSONObject(body).optJSONObject("data") ?: return ids
            val it = obj.keys()
            while (it.hasNext()) {
                val id = it.next()
                ids.add(id)
            }
        } catch (_: Exception) {
        }
        return ids
    }

    /**
     * Parses /api/session/{id}/message and returns the text of the newest assistant
     * message that has visible text. Tool-only messages are skipped, and tool output
     * blocks (state.content) are never included, so the result is the final reply text
     * that the web UI shows after the collapsed tool section.
     */
    fun parseLastAssistantText(body: String): String? {
        val arr = messagesOf(body) ?: return null
        for (i in arr.length() - 1 downTo 0) {
            val msg = arr.optJSONObject(i) ?: continue
            if (msg.optString("type") != "assistant") continue
            val content = msg.optJSONArray("content") ?: continue
            val texts = mutableListOf<String>()
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                if (part.optString("type") != "text") continue
                val t = part.optString("text").trim()
                if (t.isNotEmpty()) texts.add(t)
            }
            if (texts.isNotEmpty()) return texts.joinToString("\n\n")
        }
        return null
    }

    /** Parses the title out of /api/session/{id} (`{"data":{"title":...}}`). */
    fun parseTitle(body: String): String? {
        return try {
            val root = JSONObject(body)
            val data = root.optJSONObject("data") ?: root
            data.optString("title").ifBlank { null } ?: data.optString("name").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun messagesOf(body: String): JSONArray? {
        return try {
            val root = JSONObject(body)
            when (val d = root.opt("data")) {
                is JSONArray -> d
                is JSONObject -> d.optJSONArray("items")
                else -> null
            }
        } catch (_: Exception) {
            try {
                JSONArray(body)
            } catch (_: Exception) {
                null
            }
        }
    }
}
