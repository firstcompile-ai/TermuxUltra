package com.termuxultra.jarvis.phone

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.termuxultra.jarvis.safety.JarvisSafetyGuard

data class CapturedNotification(
    val key: String,
    val pkg: String,
    val title: String,
    val text: String,
    val timeMs: Long,
    val hasReplyAction: Boolean
)

/**
 * Layer 4: NotificationListenerService.
 * Maintains a capped ring buffer (max 40 entries for 4 GB RAM) and supports RemoteInput replies.
 * All external notification text is treated as untrusted data (prompt-injection safe).
 */
class JarvisNotificationListener : NotificationListenerService() {

    private val lock = Any()
    private val recent = ArrayDeque<CapturedNotification>(MAX_ENTRIES)
    private val replyActions = LinkedHashMap<String, Notification.Action>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        val replyAction = sbn.notification.actions?.firstOrNull { a ->
            a.remoteInputs?.isNotEmpty() == true
        }
        val item = CapturedNotification(
            key = sbn.key,
            pkg = sbn.packageName,
            title = title.take(80),
            text = text.take(240),
            timeMs = sbn.postTime,
            hasReplyAction = replyAction != null
        )

        synchronized(lock) {
            if (recent.size >= MAX_ENTRIES) {
                val dropped = recent.removeFirst()
                replyActions.remove(dropped.key)
            }
            recent.addLast(item)
            if (replyAction != null) replyActions[sbn.key] = replyAction
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        synchronized(lock) {
            replyActions.remove(sbn.key)
        }
    }

    fun listRecentSanitized(limit: Int = 15): String {
        val snapshot = synchronized(lock) { recent.takeLast(limit).reversed() }
        if (snapshot.isEmpty()) return "(no notifications captured)"
        val raw = snapshot.joinToString("\n") { n ->
            val rTag = if (n.hasReplyAction) " [REPLY]" else ""
            "[${n.pkg}]$rTag ${n.title}: ${n.text}"
        }
        return JarvisSafetyGuard.sanitizeExternalText("notifications", raw)
    }

    fun replyToNotification(key: String, replyText: String): Boolean {
        val action = synchronized(lock) { replyActions[key] } ?: return false
        val remoteInputs = action.remoteInputs ?: return false
        return try {
            val intent = Intent()
            val bundle = Bundle()
            for (ri in remoteInputs) {
                bundle.putCharSequence(ri.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
            action.actionIntent.send(this, 0, intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val MAX_ENTRIES = 40

        @Volatile
        var instance: JarvisNotificationListener? = null
            private set
    }
}
