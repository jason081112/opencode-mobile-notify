package io.github.jason081112.opencode.notify

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import io.github.jason081112.opencode.notify.databinding.ActivityWebBinding

/**
 * Shows the OpenCode web conversation UI in a WebView and supplies the HTTP Basic
 * credentials for every request, so the user lands straight in the chat.
 */
class WebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebBinding
    private lateinit var prefs: Prefs

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: prefs.sessionId

        with(binding.webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        CookieManager.getInstance().setAcceptCookie(true)

        // The desktop web UI assumes it was opened as a popup from a host page and reads
        // window.opener (host-apis "Cannot read properties of undefined (reading 'type')").
        // A plain WebView has no opener, so force every target=_blank link to load in this
        // WebView as a fresh window instead of handing it to a browser/child window.
        with(binding.webView.settings) {
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // The OpenCode web UI calls URL.canParse() (Chrome 126+). Old WebView
                // kernels on Android lack it and the whole page crashes on load, so
                // shim it before any bundle script runs.
                view.evaluateJavascript(POLYFILL_JS, null)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                handler.proceed("opencode", prefs.password)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: android.webkit.WebResourceRequest,
            ): Boolean {
                // Send external links to the system browser instead of loading them here.
                // Loading another origin in this WebView resets the SPA (no opener ->
                // host-apis "Cannot read properties of undefined (reading 'type')").
                val target = request.url
                if (request.isForMainFrame && !isSameOrigin(target)) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, target)) }
                        .onFailure { view.loadUrl(target.toString()) }
                    return true
                }
                return false
            }

            /** True when [target] points at the same host:port as [prefs.baseUrl]. */
            private fun isSameOrigin(target: Uri): Boolean {
                val base = Uri.parse(prefs.baseUrl)
                if (target.scheme !in listOf("http", "https")) return false
                if (target.host != base.host) return false
                val targetPort = if (target.port != -1) target.port else defaultPort(target.scheme)
                val basePort = if (base.port != -1) base.port else defaultPort(base.scheme)
                return targetPort == basePort
            }

            private fun defaultPort(scheme: String?) =
                if (scheme == "https") 443 else 80

            override fun onReceivedError(
                view: WebView,
                request: android.webkit.WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                // A missing server-key route (or an unreachable host) must not leave the user
                // staring at an error page; fall back to the UI root, which is always routable.
                val root = rootUrl()
                if (view.url != root && view.url != "about:blank") {
                    view.loadUrl(root)
                }
            }

            /** Root URL of [prefs.baseUrl] with an explicit port, normalised for comparisons. */
            private fun rootUrl(): String {
                val base = Uri.parse(prefs.baseUrl)
                val host = base.host ?: return "${prefs.baseUrl}/"
                val port = if (base.port != -1) base.port else defaultPort(base.scheme)
                return "${base.scheme}://$host:$port/"
            }
        }

        loadTarget(sessionId)
    }

    /** Re-attach the WebView after a configuration change so the chat is not reloaded. */
    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }

    override fun onPause() {
        binding.webView.onPause()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_SESSION_ID)?.let { loadTarget(it) }
    }

    private fun loadTarget(sessionId: String?) {
        val url = OpenCodeApi.sessionUrl(prefs.baseUrl, sessionId)
        binding.webView.loadUrl(url)
    }

    override fun onDestroy() {
        binding.webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"

        /**
         * URL.canParse polyfill: falls back to constructing a URL and catching, matching
         * the spec closely enough for the web UI's server-key normalisation checks.
         */
        val POLYFILL_JS = """
            if (typeof URL.canParse !== 'function') {
                URL.canParse = function (v, base) {
                    try { return !!new URL(v, base); } catch (e) { return false; }
                };
            }
        """.trimIndent()
    }
}
