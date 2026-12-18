@file:Suppress("DEPRECATION")

package com.cloudmail.app

import android.database.sqlite.SQLiteDatabase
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
        for (size in listOf(100, 1_000, 10_000)) for (grouped in listOf(true, false)) {
            val partition = "https://fixture.invalid#${platform.randomId()}"
            val label = "size=$size grouped=$grouped"
            var decryptions = 0
            var encryptedBytes = 0L
            fun withStore(firstRead: CountDownLatch? = null, block: (MailStore) -> Unit) {
                platform.databaseDriver().use { driver ->
                    val measured = object : PlatformServices by platform {
                        override val persistMailboxPreviews = grouped
                        override fun databaseDriver() = driver
                        override fun decrypt(bytes: ByteArray): ByteArray {
                            if (firstRead == null) decryptions++ else firstRead.countDown()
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
                        Log.i("MailRestore", "$label attempt=$attempt populateMs=$populateMs reopenMs=$elapsed " +
                            "decryptions=$decryptions encryptedBytes=$encryptedBytes")
                        if (grouped) check(decryptions <= (size + 89) / 90)
                        check(store.message(size.toLong())?.text == "$body $size")
                    }
                }
                val path = instrumentation.targetContext.getDatabasePath("mail.db").path
                SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT sum(length(payload)) FROM encrypted_entry WHERE owner=?", arrayOf(partition)).use {
                        check(it.moveToFirst())
                        Log.i("MailRestore", "$label storedBytes=${it.getLong(0)}")
                    }
                }
                withStore { writer ->
                    // Exercise a full preview group, even when the final batch is short.
                    val target = checkNotNull(writer.message(1))
                    check(writer.mailbox().size == size)
                    val times = (1..11).map { step ->
                        val starred = step % 2 == 1
                        val action = PendingAction("star-$step", target.id, "star", starred)
                        val started = SystemClock.elapsedRealtime()
                        writer.queue(action, target)
                        check(writer.mailbox().getValue(target.id).starred == starred)
                        writer.acknowledge(action, target.copy(starred = starred))
                        check(writer.mailbox().getValue(target.id).starred == starred)
                        SystemClock.elapsedRealtime() - started
                    }.sorted()
                    Log.i("MailRestore", "$label starMedianMs=${times[5]} starMaxMs=${times.last()}")
                }
                withStore { reader -> check(reader.mailbox().getValue(1).starred) }
                if (size >= 1_000) withStore { writer ->
                    check(writer.cursor() == size.toString())
                    val target = checkNotNull(writer.message(2))
                    val action = PendingAction("concurrent-star", target.id, "star", true)
                    val firstRead = CountDownLatch(1)
                    val executor = Executors.newSingleThreadExecutor()
                    try {
                        val write = executor.submit<Pair<Long, Long>> {
                            check(firstRead.await(30, TimeUnit.SECONDS))
                            val started = SystemClock.elapsedRealtime()
                            writer.saveSettings(Settings(theme = "dark"))
                            val starStarted = SystemClock.elapsedRealtime()
                            writer.queue(action, target)
                            writer.acknowledge(action, target.copy(starred = true))
                            (starStarted - started) to (SystemClock.elapsedRealtime() - starStarted)
                        }
                        withStore(firstRead) { reader ->
                            val started = SystemClock.elapsedRealtime()
                            val rows = reader.summaries()
                            val elapsed = SystemClock.elapsedRealtime() - started
                            val (settingsMs, starMs) = write.get(30, TimeUnit.SECONDS)
                            Log.i("MailRestore", "$label scanMs=$elapsed writerMs=$settingsMs concurrentStarMs=$starMs")
                            check(rows.size == size && rows.single { it.id == target.id }.starred)
                            check(writer.settings().theme == "dark" && writer.pending().isEmpty())
                            check(reader.mailbox().getValue(target.id).starred)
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
