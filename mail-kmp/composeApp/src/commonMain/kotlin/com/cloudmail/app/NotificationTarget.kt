package com.cloudmail.app

import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal data class NotificationTarget(val id: Long, val owner: String) {
    val identifier: String get() = "$owner#$id"

    @OptIn(ExperimentalTime::class)
    fun matches(state: AppState, nowSeconds: Long = Clock.System.now().epochSeconds): Boolean {
        val session = state.session ?: return false
        return id > 0 && session.expiresAt > nowSeconds && owner == "${state.serverUrl}#${session.userId}"
    }
}

internal object NotificationRouting {
    const val EXTRA_MESSAGE_ID = "com.cloudmail.app.notification.messageId"
    const val EXTRA_OWNER = "com.cloudmail.app.notification.owner"

    @OptIn(ExperimentalTime::class)
    fun currentOwner(secret: (String) -> String?, nowSeconds: Long = Clock.System.now().epochSeconds): String? {
        val encoded = secret("session") ?: return null
        val session = runCatching { MailJson.decodeFromString<Session>(encoded) }.getOrNull() ?: return null
        if (session.expiresAt <= nowSeconds) return null
        val server = secret("server")?.takeIf { it.isNotBlank() } ?: return null
        return "$server#${session.userId}"
    }

    fun resolve(messageId: Long, notifiedOwner: String?, currentOwner: String?): NotificationTarget? =
        if (messageId > 0 && notifiedOwner != null && notifiedOwner == currentOwner) {
            NotificationTarget(messageId, notifiedOwner)
        } else null

    // Existing iOS requests already carry the owner in their system identifier.
    fun resolveIdentifier(messageId: Long, identifier: String, currentOwner: String?): NotificationTarget? {
        if (messageId <= 0 || currentOwner == null) return null
        return NotificationTarget(messageId, currentOwner).takeIf { it.identifier == identifier }
    }
}
