package com.cloudmail.app

import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal data class NotificationTarget(val id: Long, val owner: String) {
    @OptIn(ExperimentalTime::class)
    fun matches(state: AppState, nowSeconds: Long = Clock.System.now().epochSeconds): Boolean {
        val session = state.session ?: return false
        return id > 0 && session.expiresAt > nowSeconds && owner == "${state.serverUrl}#${session.userId}"
    }
}
