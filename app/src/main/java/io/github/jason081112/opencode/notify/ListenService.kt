package io.github.jason081112.opencode.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that keeps an SSE connection to OpenCode's /api/event stream and
 * posts a local notification whenever a turn of an answer (or a shell command) finishes.
 *
 * "Turn finished" is detected from the session.execution.* events:
 *  - session.execution.succeeded   -> completed normally
 *  - session.execution.failed      -> completed with an error
 *  - session.execution.interrupted -> the user aborted the turn
 * The legacy session.step.ended (finish == "stop") and session.idle events are kept as a
 * fallback for older OpenCode servers that do not emit execution events yet; both paths
 * funnel into the same notify flow, and message-ID deduplication below prevents the two
 * paths from double-notifying the same reply.
 *
 * Shell commands are reported from shell.exited events, which the server emits for
 * every background/foreground command started by the agent.
 */
class ListenService : Service() {

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var prefs: Prefs? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannels()
        checkStartupPrerequisites()
    }

    /**
     * Best-effort startup checks: the notification channel may have been disabled by
     * the user, and aggressive OEMs need the app on the auto-start whitelist (no public
     * API exists, so we only surface a hint in the listen notification). The battery
     * exemption itself is requested once from MainActivity, which owns the dialog flow.
     */
    private fun checkStartupPrerequisites() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notifyStatus("缺少通知权限：回答完成将无法提醒，请在应用设置中开启通知")
                    return
                }
            }
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                nm.getNotificationChannel(CHANNEL_ANSWERS)?.importance == NotificationManager.IMPORTANCE_NONE
            ) {
                notifyStatus("「回答完成通知」类别已被关闭，请在通知设置中重新开启")
            }
        }.onFailure { logCrash("checkStartupPrerequisites", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(true)
                stopSelf()
                running.set(false)
                releaseWakeLock()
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
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListening() {
        if (running.get()) return
        running.set(true)
        acquireWakeLock()
        startAsForeground()
        reconnectLoop()
        startActivePoller()
    }

    /**
     * Holds a PARTIAL_WAKE_LOCK for the whole listening lifetime so the CPU keeps the
     * SSE socket alive on devices that aggressively suspend. PARTIAL_WAKE_LOCK needs no
     * manifest permission beyond WAKE_LOCK (already declared).
     */
    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCodeNotify:Listen").apply {
                setReferenceCounted(false)
                acquire(0L /* until released */)
            }
        }.onFailure { logCrash("acquireWakeLock", it) }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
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
                    updateStatus("已连接")
                    OpenCodeApi.streamEvents(p.baseUrl, p.password) { payload ->
                        if (!running.get()) return@streamEvents false
                        handleEvent(payload, p)
                        true
                    }
                    backoffMs = 2_000L
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    // fall through to backoff; streamEvents throws on read-timeout silence
                }
                updateStatus("已断开，正在重连…")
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

    // ---- Keep-alive / watchdog ----

    /** Epoch ms of the last event seen on the SSE stream; drives the watchdog. */
    private val lastEventAt = AtomicLong(0)

    /**
     * Watchdog: if the SSE stream has been silent for [SILENCE_TIMEOUT_MS] (no events,
     * no heartbeats), the socket is probably half-dead, so wake the stream up by
     * interrupting the worker — streamEvents throws, the reconnect loop reconnects.
     * A periodic poll of /api/session/active acts as a fallback catch-up if the SSE
     * stream keeps failing entirely.
     */
    private fun startActivePoller() {
        Thread {
            while (running.get()) {
                try { Thread.sleep(POLL_INTERVAL_MS) } catch (_: InterruptedException) { break }
                if (!running.get()) break
                val p = prefs ?: break
                val silentFor = System.currentTimeMillis() - lastEventAt.get()
                if (silentFor > SILENCE_TIMEOUT_MS) {
                    worker?.interrupt()
                    continue
                }
                // Fallback catch-up: if the stream is dead but the poller still works,
                // check whether any session just went idle and notify on it.
                val active = try {
                    ActivityProbe.runningSessions(p.baseUrl, p.password)
                } catch (_: Exception) {
                    emptySet()
                }
                val idleSnapshot = synchronized(busySessions) { busySessions.toSet() }
                for (id in idleSnapshot) {
                    if (id !in active) markIdleFromPoll(id, p)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /** Poller-driven idle confirmation, same flow as the event-driven path. */
    private fun markIdleFromPoll(sessionId: String, p: Prefs) {
        val filter = p.sessionId
        if (filter.isNotBlank() && filter != sessionId) return
        maybeNotify(sessionId, p)
    }

    private var busySessions: MutableSet<String> = mutableSetOf()

    /**
     * Deduplication: the message id of the assistant reply we last notified per session.
     * Replaces the old 3s time throttle — same message never notifies twice (event path
     * and poller fallback can both fire for one turn), while genuinely new messages
     * always notify regardless of timing.
     */
    private var lastNotifiedMessageId: MutableMap<String, String> = mutableMapOf()

    private fun handleEvent(payload: String, p: Prefs) {
        lastEventAt.set(System.currentTimeMillis())
        val obj = try { JSONObject(payload) } catch (_: Exception) { return }
        val type = obj.optString("type")
        val data = obj.optJSONObject("data") ?: return
        val sessionId = data.optString("sessionID")
        if (sessionId.isBlank()) return

        val filter = p.sessionId
        if (filter.isNotBlank() && filter != sessionId) return

        when (type) {
            "session.step.started" -> busySessions.add(sessionId)

            // End-of-turn signals. The execution events are the primary source on
            // current servers; step.ended/idle stay as a fallback for older servers.
            // Both paths converge on maybeNotify, which dedups by message id.
            "session.execution.succeeded",
            "session.execution.interrupted" -> markMaybeIdle(sessionId, p)

            "session.execution.failed" -> {
                titleCache.remove(sessionId) // an error turn may have changed the title
                markMaybeIdle(sessionId, p)
            }

            // Legacy fallback (older servers without execution events).
            "session.step.ended" -> {
                val finish = data.optString("finish")
                // "stop" = model produced final text and stopped. "tool-calls" means more work follows.
                if (finish == "stop") {
                    markMaybeIdle(sessionId, p)
                }
            }

            "session.idle" -> markMaybeIdle(sessionId, p)

            // session.updated is a v1-era event kept as a title-cache invalidation
            // hook; there is no equivalent in v2, so a rename is picked up on the
            // next notify instead.
            "session.updated" -> {
                // The title can be renamed mid-session; drop the cache entry.
                titleCache.remove(sessionId)
            }

            "shell.exited", "shell.completed" -> {
                val code = data.optInt("exitCode", data.optInt("code", Int.MIN_VALUE))
                val command = data.optString("command").trim()
                notifyShellDone(sessionId, command, code, p)
            }
        }
    }

    /** Marks a session as waiting for idle-confirmation, then runs the notify flow. */
    private fun markMaybeIdle(sessionId: String, p: Prefs) {
        busySessions.add(sessionId)
        Thread {
            // Give the server a brief moment to clear its running state.
            try { Thread.sleep(600) } catch (_: InterruptedException) { return@Thread }
            if (!running.get()) return@Thread
            maybeNotify(sessionId, p)
        }.apply { isDaemon = true; start() }
    }

    /**
     * Confirms the session really went idle, then notifies once per NEW assistant reply,
     * keyed by the latest assistant message id (replaces the old fixed 3s throttle).
     */
    private fun maybeNotify(sessionId: String, p: Prefs) {
        val stillRunning = try {
            ActivityProbe.runningSessions(p.baseUrl, p.password).contains(sessionId)
        } catch (_: Exception) {
            false
        }
        if (stillRunning) return

        // Fetch the latest assistant message first; its id is the dedup key, so the
        // event path and the poller fallback cannot double-notify the same reply.
        val msg = try {
            OpenCodeApi.fetchLatestAssistantMessage(p.baseUrl, p.password, sessionId)
        } catch (_: Exception) {
            null
        }
        val answerId = msg?.first ?: ""
        val answer = msg?.second
        if (answerId.isNotEmpty()) {
            val known = synchronized(lastNotifiedMessageId) { lastNotifiedMessageId[sessionId] }
            if (known == answerId) {
                busySessions.remove(sessionId)
                return // same message we already notified — skip silently
            }
            synchronized(lastNotifiedMessageId) { lastNotifiedMessageId[sessionId] = answerId }
        }

        busySessions.remove(sessionId)
        val title = sessionTitle(sessionId, p)
        notifyAnswerDone(sessionId, title, answer, p)
    }

    /** Cached conversation titles; invalidated when a session's title may have changed. */
    private val titleCache = mutableMapOf<String, String>()

    private fun sessionTitle(sessionId: String, p: Prefs): String {
        titleCache[sessionId]?.let { return it }
        val fetched = try {
            OpenCodeApi.fetchSessionTitle(p.baseUrl, p.password, sessionId)
        } catch (_: Exception) {
            null
        }
        val title = fetched?.takeIf { it.isNotBlank() } ?: sessionId
        titleCache[sessionId] = title
        return title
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
                    // Bubbles need the channel to allow them and the app to be on Android 11+.
                    setAllowBubbles(true)
                    // Deliberately no setSound(null): keep the system notification tone so the
                    // user still hears the alert when the app is backgrounded.
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SHELL, "Shell 完成通知", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setShowBadge(true)
                }
            )
        }
    }

    private fun baseBuilder(channelId: String): Notification.Builder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openMain = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            pendingFlags()
        )
        return baseBuilder(CHANNEL_LISTEN)
            .setContentTitle(getString(R.string.notif_listening))
            .setContentText(Prefs(this).baseUrl)
            .setStyle(Notification.BigTextStyle().bigText(Prefs(this).baseUrl + "\n" + statusText))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setOngoing(true)
            .setContentIntent(openMain)
            .build()
    }

    /** Connection status line shown in the foreground notification. */
    @Volatile
    private var statusText: String = ""
    private val statusLock = Any()

    private fun updateStatus(text: String) {
        synchronized(statusLock) { statusText = text }
        if (!running.get()) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(FOREGROUND_ID, buildForegroundNotification())
        }
    }

    private fun notifyStatus(text: String) {
        updateStatus(text)
        val builder = baseBuilder(CHANNEL_ANSWERS)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
        getSystemService(NotificationManager::class.java).notify(STATUS_ID, builder.build())
    }

    private fun contentIntentFor(sessionId: String, requestCode: Int): PendingIntent {
        return contentIntentFor(sessionId, requestCode, mutable = false)
    }

    /**
     * @param mutable bubble PendingIntents MUST be mutable on Android 12+; the system
     *     rejects ("Not posted. PendingIntents attached to bubbles must be mutable")
     *     an immutable one and throws when posting. Plain notifications stay immutable.
     */
    private fun contentIntentFor(sessionId: String, requestCode: Int, mutable: Boolean): PendingIntent {
        val webIntent = Intent(this, WebActivity::class.java).apply {
            putExtra(WebActivity.EXTRA_SESSION_ID, sessionId)
            // CLEAR_TASK is what makes the system allow launching this activity from a
            // notification tap while the app sits in the background on Android 10+
            // (otherwise the launch is silently blocked until the app is resumed).
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        var flags = pendingFlags()
        if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = (flags and PendingIntent.FLAG_IMMUTABLE.inv()) or PendingIntent.FLAG_MUTABLE
        }
        return PendingIntent.getActivity(this, requestCode, webIntent, flags)
    }

    /** Adds bubble support (Android 11+) so the answer shows as a chat head instead of a banner. */
    private fun applyBubble(builder: Notification.Builder, p: Prefs, sessionId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !p.bubble) return
        // Bubble construction can throw (ShortcutInfo / BubbleMetadata limits, missing icon,
        // launcher quirks). Never let that kill the notification — fall back to a plain one.
        runCatching {
            val shortcutLabel = sessionTitle(sessionId, p).take(40)
            // A bubble needs a dynamic shortcut plus an icon; both identify the conversation.
            val shortcutId = ConversationShortcuts.ensure(this, sessionId, shortcutLabel)
            val icon = Icon.createWithResource(this, android.R.drawable.stat_notify_chat)
            val intent = contentIntentFor(sessionId, sessionId.hashCode(), mutable = true)
            builder.setShortcutId(shortcutId)
            builder.setBubbleMetadata(
                Notification.BubbleMetadata.Builder(intent, icon)
                    .setDesiredHeight(620)
                    .setAutoExpandBubble(false)
                    .build()
            )
        }.onFailure { logCrash("applyBubble", it) }
    }

    private fun notifyAnswerDone(sessionId: String, title: String, answer: String?, p: Prefs) {
        val body = answer ?: getString(R.string.notif_answer_body)
        val preview = body.lineSequence().firstOrNull()?.trim().orEmpty().ifEmpty { body }
        val builder = baseBuilder(CHANNEL_ANSWERS)
            .setContentTitle(title)
            .setContentText(preview)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_ALL)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(contentIntentFor(sessionId, sessionId.hashCode()))
        applyBubble(builder, p, sessionId)
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(sessionId.hashCode(), builder.build())
        }.onFailure { logCrash("notifyAnswerDone", it) }
    }

    private fun notifyShellDone(sessionId: String, command: String, exitCode: Int, p: Prefs) {
        val title = "Shell已完成|" + sessionTitle(sessionId, p)
        val status = if (exitCode == Int.MIN_VALUE) "" else " (exit $exitCode)"
        val body = command.ifBlank { "命令已结束" } + status
        val builder = baseBuilder(CHANNEL_SHELL)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_DEFAULT)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(contentIntentFor(sessionId, ("sh_" + command).hashCode()))
        getSystemService(NotificationManager::class.java)
            .notify(("shell:" + command + sessionId).hashCode(), builder.build())
    }

    /**
     * Appends a caught exception to filesDir/crash.log so the user can read it back
     * (MainActivity surfaces the last line). Best-effort; never throws.
     */
    private fun logCrash(tag: String, t: Throwable) {
        runCatching {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val line = "${System.currentTimeMillis()} [$tag] ${sw.toString().replace('\n', ' ')}\n"
            File(filesDir, "crash.log").appendText(line)
        }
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
        private const val CHANNEL_SHELL = "shell"
        private const val FOREGROUND_ID = 1
        private const val STATUS_ID = 2

        /** SSE silence beyond this is treated as a dead socket and forces a reconnect. */
        private const val SILENCE_TIMEOUT_MS = 90_000L
        /** Watchdog/poller tick. */
        private const val POLL_INTERVAL_MS = 60_000L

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
