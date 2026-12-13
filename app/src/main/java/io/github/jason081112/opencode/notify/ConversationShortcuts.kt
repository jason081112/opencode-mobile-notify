package io.github.jason081112.opencode.notify

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Publishes one dynamic shortcut per conversation. Android only renders a notification as a
 * bubble when it carries a bubble and the shortcut's intent matches the bubble's PendingIntent,
 * so this is what turns an "answer finished" notification into a chat-head style alert.
 */
@RequiresApi(Build.VERSION_CODES.R)
object ConversationShortcuts {

    private fun shortcutIdFor(sessionId: String) = "conv_${sessionId}"

    /** Creates (or refreshes) the shortcut and returns its id. Safe to call repeatedly. */
    fun ensure(context: Context, sessionId: String, label: String): String {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return sessionId
        val id = shortcutIdFor(sessionId)
        val intent = Intent(context, WebActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(WebActivity.EXTRA_SESSION_ID, sessionId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val info = ShortcutInfo.Builder(context, id)
            .setShortLabel(label.ifBlank { "OpenCode" })
            .setLongLabel(label.ifBlank { "OpenCode 会话" })
            .setIcon(Icon.createWithResource(context, android.R.drawable.stat_notify_chat))
            .setIntent(intent)
            .setLongLived(true)
            .build()
        return try {
            manager.pushDynamicShortcut(info)
            id
        } catch (_: Exception) {
            // Shortcut limits reached or the launcher refused it: the notification still works.
            id
        }
    }
}
