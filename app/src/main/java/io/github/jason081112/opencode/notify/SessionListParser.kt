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
     * message, optionally keeping only its last [maxBlocks] text parts. Messages saved
     * as `{"data":[...]}` and as a bare array are both accepted.
     */
    fun parseLastAssistantText(body: String, maxBlocks: Int = 2): String? {
        val arr = try {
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
        } ?: return null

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
            if (texts.isEmpty()) return null
            return texts.takeLast(maxBlocks).joinToString(" ")
        }
        return null
    }
}
