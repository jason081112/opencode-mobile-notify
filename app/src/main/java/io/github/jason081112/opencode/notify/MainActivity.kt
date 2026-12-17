package io.github.jason081112.opencode.notify

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.webkit.WebView
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.jason081112.opencode.notify.databinding.ActivityMainBinding
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private var listening = false

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        binding.inputUrl.setText(prefs.baseUrl)
        binding.inputPassword.setText(prefs.password)
        binding.inputSession.setText(prefs.sessionId)

        binding.btnSave.setOnClickListener { saveSettings() }
        binding.btnToggle.setOnClickListener { toggleListening() }
        binding.btnOpenWeb.setOnClickListener { openWeb() }
        binding.btnLoadSessions.setOnClickListener { loadSessions() }
        binding.switchBubble.isChecked = prefs.bubble
        binding.switchBubble.setOnCheckedChangeListener { _, checked -> prefs.bubble = checked }
        binding.btnAllowInterruptions.setOnClickListener { openNotificationSettings() }
        binding.btnBattery.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.btnChannelSettings.setOnClickListener { openChannelSettings() }
        binding.btnDebugExport.setOnClickListener { exportDebugInfo() }

        maybeRequestNotifications()
        requestBatteryExemptionOnce()
        showLastCrash()
    }

    /**
     * Collects diagnostic info (app version, config without secrets, device, WebView
     * version, crash log tail, WebView console log) and copies it to the clipboard.
     */
    private fun exportDebugInfo() {
        val b = StringBuilder()
        // App version from PackageManager (works without buildConfig).
        runCatching {
            val pi = packageManager.getPackageInfo(packageName, 0)
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION") pi.versionCode.toLong()
            }
            b.appendLine("app: ${pi.versionName ?: "?"} (${vc})")
        }
        // Prefs — never include the password; scrub userinfo from URLs.
        b.appendLine("baseUrl: ${scrubUserInfo(prefs.baseUrl)}")
        b.appendLine("sessionId: ${prefs.sessionId}")
        b.appendLine("bubble: ${prefs.bubble}")
        b.appendLine("batteryAsked: ${prefs.batteryAsked}")
        b.appendLine("configured: ${prefs.isConfigured()}")
        // Device.
        b.appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        // WebView version (API 26+; getCurrentWebViewPackage is API 26).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                WebView.getCurrentWebViewPackage()?.let {
                    b.appendLine("webview: ${it.packageName} ${it.versionName}")
                }
            }
        }
        // Crash log tail (scrubbed).
        runCatching {
            val f = java.io.File(filesDir, "crash.log")
            if (f.exists()) {
                val tail = f.readText().takeLast(2000)
                b.appendLine("crash.log tail:").appendLine(scrubSecrets(tail))
            }
        }
        // WebView console ring buffer from WebActivity sessions.
        val console = WebActivity.ServerStore.ConsoleLog.dump()
        if (console.isNotBlank()) {
            b.appendLine("webview console:").appendLine(scrubSecrets(console))
        }
        val text = b.toString().trimEnd()
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("opencode-debug", text))
            toast("调试信息已复制到剪贴板")
        } else {
            toast("无法访问剪贴板")
        }
    }

    /** Removes `user:pass@` userinfo from URLs in a string. */
    private fun scrubUserInfo(s: String): String =
        s.replace(Regex("(https?://)([^/@\\s:]+):([^/@\\s]+)@"), "$1$2:***@")

    /** Scrubs the configured password from free-form text. */
    private fun scrubSecrets(s: String): String {
        val pw = prefs.password
        return if (pw.isNotBlank()) s.replace(pw, "***") else s
    }

    /** Surfaces the last caught crash line from the listen service, if any. */    private fun showLastCrash() {
        val f = java.io.File(filesDir, "crash.log")
        if (!f.exists()) return
        val last = f.readLines().lastOrNull()?.take(400) ?: return
        binding.txtSessions.visibility = android.view.View.VISIBLE
        binding.txtSessions.text = "上次异常：$last"
    }

    private fun saveSettings() {
        prefs.baseUrl = binding.inputUrl.text?.toString().orEmpty()
        prefs.password = binding.inputPassword.text?.toString().orEmpty()
        prefs.sessionId = binding.inputSession.text?.toString().orEmpty()
        binding.inputUrl.setText(prefs.baseUrl)
        toast(getString(R.string.save) + " ✓")
    }

    private fun toggleListening() {
        if (listening) {
            ListenService.stop(this)
            listening = false
        } else {
            saveSettings()
            if (!prefs.isConfigured()) {
                toast("请先填写服务地址与密码")
                return
            }
            ListenService.start(this)
            listening = true
        }
        updateToggleLabel()
    }

    private fun updateToggleLabel() {
        binding.btnToggle.setText(if (listening) R.string.stop_listening else R.string.start_listening)
    }

    private fun openWeb() {
        saveSettings()
        val intent = Intent(this, WebActivity::class.java).apply {
            putExtra(WebActivity.EXTRA_SESSION_ID, prefs.sessionId)
        }
        startActivity(intent)
    }

    private fun loadSessions() {
        saveSettings()
        val p = prefs
        binding.txtSessions.visibility = android.view.View.VISIBLE
        binding.txtSessions.text = "加载中…"
        thread {
            val sessions = try {
                OpenCodeApi.fetchSessions(p.baseUrl, p.password)
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (sessions.isEmpty()) {
                    binding.txtSessions.text = "没有拿到会话（检查地址/密码/网络）"
                } else {
                    binding.txtSessions.text = sessions.joinToString("\n") { (id, title) ->
                        "• $title\n  $id"
                    }
                }
            }
        }
    }

    private fun maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Opens the system notification settings for this app (banners / lock screen / DND). */
    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        startActivitySafely(intent, "无法打开通知设置")
    }

    /** Jumps straight to the "回答完成通知" channel so the user can switch on bubbles. */
    private fun openChannelSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, "answers")
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        startActivitySafely(intent, "无法打开通知类别设置")
    }

    /** Asks the system to stop battery-optimising us so the SSE socket survives in the background. */
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            toast("系统不需要此设置")
            return
        }
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            toast("已是「不受电池限制」状态 ✓")
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName"))
        startActivitySafely(intent, "请在系统设置里把本应用设为「不受限制」")
    }

    /** On first launch, nudge the user once; afterwards it is a manual button. */
    private fun requestBatteryExemptionOnce() {
        if (prefs.batteryAsked) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) return
        prefs.batteryAsked = true
        // Delay slightly so the activity is fully laid out before the system dialog appears.
        binding.root.postDelayed({ requestIgnoreBatteryOptimizations() }, 800)
    }

    private fun startActivitySafely(intent: Intent, fallbackMessage: String) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.fromParts("package", packageName, null))
                )
            } catch (_: Exception) {
                toast(fallbackMessage)
            }
        }
    }
}
