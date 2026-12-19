package com.cloudmail.app

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account as SystemAccount
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Service
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.runBlocking

// The OS sees one local mailbox, never an email address, credential or message.
internal object SystemMailSync {
    private const val authority = "com.cloudmail.app.mail"
    private val account = SystemAccount("Cloud Mail", "com.cloudmail.app")
    private fun prefs(context: Context) = context.getSharedPreferences("system-sync", Context.MODE_PRIVATE)

    fun configure(context: Context) {
        if (prefs(context).getBoolean("linked", false)) return
        synchronized(AndroidRuntime.sessionLock) {
            if (prefs(context).getBoolean("linked", false) || AndroidPlatform(context).secret("session") == null) return
            val manager = AccountManager.get(context)
            try {
                if (manager.addAccountExplicitly(account, null, null)) {
                    ContentResolver.setIsSyncable(account, authority, 1)
                    ContentResolver.setSyncAutomatically(account, authority, true)
                } else if (account !in manager.getAccountsByType(account.type)) return
                prefs(context).edit().putBoolean("linked", true).apply()
            } catch (_: SecurityException) {
                // Managed devices can prohibit adding accounts. Keep the existing scheduler.
            }
        }
    }

    fun remove(context: Context) {
        prefs(context).edit().clear().apply()
        runCatching { AccountManager.get(context).removeAccountExplicitly(account) }
    }

    fun reconnectIfRemoved(context: Context) {
        if (account !in AccountManager.get(context).getAccountsByType(account.type)) {
            prefs(context).edit().remove("linked").apply()
            configure(context)
        }
    }

    fun enabled(context: Context): Boolean = try {
        ContentResolver.getMasterSyncAutomatically() &&
            (!prefs(context).getBoolean("linked", false) ||
                (account in AccountManager.get(context).getAccountsByType(account.type) &&
                    ContentResolver.getSyncAutomatically(account, authority)))
    } catch (_: SecurityException) { false }

    fun matches(candidate: SystemAccount, provider: String) = account == candidate && provider == authority
}

class MailAdapterService : Service() {
    private val adapter by lazy {
        object : AbstractThreadedSyncAdapter(applicationContext, false) {
            override fun onPerformSync(account: SystemAccount, extras: Bundle, authority: String,
                provider: ContentProviderClient, syncResult: SyncResult) {
                if (!SystemMailSync.matches(account, authority)) return
                if (!extras.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL) && !SystemMailSync.enabled(context)) return
                try {
                    when (runBlocking { MailSyncWorker.syncOnce(context, skipIfForeground = false) }) {
                        MailSyncWorker.SyncOutcome.Retry -> syncResult.stats.numIoExceptions++
                        MailSyncWorker.SyncOutcome.Failure -> syncResult.stats.numAuthExceptions++
                        MailSyncWorker.SyncOutcome.Success -> Unit
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    syncResult.stats.numIoExceptions++
                }
            }
        }
    }
    override fun onBind(intent: Intent) = adapter.syncAdapterBinder
}

class MailAccountService : Service() {
    private val authenticator by lazy {
        object : AbstractAccountAuthenticator(this) {
            private fun unsupported() = Bundle().apply {
                putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
                putString(AccountManager.KEY_ERROR_MESSAGE, "Sign in from Cloud Mail")
            }
            override fun addAccount(r: AccountAuthenticatorResponse, type: String, token: String?,
                features: Array<out String>?, options: Bundle?) = unsupported()
            override fun editProperties(r: AccountAuthenticatorResponse, type: String) = unsupported()
            override fun confirmCredentials(r: AccountAuthenticatorResponse, account: SystemAccount, options: Bundle?) = unsupported()
            override fun getAuthToken(r: AccountAuthenticatorResponse, account: SystemAccount, type: String, options: Bundle?) = unsupported()
            override fun getAuthTokenLabel(type: String) = "Cloud Mail"
            override fun updateCredentials(r: AccountAuthenticatorResponse, account: SystemAccount, type: String?, options: Bundle?) = unsupported()
            override fun hasFeatures(r: AccountAuthenticatorResponse, account: SystemAccount, features: Array<out String>) =
                Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }
        }
    }
    override fun onBind(intent: Intent) = authenticator.iBinder
}

// Android SyncManager requires an authority. The encrypted cache stays private.
class MailSyncProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
