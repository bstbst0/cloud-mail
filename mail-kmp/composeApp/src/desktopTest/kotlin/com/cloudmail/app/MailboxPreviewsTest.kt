package com.cloudmail.app

import com.cloudmail.db.MailDatabase
import io.ktor.client.HttpClient
import kotlin.test.*

class MailboxPreviewsTest {
    private val accounts = listOf(Account(1, "reader@example.invalid"), Account(2, "other@example.invalid"))
    private val ids = (1L..1_000L).map { it * 100_003 }
    private val original = ids.mapIndexed { i, id ->
        Message(id, if (i % 3 == 0) 2 else 1, subject = "Private subject $id",
            text = "A".repeat(513) + "end-$id", html = "<p>HTML $id</p>")
    }

    private class Device(client: HttpClient) : PlatformServices by TestPlatform(client), AutoCloseable {
        override val persistMailboxPreviews = true
        private val driver = memoryMailDriver()
        override fun databaseDriver() = driver
        val queries = MailDatabase(driver).cacheQueries
        private val codec = TestPlatform(client)
        var reads = 0
        var onRead: (() -> Unit)? = null
        var onWrite: (() -> Unit)? = null

        override fun decrypt(bytes: ByteArray): ByteArray {
            reads++
            onRead?.invoke()
            return codec.decrypt(bytes)
        }

        override fun encrypt(bytes: ByteArray): ByteArray {
            onWrite?.invoke()
            return codec.encrypt(bytes)
        }

        fun open(partition: String = "reader") = MailStore(this).apply { owner = partition }
        override fun close() = driver.close()
    }

    private fun exercise(test: Device.() -> Unit) {
        HttpClient(testEngine { error("Offline") }).use { client -> Device(client).use { it.test() } }
    }

    private fun seed(store: MailStore) {
        original.chunked(90).forEachIndexed { index, page ->
            store.merge(SyncPage(page, accounts, "page-$index", page.last().id != ids.last(), reset = index == 0))
        }
    }

    @Test fun sparseMailReopensWithFewDecryptionsAndFullBodiesRemainSearchable() = exercise {
        seed(open())
        reads = 0
        val reader = open()
        val rows = reader.mailbox()
        assertEquals(original.map { it.summary() }.associateBy { it.id }, rows)
        assertTrue(reads in 1..14, "Cold mailbox decrypted $reads records")
        assertEquals(original.last(), reader.message(ids.last()))
        assertEquals(ids.last(), reader.summaries(MailSearch("end-${ids.last()}")).single().id)
        assertTrue(open("other").mailbox().isEmpty())
        val pages = queries.entries(524288, "reader", "preview-v1").executeAsList()
        assertTrue(pages.isNotEmpty())
        assertTrue(pages.all { it.byteCount in 1..524288 && !it.payload.decodeToString().contains("Private subject") })
        reader.clear()
        assertTrue(queries.entryIds("reader", "preview-v1").executeAsList().isEmpty())
    }

    @Test fun changesBetweenBatchesAndQueuedFlagsSurviveReopenAndRespectRevocation() = exercise {
        val writer = open()
        seed(writer)
        val first = original[5]
        val read = PendingAction("read", first.id, "read", true)
        writer.queue(read, first)
        assertTrue(open().mailbox().getValue(first.id).read)
        val additions = (1..120).map { Message(ids[40] + it, 1, subject = "Inserted $it") }
        val update = listOf(first.copy(subject = "New"), Message(ids.last(), 0, deleted = true)) + additions.reversed()
        writer.merge(SyncPage(update, accounts, "insert", false))
        val changed = open().mailbox()
        assertEquals(original.size + additions.size, changed.size)
        assertEquals("New", changed.getValue(first.id).subject)
        assertTrue(changed.getValue(first.id).read)
        assertEquals(Message(ids.last(), 2, deleted = true), changed[ids.last()])
        assertTrue(additions.all { changed[it.id] == it })
        writer.acknowledge(read, first.copy(starred = true))
        assertTrue(open().mailbox().getValue(first.id).starred)
        writer.merge(SyncPage(emptyList(), accounts.take(1), "removed", false))
        assertTrue(open().mailbox().values.all { it.accountId == 1L })
        assertEquals(writer.summaries().associateBy { it.id }, open().mailbox())
        writer.merge(SyncPage(listOf(first), accounts.take(1), "reset", false, reset = true))
        assertEquals(mapOf(first.id to first.summary()), open().mailbox())
    }

    @Test fun matchingAcknowledgementAndSyncDoNotRewritePagesOrDiscardNewBodies() = exercise {
        val writer = open()
        seed(writer)
        val row = original.first()
        val action = PendingAction("star", row.id, "star", true)
        writer.queue(action, row)
        val token = queries.mailboxRevision("reader").executeAsOne()
        var writes = 0
        onWrite = { writes++ }
        val acknowledged = row.copy(starred = true)
        writer.acknowledge(action, acknowledged)
        assertEquals(0, writes)
        assertTrue(writer.pending().isEmpty())
        writer.merge(SyncPage(listOf(acknowledged), accounts, "confirmed", false))
        assertEquals("confirmed", writer.cursor())
        assertContentEquals(token, queries.mailboxRevision("reader").executeAsOne())
        assertEquals(acknowledged.summary(), open().mailbox()[row.id])
        val read = PendingAction("read", row.id, "read", true)
        writer.queue(read, acknowledged)
        val edited = acknowledged.copy(read = true, html = "Changed body")
        writer.acknowledge(read, edited)
        assertEquals(edited, open().message(row.id))
        assertEquals(edited.summary(), open().mailbox()[row.id])
    }

    @Test fun corruptMissingAndLegacyPagesRebuildFromAuthoritativeRows() = exercise {
        val writer = open()
        seed(writer)
        val expected = original.map { it.summary() }.associateBy { it.id }
        val first = queries.entryIds("reader", "preview-v1").executeAsList().first()
        queries.upsert("reader", "preview-v1", first, byteArrayOf(1, 2))
        assertEquals(expected, open().mailbox())
        queries.remove("reader", "preview-v1", first)
        assertEquals(expected, open().mailbox())
        val legacy = MailStore(object : PlatformServices by this {
            override val persistMailboxPreviews = false
        }).apply { owner = "reader" }
        val changed = original.first().copy(subject = "Updated in older client")
        legacy.saveMessage(changed)
        assertEquals(changed.summary(), open().mailbox().getValue(changed.id))
        reads = 0
        assertEquals(changed.summary(), open().mailbox().getValue(changed.id))
        assertTrue(reads in 1..14)
    }

    @Test fun resetDropsStalePagesAndNeverTransfersInlineContentOrActionsBetweenAddresses() = exercise {
        val store = open()
        seed(store)
        val prior = original.first().copy(html = "Private hydrated body", cachedHtmlSource = "cid:source")
        store.saveMessage(prior)
        store.queue(PendingAction("old-star", prior.id, "star", true), prior)
        val replacement = Message(prior.id, 1, subject = "New recipient", html = "cid:source")
        store.merge(SyncPage(listOf(replacement), accounts, "new", false, reset = true))
        val reader = open()
        assertTrue(reader.pending().isEmpty())
        assertEquals(replacement, reader.message(prior.id))
        assertEquals(mapOf(prior.id to replacement.summary()), reader.mailbox())
        assertEquals(setOf(prior.id), reader.messageIds())
    }

    @Test fun concurrentResetDuringDecryptionAndLogoutDuringBackfillCannotRepublishMail() = exercise {
        val writer = open()
        seed(writer)
        val replacement = Message(37, 1, subject = "New mailbox")
        onRead = {
            onRead = null
            writer.merge(SyncPage(listOf(replacement), accounts, "reset", false, reset = true))
        }
        assertEquals(mapOf(37L to replacement), open().mailbox())
        assertNull(onRead)
        queries.clearKind("reader", "preview-v1")
        onWrite = {
            onWrite = null
            writer.clear()
        }
        open().mailbox()
        assertNull(onWrite)
        assertTrue(open().mailbox().isEmpty())
        assertTrue(queries.entryIds("reader", "preview-v1").executeAsList().isEmpty())
        assertNull(queries.previewRevision("reader").executeAsOneOrNull())
    }
}
