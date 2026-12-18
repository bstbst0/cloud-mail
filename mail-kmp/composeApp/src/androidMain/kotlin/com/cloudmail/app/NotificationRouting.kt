package com.cloudmail.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.atomic.AtomicReference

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
