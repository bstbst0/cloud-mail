package com.cloudmail.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.atomic.AtomicReference

internal data class NotificationTarget(val id: Long, val owner: String) {
    fun matches(state: AppState, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
        val session = state.session ?: return false
        return session.expiresAt > nowSeconds && owner == "${state.serverUrl}#${session.userId}"
    }
}

/**
 * Notification taps are routed through the non-exported [NotificationRouteActivity]
 * instead of trusting extras on the exported launcher activity. The validated
 * message id crosses to MainActivity only through this in-process inbox, so
 * external callers cannot forge a message selection.
 */
internal object NotificationOpenInbox {
    private val pending = AtomicReference<NotificationTarget?>()
    fun offer(target: NotificationTarget?) { pending.set(target) }
    fun take(): NotificationTarget? = pending.getAndSet(null)
}

internal object NotificationRouting {
    const val EXTRA_MESSAGE_ID = "com.cloudmail.app.notification.messageId"
    const val EXTRA_OWNER = "com.cloudmail.app.notification.owner"

    /** Owner key of the current signed-in session, or null when signed out or expired. */
    fun currentOwner(secret: (String) -> String?, nowSeconds: Long = System.currentTimeMillis() / 1000): String? {
        val encoded = secret("session") ?: return null
        val session = runCatching { MailJson.decodeFromString<Session>(encoded) }.getOrNull() ?: return null
        if (session.expiresAt <= nowSeconds) return null
        val server = secret("server") ?: return null
        return "$server#${session.userId}"
    }

    /** A tap only opens the message when it was raised for the still signed-in owner. */
    fun resolve(messageId: Long, notifiedOwner: String?, currentOwner: String?): NotificationTarget? =
        if (messageId > 0 && notifiedOwner != null && notifiedOwner == currentOwner) {
            NotificationTarget(messageId, notifiedOwner)
        } else null
}

/**
 * App-private immutable destination for notification taps. Non-exported, so only
 * the app's own PendingIntent can start it; it validates the recorded owner
 * against the current session before handing the selection to MainActivity.
 */
class NotificationRouteActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val platform = AndroidPlatform(applicationContext)
        val messageId = intent.getLongExtra(NotificationRouting.EXTRA_MESSAGE_ID, -1)
        val notifiedOwner = intent.getStringExtra(NotificationRouting.EXTRA_OWNER)
        val current = runCatching { NotificationRouting.currentOwner(platform::secret) }.getOrNull()
        NotificationOpenInbox.offer(NotificationRouting.resolve(messageId, notifiedOwner, current))
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}
