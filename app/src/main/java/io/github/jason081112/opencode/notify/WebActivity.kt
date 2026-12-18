package io.github.jason081112.opencode.notify

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import io.github.jason081112.opencode.notify.databinding.ActivityWebBinding

/**
 * Shows the OpenCode web conversation UI in a WebView and supplies the HTTP Basic
 * credentials for every request, so the user lands straight in the chat.
 */
/** In-memory ring buffer of recent WebView console messages for debug export. */
object ConsoleLog {
    private const val MAX_LINES = 300
    private val lines = ArrayDeque<String>()

    fun append(line: String) {
        synchronized(lines) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line.take(500))
        }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}

class WebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebBinding
    private lateinit var prefs: Prefs

    /** Guards the onPageFinished seed fallback against a reload loop. */
    private var seedRetried = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)
        prefsUrl = prefs.baseUrl
        prefsPassword = prefs.password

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

        // Restore the WebChromeClient: without it, onJsAlert/onJsConfirm/onJsPrompt are
        // swallowed and onPermissionRequest is denied, so the "Use password" / connect
        // flow can fail silently ("clicked, nothing happens").
        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(
                view: WebView,
                url: String?,
                message: String?,
                result: JsResult,
            ): Boolean {
                showWebDialog(message) { result.confirm() }
                return true
            }

            override fun onJsConfirm(
                view: WebView,
                url: String?,
                message: String?,
                result: JsResult,
            ): Boolean {
                AlertDialog.Builder(this@WebActivity)
                    .setMessage(message.orEmpty())
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                result.cancel()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    // Grant only camera (QR pairing scan); deny everything else (mic, location...).
                    val wanted = request.resources.filter { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }
                    if (wanted.isEmpty()) {
                        request.deny()
                    } else {
                        request.grant(wanted.toTypedArray())
                    }
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                ConsoleLog.append(
                    "${consoleMessage.messageLevel()} ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} ${consoleMessage.message()}",
                )
                return super.onConsoleMessage(consoleMessage)
            }

            private fun showWebDialog(message: String?, onConfirm: () -> Unit) {
                AlertDialog.Builder(this@WebActivity)
                    .setMessage(message.orEmpty())
                    .setPositiveButton(android.R.string.ok) { _, _ -> onConfirm() }
                    .show()
            }
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // Seed the web UI's server store before its bundle reads localStorage, so
                // the user lands in the chat instead of "Connect to a server". Only on the
                // configured origin, never on foreign sites.
                if (isSameOrigin(Uri.parse(url))) {
                    val js = ServerStore.seedJs()
                    if (js.isNotEmpty()) view.evaluateJavascript(js, null)
                }
                // The OpenCode web UI calls URL.canParse() (Chrome 126+). Old WebView
                // kernels on Android lack it and the whole page crashes on load, so
                // shim it before any bundle script runs.
                view.evaluateJavascript(POLYFILL_JS, null)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                // evaluateJavascript in onPageStarted races the page's own scripts; if
                // the seed lost the race, set the store now and reload once. The
                // [seedRetried] flag makes it strictly one retry, never a reload loop.
                if (seedRetried || !isSameOrigin(Uri.parse(url))) return
                seedRetried = true
                view.evaluateJavascript(
                    "!!localStorage.getItem(${ServerStore.jsString(ServerStore.KEY)})",
                ) { present ->
                    if (present == "true") return@evaluateJavascript
                    val js = ServerStore.seedJs(force = true)
                    if (js.isNotEmpty()) {
                        view.evaluateJavascript(js, null)
                        view.reload()
                    }
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                // Only hand our credentials to the configured server; any other host's 401
                // must be cancelled instead of leaking the password.
                val base = Uri.parse(prefs.baseUrl)
                if (base.host != null && host.equals(base.host, ignoreCase = true)) {
                    handler.proceed("opencode", prefs.password)
                } else {
                    handler.cancel()
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: android.webkit.WebResourceRequest,
            ): Boolean {
                // Send external links to the system browser instead of loading them here.
                // Loading another origin in this WebView resets the SPA (no opener ->
                // host-apis "Cannot read properties of undefined (reading 'type')").
                val target = request.url
                if (request.isForMainFrame && !isSameOrigin(target) && !isLocalLoopback(target)) {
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

            /**
             * Loopback hosts: keep navigation in this WebView even when the port differs
             * from the configured server, so pairing links like
             * `http://127.0.0.1:4096/auth/connect/...` do not bounce out to the browser.
             */
            private fun isLocalLoopback(target: Uri): Boolean =
                target.scheme in listOf("http", "https") &&
                    target.host in listOf("127.0.0.1", "localhost", "10.0.2.2")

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
        // A new navigation may target a fresh session origin state; the one-shot
        // onPageFinished seed retry must start over, or the fallback never fires again.
        seedRetried = false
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
         * Builds and injects the OpenCode web UI's localStorage server store so the
         * WebView opens straight into the chat instead of "Connect to a server".
         *
         * Store schema (OpenCode 2.4.x): key `opencode.global.dat:server`,
         * `{ list: [{ type:'http', http:{ url, password? }, ... }], hidden:{}, ... }`.
         * The store URL must be normalised exactly like [Prefs.normalizeUrl], which is
         * the same normalisation [OpenCodeApi.sessionUrl] applies before deriving
         * [ServerKey] — otherwise the SPA's route key would not match the store entry.
         */
        object ServerStore {
            const val KEY = "opencode.global.dat:server"

            /** JSON-escapes a string via org.json so passwords with quotes survive. */
            fun jsString(value: String): String =
                JSONObject.quote(value)

            /** The seeded store URL; omit the password field when blank. */
            fun seedJson(baseUrl: String, password: String): String {
                val url = Prefs.normalizeUrl(baseUrl)
                val http = JSONObject().put("url", url)
                if (password.isNotEmpty()) http.put("password", password)
                val entry = JSONObject()
                    .put("type", "http")
                    .put("http", http)
                return JSONObject()
                    .put("list", JSONArray().put(entry))
                    .put("hidden", JSONObject())
                    .put("lastProjectID", JSONObject())
                    .put("usedProjectIDs", JSONObject())
                    .put("hostnames", JSONObject())
                    .put("projects", JSONObject())
                    .toString()
            }

            /**
             * JS that writes the store. Idempotent by default (skips when the key is
             * already set, so the user's own server edits are never clobbered on
             * re-navigation); [force] overwrites unconditionally (seed fallback).
             */
            fun seedJs(force: Boolean = false): String {
                val url = Prefs.normalizeUrl(prefsUrl)
                // An empty/blank configured URL must not seed an empty store into the
                // web UI; skip entirely.
                if (url.isEmpty()) return ""
                val json = jsString(seedJson(url, prefsPassword))
                val key = jsString(KEY)
                val guard = if (force) "" else "if (!localStorage.getItem($key)) "
                return "(function(){ $guard localStorage.setItem($key, $json); })();"
            }
        }

        /** Prefs values captured on the UI thread for ServerStore; set in onCreate. */
        private var prefsUrl: String = ""
        private var prefsPassword: String = ""

        /**
         * Polyfills for old WebView kernels (e.g. Chrome 114 on com.huawei.webview).
         * Each shim is guarded so modern kernels are untouched. NOTE: this is a Kotlin
         * raw string — no `$` may appear in the JS below (no template literals).
         */
        val POLYFILL_JS = """
            if (typeof URL.canParse !== 'function') {
                URL.canParse = function (v, base) {
                    try { return !!new URL(v, base); } catch (e) { return false; }
                };
            }
            if (typeof AbortSignal.any !== 'function') {
                AbortSignal.any = function (signals) {
                    var controller = new AbortController();
                    var list = Array.from(signals);
                    for (var i = 0; i < list.length; i++) {
                        var sig = list[i];
                        if (sig && sig.aborted) {
                            controller.abort(
                                sig.reason !== undefined
                                    ? sig.reason
                                    : new DOMException('Aborted', 'AbortError')
                            );
                            return controller.signal;
                        }
                    }
                    var handlers = [];
                    for (var j = 0; j < list.length; j++) {
                        (function (s) {
                            var onAbort = function () {
                                for (var k = 0; k < handlers.length; k++) {
                                    handlers[k].signal.removeEventListener(
                                        'abort', handlers[k].fn
                                    );
                                }
                                controller.abort(
                                    s.reason !== undefined
                                        ? s.reason
                                        : new DOMException('Aborted', 'AbortError')
                                );
                            };
                            if (s && typeof s.addEventListener === 'function') {
                                s.addEventListener('abort', onAbort, { once: true });
                                handlers.push({ signal: s, fn: onAbort });
                            }
                        })(list[j]);
                    }
                    return controller.signal;
                };
            }
            if (typeof Map.groupBy !== 'function') {
                Map.groupBy = function (items, fn) {
                    var result = new Map();
                    var index = 0;
                    for (var item of items) {
                        var key = fn(item, index++);
                        var bucket = result.get(key);
                        if (bucket === undefined) {
                            bucket = [];
                            result.set(key, bucket);
                        }
                        bucket.push(item);
                    }
                    return result;
                };
            }
            if (typeof Object.groupBy !== 'function') {
                Object.groupBy = function (items, fn) {
                    var result = Object.create(null);
                    var index = 0;
                    for (var item of items) {
                        var key = fn(item, index++);
                        var bucket = result[key];
                        if (bucket === undefined) {
                            bucket = [];
                            result[key] = bucket;
                        }
                        bucket.push(item);
                    }
                    return result;
                };
            }
            if (typeof Promise.withResolvers !== 'function') {
                Promise.withResolvers = function () {
                    var resolve, reject;
                    var promise = new Promise(function (res, rej) {
                        resolve = res;
                        reject = rej;
                    });
                    return { promise: promise, resolve: resolve, reject: reject };
                };
            }
        """.trimIndent()
    }
}
