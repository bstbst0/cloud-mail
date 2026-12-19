package com.cloudmail.app

import android.Manifest
import android.content.Intent
import android.content.Context
import android.app.Activity
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelProvider
import com.cloudmail.app.presentation.App

class MainActivity : ComponentActivity() {
    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), AndroidFiles::picked)
    private val save = registerForActivityResult(object : ActivityResultContract<AndroidFiles.SaveTarget, Uri?>() {
        override fun createIntent(context: Context, input: AndroidFiles.SaveTarget) = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.mime).putExtra(Intent.EXTRA_TITLE, input.name)
        override fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == Activity.RESULT_OK) intent?.data else null
    }, AndroidFiles::saved)
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private lateinit var mail: MailViewModel
    private var notification by mutableStateOf<NotificationTarget?>(null)
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (::mail.isInitialized && AndroidRuntime.foreground) runOnUiThread { mail.refreshAutomatically() } }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge(); AndroidFiles.bind(pick, save)
        mail = ViewModelProvider(this, object : ViewModelProvider.Factory { override fun <T : ViewModel> create(modelClass: Class<T>): T { @Suppress("UNCHECKED_CAST") return MailViewModel(AndroidPlatform(applicationContext)) as T } })[MailViewModel::class.java]
        notification = NotificationOpenInbox.take()
        connectivity.registerDefaultNetworkCallback(callback)
        setContent {
            val state by mail.state.collectAsState()
            LaunchedEffect(state.session?.userId) {
                if (state.session != null && Build.VERSION.SDK_INT >= 33) {
                    val prefs = getSharedPreferences("notification-permission", MODE_PRIVATE)
                    if (!prefs.getBoolean("asked", false)) { prefs.edit().putBoolean("asked", true).apply(); notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
            }
            var waitedForSync by remember(notification) { mutableStateOf(false) }
            LaunchedEffect(notification, state.session, state.serverUrl, state.messages, state.loading) {
                val target = notification ?: return@LaunchedEffect
                if (state.loading) waitedForSync = true
                // Mail can finish loading after logout or a switch to a different server.
                val current = mail.state.value
                if (!target.matches(current)) {
                    if (current.session != null) notification = null
                    return@LaunchedEffect
                }
                if (mail.openNotificationMessage(target.id)) {
                    notification = null
                } else if (!current.loading && waitedForSync) {
                    notification = null
                }
            }
            BackHandler(enabled = state.composer != null || state.selected != null) { if (state.composer != null) mail.closeComposer() else mail.select(null) }
            App(mail)
        }
    }
    override fun onResume() {
        super.onResume()
        mail.refreshNotificationStatus()
    }

    private var foregroundCheck: Job? = null
    private var stoppedAt: Long? = null
    override fun onStart() {
        super.onStart()
        AndroidRuntime.foreground = true
        AndroidRuntime.onPushWakeUp = { runOnUiThread { mail.onBackgroundSyncFinished() } }
        AndroidRuntime.onPushTokenRotated = { runOnUiThread { mail.refreshPushRegistration(force = true) } }
        foregroundCheck = lifecycleScope.launch {
            while (true) {
                delay(if (mail.state.value.offline) 30_000L else 60_000L)
                mail.refreshAutomatically()
            }
        }
        val lastStop = stoppedAt ?: return
        stoppedAt = null
        if (android.os.SystemClock.elapsedRealtime() - lastStop >= 3_000L) mail.refreshAutomatically()
        else mail.onBackgroundSyncFinished()
    }
    override fun onStop() {
        foregroundCheck?.cancel()
        AndroidRuntime.onPushWakeUp = null
        AndroidRuntime.onPushTokenRotated = null
        stoppedAt = android.os.SystemClock.elapsedRealtime()
        AndroidRuntime.foreground = false
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notification = NotificationOpenInbox.take()
        mail.refresh()
    }
    override fun onDestroy() { connectivity.unregisterNetworkCallback(callback); AndroidFiles.unbind(isFinishing); super.onDestroy() }
}
