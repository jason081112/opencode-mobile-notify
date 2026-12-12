package io.github.jason081112.opencode.notify

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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

        maybeRequestNotifications()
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
}
