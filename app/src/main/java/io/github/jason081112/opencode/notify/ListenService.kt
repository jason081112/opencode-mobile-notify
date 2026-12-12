package io.github.jason081112.opencode.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that keeps an SSE connection to OpenCode's /api/event stream
 * and posts a local notification whenever a turn of an answer finishes.
 *
 * "Turn finished" is detected when a session.step.ended event has finish == "stop"
 * (i.e. the model stopped generating, not just handed off to tools) and the session
 * is no longer reported running. This is resilient to multi-step tool use.
 */
class ListenService : Service() {

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var prefs: Prefs? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(true)
                stopSelf()
                running.set(false)
                return START_NOT_STICKY
            }
            else -> startListening()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        worker?.interrupt()
        worker = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListening() {
        if (running.get()) return
        running.set(true)
        startAsForeground()
        reconnectLoop()
    }

    private fun startAsForeground() {
        val notification = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FOREGROUND_ID, notification)
        }
    }

    /** Keeps reopening the SSE stream with backoff until the service is stopped. */
    private fun reconnectLoop() {
        worker = Thread {
            var backoffMs = 2_000L
            while (running.get()) {
                val p = prefs ?: break
                if (!p.isConfigured()) {
                    notifyStatus("未配置：请填写服务地址与密码")
                    break
                }
                try {
                    OpenCodeApi.streamEvents(p.baseUrl, p.password) { payload ->
                        if (!running.get()) return@streamEvents false
                        handleEvent(payload, p)
                        true
                    }
                    backoffMs = 2_000L
                } catch (e: InterruptedException) {
                    break
                } catch (_: Exception) {
                    // fall through to backoff
                }
                if (!running.get()) break
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }.apply { isDaemon = true; start() }
    }

    private var busySessions: MutableSet<String> = mutableSetOf()
    private var lastNotifiedAt: MutableMap<String, Long> = mutableMapOf()

    private fun handleEvent(payload: String, p: Prefs) {
        val obj = try { JSONObject(payload) } catch (_: Exception) { return }
        val type = obj.optString("type")
        val data = obj.optJSONObject("data") ?: return
        val sessionId = data.optString("sessionID")
        if (sessionId.isBlank()) return

        val filter = p.sessionId
        if (filter.isNotBlank() && filter != sessionId) return

        when (type) {
            "session.step.started" -> busySessions.add(sessionId)

            "session.step.ended" -> {
                val finish = data.optString("finish")
                // "stop" = model produced final text and stopped. "tool-calls" means more work follows.
                if (finish == "stop") {
                    markMaybeIdle(sessionId, data.optString("assistantMessageID"), p)
                }
            }

            "session.idle" -> markMaybeIdle(sessionId, "", p)
        }
    }

    /**
     * Confirms the session really went idle before notifying, to avoid firing
     * between a "stop" step and a follow-up step in the same turn.
     */
    private fun markMaybeIdle(sessionId: String, assistantMessageId: String, p: Prefs) {
        Thread {
            // Give the server a brief moment to clear its running state.
            try { Thread.sleep(600) } catch (_: InterruptedException) { return@Thread }
            if (!running.get()) return@Thread
            val stillRunning = try {
                ActivityProbe.runningSessions(p.baseUrl, p.password).contains(sessionId)
            } catch (_: Exception) {
                false
            }
            if (stillRunning) return@Thread

            val now = System.currentTimeMillis()
            val last = lastNotifiedAt[sessionId] ?: 0L
            if (now - last < 3_000) return@Thread
            lastNotifiedAt[sessionId] = now
            busySessions.remove(sessionId)
            val excerpt = try {
                OpenCodeApi.fetchLastAnswer(p.baseUrl, p.password, sessionId)
            } catch (_: Exception) {
                null
            }
            notifyAnswerDone(sessionId, excerpt)
        }.apply { isDaemon = true; start() }
    }

    // ---- Notifications ----

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_LISTEN, "监听状态", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ANSWERS, "回答完成通知", NotificationManager.IMPORTANCE_HIGH).apply {
                    setShowBadge(true)
                    enableVibration(true)
                    // Deliberately no setSound(null)/setVibration? keep defaults so the user
                    // hears the system notification tone even when the app is backgrounded.
                }
            )
        }
    }

    private fun buildForegroundNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_LISTEN)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val openMain = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            pendingFlags()
        )
        return builder
            .setContentTitle(getString(R.string.notif_listening))
            .setContentText(Prefs(this).baseUrl)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setOngoing(true)
            .setContentIntent(openMain)
            .build()
    }

    private fun notifyAnswerDone(sessionId: String, excerpt: String?) {
        val webIntent = Intent(this, WebActivity::class.java).apply {
            putExtra(WebActivity.EXTRA_SESSION_ID, sessionId)
            // CLEAR_TASK is what makes the system allow launching this activity from a
            // notification tap while the app sits in the background on Android 10+
            // (otherwise the launch is silently blocked until the app is resumed).
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val openWeb = PendingIntent.getActivity(
            this, sessionId.hashCode(), webIntent,
            pendingFlags()
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ANSWERS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val body = excerpt ?: getString(R.string.notif_answer_body)
        val notif = builder
            .setContentTitle(getString(R.string.notif_answer_title))
            .setContentText(body)
            // BigTextStyle lets a long answer excerpt expand when the shade is pulled down.
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setAutoCancel(true)
            // HIGH priority + defaults keep the banner/sound working when backgrounded.
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_ALL)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(openWeb)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(sessionId.hashCode(), notif)
    }

    private fun notifyStatus(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ANSWERS)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        nm.notify(STATUS_ID, builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .build())
    }

    private fun pendingFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    }

    companion object {
        private const val CHANNEL_LISTEN = "listen"
        private const val CHANNEL_ANSWERS = "answers"
        private const val FOREGROUND_ID = 1
        private const val STATUS_ID = 2

        const val ACTION_START = "io.github.jason081112.opencode.notify.START"
        const val ACTION_STOP = "io.github.jason081112.opencode.notify.STOP"

        fun start(context: Context) {
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ListenService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
