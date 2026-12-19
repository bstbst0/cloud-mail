package com.cloudmail.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import java.util.concurrent.TimeUnit

class MailSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    internal enum class SyncOutcome { Success, Retry, Failure }

    override suspend fun doWork(): Result {
        if (!SystemMailSync.enabled(applicationContext)) return Result.success()
        return when (syncOnce(applicationContext, skipIfForeground = !inputData.getBoolean("immediate", false))) {
            SyncOutcome.Success -> Result.success()
            SyncOutcome.Retry -> if (runAttemptCount < 3) Result.retry() else Result.failure()
            SyncOutcome.Failure -> Result.failure()
        }
    }

    companion object {
        internal suspend fun syncOnce(context: Context, skipIfForeground: Boolean = true): SyncOutcome {
            if (skipIfForeground && AndroidRuntime.foreground) return SyncOutcome.Success
            val platform = AndroidPlatform(context)
            val encodedSession = platform.secret("session") ?: return SyncOutcome.Success
            val session = encodedSession.let { runCatching { MailJson.decodeFromString<Session>(it) }.getOrNull() } ?: return SyncOutcome.Success
            val server = platform.secret("server") ?: return SyncOutcome.Success
            val store = MailStore(platform).apply { owner = "$server#${session.userId}" }
            if (session.expiresAt <= System.currentTimeMillis() / 1000) {
                try { revokeSession(platform, encodedSession, store) } finally { store.close() }
                return SyncOutcome.Success
            }
            val client = platform.httpClient()
            return try {
                val api = ApiClient(client, server) { session.token }
                MailRepository(store, sessionIsValid = { platform.secret("session") == encodedSession }, api = { api }).sync(
                    onArrivals = { messages -> platform.notifyForSession(session, messages) }
                )
                if (platform.secret("session") == encodedSession) AndroidRuntime.onPushWakeUp?.invoke()
                if (platform.secret("session") == encodedSession) {
                    AndroidPush.syncTokenIfNeeded(context, platform, api, store.owner, encodedSession)
                }
                SyncOutcome.Success
            } catch (error: MailException) {
                if (error.code == 401) {
                    revokeSession(platform, encodedSession, store)
                    SyncOutcome.Success
                } else {
                    SyncOutcome.Retry
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SyncOutcome.Retry
            } finally {
                client.close()
                store.close()
            }
        }

        private suspend fun revokeSession(platform: PlatformServices, encodedSession: String, store: MailStore) {
            val removed = synchronized(AndroidRuntime.sessionLock) {
                if (platform.secret("session") != encodedSession) false
                else { platform.putSecret("session", null); true }
            }
            if (removed) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val revokedOwner = store.owner
                MailRepository(store) { error("Session ended") }.clearOwnerIf(revokedOwner) {
                    val current = platform.secret("session")
                    current == null || runCatching {
                        val session = MailJson.decodeFromString<Session>(current)
                        "${platform.secret("server")}#${session.userId}" != revokedOwner
                    }.getOrDefault(false)
                }
            }
        }

        fun schedule(context: Context, intervalMinutes: Long = 15) {
            val task = PeriodicWorkRequestBuilder<MailSyncWorker>(intervalMinutes.coerceAtLeast(15), TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("mail-sync", ExistingPeriodicWorkPolicy.UPDATE, task)
        }

        fun enqueueImmediate(context: Context) {
            val task = OneTimeWorkRequestBuilder<MailSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf("immediate" to true))
                .apply {
                    if (Build.VERSION.SDK_INT >= 31) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork("mail-sync-now", ExistingWorkPolicy.APPEND_OR_REPLACE, task)
        }

        fun cancel(context: Context) {
            val work = WorkManager.getInstance(context)
            work.cancelUniqueWork("mail-sync")
            work.cancelUniqueWork("mail-sync-now")
        }
    }
}

internal object MailNotifications {
    fun show(context: Context, platform: PlatformServices, messages: List<Message>) {
        if (messages.isEmpty()) return
        synchronized(AndroidRuntime.sessionLock) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val session = platform.secret("session")?.let { MailJson.decodeFromString<Session>(it) } ?: return
            if (session.expiresAt <= System.currentTimeMillis() / 1000) return
            val owner = "${platform.secret("server")}#${session.userId}"
            val key = "notified-$owner"
            val seen = platform.secret(key)?.split(',')?.toMutableSet() ?: mutableSetOf()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("mail", "New mail", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "New mail in your Cloud Mail addresses" })
            if (!manager.areNotificationsEnabled() || manager.getNotificationChannel("mail")?.importance == NotificationManager.IMPORTANCE_NONE) return
            val publicVersion = NotificationCompat.Builder(context, "mail")
                .setSmallIcon(com.cloudmail.app.R.drawable.ic_notification)
                .setContentTitle("Cloud Mail")
                .setContentText("New message")
                .setCategory(NotificationCompat.CATEGORY_EMAIL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            for (message in messages.filter { !it.read && !it.deleted && it.id.toString() !in seen }) {
                val notificationId = "$owner#${message.id}".hashCode()
                val intent = Intent(context, NotificationRouteActivity::class.java)
                    .putExtra(NotificationRouting.EXTRA_MESSAGE_ID, message.id)
                    .putExtra(NotificationRouting.EXTRA_OWNER, owner)
                val pending = PendingIntent.getActivity(context, notificationId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                // Hide message content on the lock screen; never include body text in notifications.
                manager.notify(notificationId, NotificationCompat.Builder(context, "mail").setSmallIcon(com.cloudmail.app.R.drawable.ic_notification)
                    .setContentTitle(message.fromName.ifBlank { message.fromAddress }).setContentText(message.subject.ifBlank { "New message" })
                    .setCategory(NotificationCompat.CATEGORY_EMAIL).setPriority(NotificationCompat.PRIORITY_DEFAULT).setOnlyAlertOnce(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
                    .setContentIntent(pending).setAutoCancel(true).build())
                seen += message.id.toString()
            }
            platform.putSecret(key, seen.toList().takeLast(1000).joinToString(","))
        }
    }
}
