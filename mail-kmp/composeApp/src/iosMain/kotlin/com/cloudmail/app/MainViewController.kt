@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.cloudmail.app

import androidx.compose.runtime.*
import androidx.compose.ui.window.ComposeUIViewController
import com.cloudmail.app.presentation.App
import kotlinx.coroutines.*
import platform.Foundation.*
import platform.UIKit.UIViewController
import platform.UserNotifications.*

private var foregroundModel: MailViewModel? = null
private var pendingMessage: NotificationTarget? = null
fun MainViewController(): UIViewController = ComposeUIViewController {
    val model = remember { MailViewModel(IosPlatform()) }
    val state by model.state.collectAsState()
    LaunchedEffect(state.session?.userId) {
        if (state.session != null && !NSUserDefaults.standardUserDefaults.boolForKey("notification-requested")) {
            NSUserDefaults.standardUserDefaults.setBool(true, forKey = "notification-requested")
            UNUserNotificationCenter.currentNotificationCenter().requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionBadge or UNAuthorizationOptionSound) { _, _ -> }
        }
    }
    DisposableEffect(model) {
        foregroundModel = model
        val target = pendingMessage
        pendingMessage = null
        target?.let(model::openNotification)
        onDispose {
            if (foregroundModel === model) foregroundModel = null
            model.dispose()
        }
    }
    App(model)
}
class IosLifecycle {
    fun refresh() { foregroundModel?.refresh() }
    fun openMessage(id: Long, identifier: String) {
        val current = runCatching { NotificationRouting.currentOwner(IosPlatform()::secret) }.getOrNull()
        val target = NotificationRouting.resolveIdentifier(id, identifier, current) ?: return
        val model = foregroundModel
        if (model == null) pendingMessage = target else model.openNotification(target)
    }
}
/** APNs is optional. BGAppRefresh polls within the background time granted by the OS. */
class BackgroundSync {
    private var job: Job? = null
    fun cancel() { job?.cancel() }
    fun run(completion: (Boolean) -> Unit) {
        job = CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            val platform = IosPlatform(); var client: io.ktor.client.HttpClient? = null
            var encodedSession: String? = null
            var store: MailStore? = null
            suspend fun revokeSession() {
                if (encodedSession != null && platform.secret("session") == encodedSession) {
                    platform.putSecret("session", null)
                    withContext(NonCancellable) {
                        store?.let { revokedStore ->
                            val revokedOwner = revokedStore.owner
                            MailRepository(revokedStore) { error("Session ended") }.clearOwnerIf(revokedOwner) {
                                val current = platform.secret("session")
                                current == null || runCatching {
                                    val session = MailJson.decodeFromString<Session>(current)
                                    "${platform.secret("server")}#${session.userId}" != revokedOwner
                                }.getOrDefault(false)
                            }
                        }
                    }
                }
            }
            try {
                encodedSession = platform.secret("session")
                val session = encodedSession?.let { MailJson.decodeFromString<Session>(it) }
                val server = platform.secret("server")
                if (session == null || server == null) { completion(true); return@launch }
                val ownerStore = MailStore(platform).apply { owner = "$server#${session.userId}" }
                store = ownerStore
                if (session.expiresAt <= NSDate().timeIntervalSince1970.toLong()) { revokeSession(); completion(true); return@launch }
                val initial = ownerStore.cursor() == null
                client = platform.httpClient()
                val api = ApiClient(client, server) { session.token }
                val new = MailRepository(ownerStore, sessionIsValid = { platform.secret("session") == encodedSession }, api = { api }).sync()
                if (!initial && platform.secret("session") == encodedSession) platform.notifyMail(new)
                completion(true)
            } catch (_: CancellationException) { completion(false) }
            catch (error: MailException) {
                if (error.code == 401) { revokeSession(); completion(true) } else completion(false)
            }
            catch (_: Exception) { completion(false) }
            finally { client?.close() }
        }
    }
}
internal object IosNotifications {
    fun show(platform: PlatformServices, messages: List<Message>) {
        val owner = NotificationRouting.currentOwner(platform::secret) ?: return
        val key = "notified-$owner"
        val seen = platform.secret(key)?.split(',')?.toMutableSet() ?: mutableSetOf()
        val center = UNUserNotificationCenter.currentNotificationCenter()
        messages.filter { !it.read && !it.deleted && it.id.toString() !in seen }.forEach { message ->
            val content = UNMutableNotificationContent().apply {
                // Explicit Objective-C setters avoid inherited read-only property shadowing.
                setTitle("Cloud Mail")
                setBody("A new message arrived.")
                setSound(UNNotificationSound.defaultSound)
                setUserInfo(mapOf("messageId" to message.id.toString()))
            }
            val request = UNNotificationRequest.requestWithIdentifier(NotificationTarget(message.id, owner).identifier, content, null)
            center.addNotificationRequest(request) { _ -> }
            seen += message.id.toString()
        }
        platform.putSecret(key, seen.toList().takeLast(1000).joinToString(","))
    }
}
