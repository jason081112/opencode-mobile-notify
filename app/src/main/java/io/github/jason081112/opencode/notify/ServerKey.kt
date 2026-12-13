package io.github.jason081112.opencode.notify

/**
 * Mirrors the OpenCode v2 web UI's server-key derivation so the app can build deep links
 * that its router accepts: `/server/<key>/session/<id>`.
 *
 * The UI hashes the server URL with 32-bit FNV-1a over UTF-16 code units, then prints the
 * unsigned 32-bit result in base 36. Keep this in sync if OpenCode ever changes it.
 */
object ServerKey {

    fun of(url: String): String {
        var hash = 2166136261u.toInt() // 0x811C9DC5, stored as Int to match 32-bit wraparound
        for (ch in url) {
            hash = hash xor ch.code
            hash *= 16777619
        }
        return java.lang.Integer.toUnsignedString(hash, 36)
    }
}
