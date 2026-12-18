@file:Suppress("DEPRECATION")

package com.cloudmail.app

import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Opt-in, device-side timing with the production SQLite driver and Android Keystore. */
class RestoreBenchmark : InstrumentationTestCase() {
    fun testReopenEncryptedMailboxes() {
        val platform = AndroidPlatform(instrumentation.targetContext)
        val accounts = listOf(Account(1, "reader@example.invalid"))
        val body = "Synthetic message body. ".repeat(40)
        for (size in listOf(100, 1_000, 10_000)) {
            val partition = "https://fixture.invalid#${platform.randomId()}"
            var decryptions = 0
            var encryptedBytes = 0L
            var onFirstRead: (() -> Unit)? = null
            fun withStore(block: (MailStore) -> Unit) {
                platform.databaseDriver().use { driver ->
                    val measured = object : PlatformServices by platform {
                        override fun databaseDriver() = driver
                        override fun decrypt(bytes: ByteArray): ByteArray {
                            decryptions++
                            onFirstRead?.invoke()
                            onFirstRead = null
                            return platform.decrypt(bytes)
                        }
                        override fun encrypt(bytes: ByteArray): ByteArray {
                            return platform.encrypt(bytes).also { encryptedBytes += it.size }
                        }
                    }
                    block(MailStore(measured).apply { owner = partition })
                }
            }
            try {
                val start = SystemClock.elapsedRealtime()
                withStore { store ->
                    for (first in 1..size step 90) {
                        val last = minOf(first + 89, size)
                        val rows = (first..last).map { id ->
                            Message(id.toLong(), 1, "sender@example.invalid", "Synthetic", "Mail $id",
                                "$body $id", html = "<p>$body $id</p>")
                        }
                        store.merge(SyncPage(rows, accounts, last.toString(), last < size, reset = first == 1))
                        if (first == 1 || last == size) check(store.mailbox().size == last)
                    }
                }
                val populateMs = SystemClock.elapsedRealtime() - start
                repeat(2) { attempt ->
                    decryptions = 0
                    val reopened = SystemClock.elapsedRealtime()
                    withStore { store ->
                        val rows = store.mailbox()
                        val elapsed = SystemClock.elapsedRealtime() - reopened
                        check(rows.size == size)
                        check(rows.values.all { it.subject == "Mail ${it.id}" && it.html.isEmpty() && it.text == body.take(512) })
                        Log.i("MailRestore", "size=$size attempt=$attempt populateMs=$populateMs reopenMs=$elapsed " +
                            "decryptions=$decryptions encryptedBytes=$encryptedBytes")
                        check(store.message(size.toLong())?.text == "$body $size")
                    }
                }
                if (size >= 1_000) withStore { writer ->
                    check(writer.cursor() == size.toString())
                    val firstRead = CountDownLatch(1)
                    val executor = Executors.newSingleThreadExecutor()
                    try {
                        onFirstRead = { firstRead.countDown() }
                        val write = executor.submit<Long> {
                            check(firstRead.await(30, TimeUnit.SECONDS))
                            val started = SystemClock.elapsedRealtime()
                            writer.saveSettings(Settings(theme = "dark"))
                            SystemClock.elapsedRealtime() - started
                        }
                        withStore { reader ->
                            val started = SystemClock.elapsedRealtime()
                            check(reader.summaries().size == size)
                            val elapsed = SystemClock.elapsedRealtime() - started
                            val wait = runCatching { write.get(30, TimeUnit.SECONDS) }
                            Log.i("MailRestore", "size=$size scanMs=$elapsed writerMs=${wait.getOrNull()} " +
                                "failure=${wait.exceptionOrNull()?.cause?.javaClass?.simpleName}")
                            check(wait.isSuccess && writer.settings().theme == "dark")
                        }
                    } finally {
                        executor.shutdownNow()
                    }
                }
            } finally {
                withStore { it.clear() }
            }
        }
    }
}
