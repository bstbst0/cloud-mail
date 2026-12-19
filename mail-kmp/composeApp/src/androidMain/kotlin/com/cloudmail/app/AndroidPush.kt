package com.cloudmail.app

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal object AndroidPushProtocol {
    private val tokenPattern = Regex("^[A-Za-z0-9_:\\-.~]{20,512}$")

    fun isValidToken(token: String?): Boolean = token != null && tokenPattern.matches(token)

    fun isWakeUpPayload(data: Map<String, String>): Boolean = data["type"] == "new_mail"

    fun shouldRegister(token: String?, lastRegisteredToken: String?): Boolean =
        isValidToken(token) && token != lastRegisteredToken
}

internal object AndroidPush {
    fun isConfigured(context: Context): Boolean =
        BuildConfig.FCM_ENABLED && runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)

    suspend fun currentToken(context: Context): String? {
        if (!isConfigured(context)) return null
        return runCatching {
            suspendCancellableCoroutine { continuation ->
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (!continuation.isActive) return@addOnCompleteListener
                    val value = if (task.isSuccessful) task.result?.takeIf(AndroidPushProtocol::isValidToken) else null
                    continuation.resume(value)
                }
            }
        }.getOrNull()
    }

    suspend fun syncTokenIfNeeded(context: Context, platform: PlatformServices, api: ApiClient, owner: String) {
        val token = currentToken(context) ?: return
        val key = "push-reg-$owner"
        if (!AndroidPushProtocol.shouldRegister(token, platform.secret(key))) return
        try {
            api.registerPushToken(token)
            platform.putSecret(key, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: MailException) {
            if (error.code == 401) throw error
        } catch (_: Exception) {
            // Non-fatal: token registration retries on the next sync.
        }
    }
}

class CloudMailMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        if (!AndroidPushProtocol.isValidToken(token)) return
        val callback = AndroidRuntime.onPushTokenRotated
        if (AndroidRuntime.foreground && callback != null) {
            callback()
            return
        }
        val platform = AndroidPlatform(applicationContext)
        if (platform.secret("session") != null) {
            MailSyncWorker.enqueueImmediate(applicationContext)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        if (!AndroidPushProtocol.isWakeUpPayload(remoteMessage.data)) return
        val callback = AndroidRuntime.onPushWakeUp
        if (AndroidRuntime.foreground && callback != null) {
            callback()
            return
        }
        val outcome = runBlocking {
            withTimeoutOrNull(12_000L) {
                MailSyncWorker.syncOnce(applicationContext, skipIfForeground = false)
            }
        }
        if (outcome == null || outcome == MailSyncWorker.SyncOutcome.Retry) {
            MailSyncWorker.enqueueImmediate(applicationContext)
        }
    }
}
