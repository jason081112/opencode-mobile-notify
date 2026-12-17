package io.github.jason081112.opencode.notify

import android.util.Base64

/**
 * Mirrors the OpenCode v2 web UI's server-key derivation so the app can build deep links
 * that its router accepts: `/server/<key>/session/<id>`.
 *
 * The UI encodes the server URL (its exact stored form) as base64url over the UTF-8
 * bytes, without padding. Keep this in sync if OpenCode ever changes it.
 */
object ServerKey {

    fun of(url: String): String =
        Base64.encodeToString(
            url.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
}
