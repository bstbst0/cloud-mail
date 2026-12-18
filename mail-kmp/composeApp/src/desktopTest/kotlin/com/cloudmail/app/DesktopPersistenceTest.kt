package com.cloudmail.app

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.cloudmail.db.MailDatabase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.*

class DesktopPersistenceTest {
    @Test fun legacyScanDetectsLogoutAndRepeatedResetsNeverMixRows() {
        val directory = Files.createTempDirectory("mail-legacy")
        val url = "jdbc:sqlite:${directory.resolve("mail.db")}?journal_mode=WAL"
        val base = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        val writeDriver = JdbcSqliteDriver(url)
        val readDriver = JdbcSqliteDriver(url)
        try {
            MailDatabase.Schema.create(writeDriver)
            val writer = MailStore(object : PlatformServices by base {
                override fun databaseDriver() = writeDriver
            }).apply { owner = "reader" }
            val accounts = listOf(Account(1, "reader@example.invalid"))
            fun replace(version: String): List<Message> {
                val rows = (1L..130L).map { Message(it, 1, subject = "$version $it") }
                writer.merge(SyncPage(rows, accounts, version, false, reset = true))
                return rows
            }
            var onRead: (() -> Unit)? = null
            val reader = MailStore(object : PlatformServices by base {
                override fun databaseDriver() = readDriver
                override fun decrypt(bytes: ByteArray): ByteArray {
                    onRead?.invoke()
                    return base.decrypt(bytes)
                }
            }).apply { owner = writer.owner }
            replace("legacy")
            MailDatabase(writeDriver).cacheQueries.clearKind(writer.owner, "revision")
            onRead = {
                onRead = null
                writer.clear()
            }
            assertTrue(reader.summaries().isEmpty(), "Logout interrupted a cache without a revision")
            assertNull(onRead)
            assertTrue(reader.mailbox().isEmpty())

            replace("first")
            var latest = emptyList<Message>()
            var reads = 0
            onRead = {
                // 128 small envelopes fit in a slice. Interrupt both scan attempts.
                when (++reads) {
                    1 -> replace("second")
                    129 -> latest = replace("third")
                }
            }
            val result = reader.summaries()
            assertEquals(130, latest.size)
            assertEquals(latest, result.sortedBy { it.id })
        } finally {
            readDriver.close()
            writeDriver.close()
            base.httpClient().close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun foregroundActionsAndBackgroundPagesCommitTogetherOnSeparateConnections() {
        val directory = Files.createTempDirectory("cloud-mail-writers")
        val url = "jdbc:sqlite:${directory.resolve("mail.db")}?journal_mode=WAL"
        val platform = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        val drivers = List(2) { JdbcSqliteDriver(url) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            MailDatabase.Schema.create(drivers.first())
            val (foreground, background) = drivers.map { driver ->
                MailStore(object : PlatformServices by platform {
                    override fun databaseDriver() = driver
                }).apply { owner = "same-owner" }
            }
            val accounts = listOf(Account(1, "reader@example.invalid"))
            val original = Message(1, 1, subject = "Initial", text = "original")
            foreground.merge(SyncPage(listOf(original), accounts, "0", false))
            val repo = MailRepository(foreground) { error("Offline") }
            val barrier = CyclicBarrier(2)
            for (step in 1..20) {
                val updated = original.copy(subject = "Updated $step", text = "Body $step")
                val sync = pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    background.merge(SyncPage(listOf(updated), accounts, "$step", false))
                }
                val action = pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    repo.action(original, "star", step % 2 == 1, "star-$step")
                }
                sync.get(10, TimeUnit.SECONDS)
                action.get(10, TimeUnit.SECONDS)
                assertEquals(updated.copy(starred = step % 2 == 1), foreground.message(1))
                assertEquals("$step", foreground.cursor())
                assertEquals((1L..step.toLong()).toList(), background.pending().map { it.sequence })
            }
            repo.action(original, "star", true, "star-20")
            assertFalse(foreground.message(1)!!.starred)
            assertEquals(20, foreground.pending().size)
            background.merge(SyncPage(emptyList(), accounts, "reset", false, reset = true))
            repo.action(original, "read", true, "stale-after-reset")
            assertNull(foreground.message(1))
            assertEquals(20, foreground.pending().size)
            background.merge(SyncPage(listOf(original), accounts, "back", false))
            background.merge(SyncPage(emptyList(), emptyList(), "revoked", false))
            repo.action(original, "read", true, "stale")
            assertNull(foreground.message(1))
            assertTrue(foreground.pending().isEmpty())
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(10, TimeUnit.SECONDS)
            drivers.forEach { it.close() }
            platform.httpClient().close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun memoryOnlyTransactionsAreIsolatedAcrossThreadsAndReleaseAfterRollback() {
        val base = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        val executor = Executors.newSingleThreadExecutor()
        try {
            base.databaseDriver().use { driver ->
                val store = MailStore(object : PlatformServices by base {
                    override fun databaseDriver() = driver
                }).apply { owner = "synthetic" }
                val db = MailDatabase(driver)
                val started = CountDownLatch(1)
                val writer = db.transactionWithResult<Future<Boolean>> {
                    store.saveSettings(Settings(theme = "dark"))
                    val update = executor.submit<Boolean> {
                        val outer = driver.currentTransaction()
                        started.countDown()
                        store.saveDraft(Draft("independent", 1, subject = "Kept"))
                        outer == null
                    }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    rollback(update)
                }
                assertTrue(writer.get(5, TimeUnit.SECONDS), "A different thread joined the rolled-back transaction")
                assertEquals(Settings(), store.settings())
                assertEquals("Kept", store.draft("independent")?.subject)
                store.saveSettings(Settings(theme = "light"))
                assertEquals("light", store.settings().theme)
            }
        } finally {
            executor.shutdownNow()
            base.httpClient().close()
        }
    }

    @Test fun lastChunkedRowBelongsToTheSnapshotThatReturnedTheFirstRow() {
        val directory = Files.createTempDirectory("mail-snapshot")
        val url = "jdbc:sqlite:${directory.resolve("mail.db")}?journal_mode=WAL"
        val base = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        val readDriver = JdbcSqliteDriver(url)
        val writeDriver = JdbcSqliteDriver(url)
        try {
            MailDatabase.Schema.create(writeDriver)
            val writer = MailStore(object : PlatformServices by base {
                override fun databaseDriver() = writeDriver
            }).apply { owner = "reader" }
            var concurrentCommit: (() -> Unit)? = null
            val reader = MailStore(object : PlatformServices by base {
                override fun databaseDriver() = readDriver
                override fun decrypt(bytes: ByteArray): ByteArray {
                    concurrentCommit?.let { commit ->
                        concurrentCommit = null
                        commit()
                    }
                    return base.decrypt(bytes)
                }
            }).apply { owner = "reader" }
            val accounts = listOf(Account(1, "reader@example.invalid"))
            val first = Message(1, 1, subject = "previous")
            val last = Message(2, 1, subject = "previous", html = "a".repeat(1_048_576))
            val updated = first.copy(subject = "current")
            for (replacement in listOf("b".repeat(1_048_576), "small", null)) {
                val next = listOfNotNull(updated, replacement?.let { last.copy(subject = "current", html = it) })
                writer.merge(SyncPage(listOf(first, last), accounts, "before", false, reset = true))
                concurrentCommit = { writer.merge(SyncPage(next, accounts, "after", false, reset = true)) }
                val snapshot = reader.messages().sortedBy { it.id }
                assertNull(concurrentCommit)
                assertEquals(listOf("previous", "previous"), snapshot.map { it.subject })
                assertTrue(last.html == snapshot.last().html)
                assertEquals(next.map { it.subject }, reader.messages().sortedBy { it.id }.map { it.subject })

                writer.merge(SyncPage(listOf(first, last), accounts, "before", false, reset = true))
                concurrentCommit = { writer.merge(SyncPage(next, accounts, "after", false, reset = true)) }
                assertEquals(next.map { it.summary() }, reader.summaries().sortedBy { it.id })
                assertNull(concurrentCommit)
            }
        } finally {
            readDriver.close()
            writeDriver.close()
            base.httpClient().close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun publishedPagesReusePreviewsAndApplyUpdatesInCommitOrder() {
        val base = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        var decryptions = 0
        val store = MailStore(object : PlatformServices by base {
            override fun decrypt(bytes: ByteArray): ByteArray {
                decryptions++
                return base.decrypt(bytes)
            }
        }).apply { owner = "reader" }
        val accounts = listOf(Account(1, "reader@example.invalid"))
        val original = Message(1, 1, text = "Original", html = "<p>Original</p>")
        store.merge(SyncPage(listOf(original), accounts, "first", true, reset = true))
        val first = store.mailbox()
        store.merge(SyncPage(listOf(original.copy(text = "Changed"), Message(2, 1)), accounts, "second", true))
        store.merge(SyncPage(listOf(original.copy(text = "Latest"), Message(2, 0, deleted = true)), accounts, "third", false))
        decryptions = 0
        val current = store.mailbox()
        assertEquals(0, decryptions)
        assertEquals("Original", first.getValue(1).text)
        assertEquals(1, first.size)
        assertEquals("Latest", current.getValue(1).text)
        assertTrue(current.getValue(1).html.isEmpty())
        assertTrue(current.getValue(2).deleted)
        assertSame(current, store.mailbox())
        store.merge(SyncPage(emptyList(), emptyList(), "revoked", false))
        assertTrue(store.mailbox().isEmpty())
        base.httpClient().close()
    }

    @Test fun warmSummariesTrackChangesFromOtherConnectionsAndNeverCrossSessions() {
        val directory = Files.createTempDirectory("mail-index")
        val file = directory.resolve("mail.db").toFile()
        val base = TestPlatform(io.ktor.client.HttpClient(testEngine { error("Network unused") }))
        val opened = mutableListOf<SqlDriver>()
        val platform = object : PlatformServices by base {
            override fun databaseDriver(): SqlDriver {
                val fresh = !file.exists()
                return JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}").also {
                    opened += it
                    if (fresh) MailDatabase.Schema.create(it)
                }
            }
        }
        try {
            val reader = MailStore(platform).apply { owner = "first" }
            val writer = MailStore(platform).apply { owner = "first" }
            val accounts = listOf(Account(1, "user@example.invalid"))
            val mail = Message(2, 1, text = "Saved", html = "<p>Saved</p>")
            writer.merge(SyncPage(listOf(mail), accounts, "initial", false))
            val initial = reader.mailbox()
            assertEquals(mail.summary(), initial[2])
            writer.merge(SyncPage(emptyList(), accounts, "quiet", false))
            assertSame(initial, reader.mailbox())
            writer.saveMessage(mail.copy(text = "Edited"))
            reader.merge(SyncPage(listOf(Message(3, 1)), accounts, "continue", true))
            assertEquals("Edited", reader.mailbox()[2]?.text)
            val action = PendingAction("read-message", 2, "read", true)
            reader.queue(action, mail.copy(read = true))
            assertTrue(reader.mailbox().getValue(2).read)
            writer.acknowledge(action, mail.copy(starred = true))
            assertTrue(reader.mailbox().getValue(2).starred)
            reader.owner = "second"
            assertTrue(reader.mailbox().isEmpty())
            reader.owner = "first"
            assertTrue(reader.mailbox().getValue(2).starred)
            writer.merge(SyncPage(emptyList(), emptyList(), "revoked", false))
            assertTrue(reader.mailbox().isEmpty())
            writer.merge(SyncPage(listOf(mail), accounts, "reset", false, true))
            assertEquals(mail.summary(), reader.mailbox()[2])
            writer.clear()
            assertTrue(reader.mailbox().isEmpty())
        } finally {
            opened.forEach { it.close() }
            base.httpClient().close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun encryptedOfflineMailDraftAndQueueSurviveDatabaseReopen() {
        val directory = Files.createTempDirectory("cloudmail-offline-fixture")
        val file = directory.resolve("mail.db").toFile()
        // Reuse the recovered key, as an OS vault would, but exercise the real
        // desktop authenticated cipher and an actual on-disk SQLite database.
        val cipher = DesktopPlatform()
        val opened = mutableListOf<SqlDriver>()
        val platform = object : PlatformServices by cipher {
            override fun databaseDriver(): SqlDriver {
                val fresh = !file.exists()
                return JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}").also {
                    opened += it
                    if (fresh) MailDatabase.Schema.create(it)
                }
            }
        }
        try {
            val ownerKey = "https://fixture.example#1"
            val body = "Private offline fixture body 93"
            val message = Message(7, 1, subject = "Offline fixture", text = body, html = "<p>$body</p>",
                attachments = listOf(Attachment(9, "fixture.txt", "text/plain", 8)))
            val first = MailStore(platform).apply { this.owner = ownerKey }
            first.merge(SyncPage(listOf(message), listOf(Account(1, "reader@example.com")), "persisted-cursor", false, true))
            first.saveDraft(Draft("draft", 1, to = "recipient@example.com", text = "Private unfinished fixture",
                attachments = listOf(OutgoingAttachment("draft.txt", "text/plain", "ZHJhZnQ="))))
            first.queue(PendingAction("offline-operation", 7, "read", true), message.copy(read = true))
            opened.removeAt(0).close()
            assertFalse(file.readBytes().decodeToString().contains(body))

            val restored = MailStore(platform).apply { this.owner = ownerKey }
            assertEquals("persisted-cursor", restored.cursor())
            assertEquals(body, restored.messages().single().text)
            assertEquals("<p>$body</p>", restored.messages().single().html)
            assertEquals("fixture.txt", restored.messages().single().attachments.single().name)
            assertTrue(restored.messages().single().read)
            assertEquals("offline-operation", restored.pending().single().operationId)
            assertEquals("ZHJhZnQ=", restored.drafts().single().attachments.single().contentBase64)
            restored.owner = "https://fixture.example#2"
            assertTrue(restored.messages().isEmpty()); assertTrue(restored.drafts().isEmpty()); assertNull(restored.cursor())
            restored.owner = ownerKey; restored.clear()
            opened.removeAt(0).close()
            val signedOut = MailStore(platform).apply { this.owner = ownerKey }
            assertTrue(signedOut.messages().isEmpty()); assertTrue(signedOut.pending().isEmpty()); assertTrue(signedOut.drafts().isEmpty())
        } finally {
            opened.forEach { it.close() }
            directory.toFile().deleteRecursively()
        }
    }
}
