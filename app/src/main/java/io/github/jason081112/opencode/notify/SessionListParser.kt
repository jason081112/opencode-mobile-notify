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
}
