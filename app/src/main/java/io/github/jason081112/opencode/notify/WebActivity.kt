package io.github.jason081112.opencode.notify

import android.annotation.SuppressLint
import android.content.Intent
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

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                handler.proceed("opencode", prefs.password)
            }
        }
        binding.webView.webChromeClient = WebChromeClient()
        binding.webView.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                handler.proceed("opencode", prefs.password)
            }

            override fun onReceivedError(
                view: WebView,
                request: android.webkit.WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                // A missing server-key route (or an unreachable host) must not leave the user
                // staring at an error page; fall back to the UI root, which is always routable.
                val fallback = "about:blank"
                if (view.url != fallback) {
                    view.stopLoading()
                    view.loadUrl("${prefs.baseUrl}/")
                }
            }
        }

        loadTarget(sessionId)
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
    }
}
