package com.cloudmail.app

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import io.ktor.client.engine.mock.respond
import io.ktor.http.headersOf
import kotlin.test.*

class MailPerformanceTest {
    @Test fun localActionsAndDetailUpdatesKeepCommittedMailPreviewsWarm() {
        HttpClient(testEngine { error("Offline test") }).use { client ->
            var decryptions = 0
            val base = TestPlatform(client)
            val platform = object : PlatformServices by base {
                override fun decrypt(bytes: ByteArray): ByteArray {
                    decryptions++
                    return base.decrypt(bytes)
                }
            }
            val store = MailStore(platform).apply { owner = "synthetic" }
            val accounts = listOf(Account(1, "reader@example.invalid"))
            val messages = (1L..1_000L).map { Message(it, 1, subject = "Letter $it") }
            store.merge(SyncPage(messages, accounts, "first", false, reset = true))
            val original = store.mailbox()
            val target = messages.last()
            val read = PendingAction("read-1000", target.id, "read", true)
            val star = PendingAction("star-1000", target.id, "star", true)
            decryptions = 0
            store.queue(read, target.copy(read = true))
            val marked = store.mailbox()
            store.queue(star, target.copy(read = true, starred = true))
            store.acknowledge(read, target.copy(read = true))
            val starred = store.mailbox()
            store.saveMessage(target.copy(subject = "Revised", read = true, html = "<p>Body</p>"))
            val revised = store.mailbox()
            store.acknowledge(star, target.copy(deleted = true))
            val deleted = store.mailbox()
            assertFalse(original.getValue(target.id).read)
            assertTrue(marked.getValue(target.id).read)
            assertFalse(marked.getValue(target.id).starred)
            assertTrue(starred.getValue(target.id).starred)
            assertEquals("Revised", revised.getValue(target.id).subject)
            assertTrue(revised.getValue(target.id).html.isEmpty())
            assertTrue(revised.getValue(target.id).starred)
            assertTrue(deleted.getValue(target.id).deleted)
            assertEquals("", deleted.getValue(target.id).subject)
            assertEquals(1_000, deleted.size)
            assertTrue(decryptions < 20, "Warm updates decrypted $decryptions records")
        }
    }

    @Test fun incrementalPageDoesNotDecryptTheWholeMailboxAndSummariesBoundRetainedBodies() {
        val client = HttpClient(testEngine { error("Network unused") })
        var decryptions = 0
        val platform = object : PlatformServices by TestPlatform(client) {
            override fun encrypt(bytes: ByteArray) = bytes
            override fun decrypt(bytes: ByteArray): ByteArray { decryptions++; return bytes }
        }
        try {
            val store = MailStore(platform).apply { owner = "synthetic" }
            val accounts = listOf(Account(1, "synthetic@example.com"))
            val text = "Synthetic text ".repeat(1000)
            val html = "<p>Synthetic HTML</p>".repeat(1000)
            store.merge(SyncPage((1L..500L).map { Message(it, 1, text = text, html = html) }, accounts, "initial", false, true))
            decryptions = 0
            store.merge(SyncPage(listOf(Message(500, 1, text = text, html = html, read = true)), accounts, "next", false))
            assertTrue(decryptions < 20, "A one-message update decrypted $decryptions records")
            val rows = store.summaries()
            assertEquals(500, rows.size)
            assertTrue(rows.all { it.html.isEmpty() && it.text.length <= 512 })
            assertEquals(html, store.message(500)?.html)
            assertEquals(text, store.message(500)?.text)
            assertTrue(store.message(500)!!.read)
        } finally { client.close() }
    }

    @Test fun batchedTombstonesDoNotRetainLargeCachedBodiesAcrossMerge() {
        HttpClient(testEngine { error("Network unused") }).use { client ->
            mergeHeapFixture(client, "tombstones") { platform ->
                val rows = 12
                val payload = 3 * 1024 * 1024
                val accounts = listOf(Account(1, "reader@example.invalid"))
                val large = (1L..rows.toLong()).map {
                    Message(it, 1, subject = "large-$it", html = "x".repeat(payload), cachedHtmlSource = "remote")
                }
                val initial = MailStore(platform).apply { owner = "heap-fixture" }
                initial.merge(SyncPage(large, accounts, "initial", false, reset = true))
                platform.baselineHeap()
                initial.merge(SyncPage((1L..rows.toLong()).map { Message(it, 0, deleted = true) }, accounts, "deleted", false))
                platform.finishMerge()
                assertEquals(rows, platform.largeDecryptions)
                assertTrue((1L..rows.toLong()).all { initial.message(it)?.html.isNullOrEmpty() })
                platform.assertBoundedGrowth(rows.toLong() * payload / 2)
            }
        }
    }

    @Test fun ordinaryUpdatesReuseLargeCachedInlineBodiesOneRowAtATime() {
        HttpClient(testEngine { error("Network unused") }).use { client ->
            mergeHeapFixture(client, "live-updates") { platform ->
                val rows = 12
                val payload = 3 * 1024 * 1024
                val accounts = listOf(Account(1, "reader@example.invalid"))
                val remote = "<p>remote</p>"
                val hydrated = (1L..rows.toLong()).map {
                    Message(it, 1, subject = "before-$it", html = "x".repeat(payload), cachedHtmlSource = remote)
                }
                val store = MailStore(platform).apply { owner = "heap-fixture" }
                store.merge(SyncPage(hydrated + Message(99, 1, subject = "stale"), accounts, "initial", false, reset = true))
                platform.baselineHeap()
                store.merge(SyncPage(hydrated.map { it.copy(subject = "after-${it.id}", html = remote, cachedHtmlSource = "") }, accounts, "updated", false))
                platform.finishMerge()
                assertEquals(rows, platform.largeDecryptions)
                for (row in hydrated) {
                    val merged = store.message(row.id)
                    assertEquals("after-${row.id}", merged?.subject)
                    assertEquals(row.html, merged?.html)
                    assertEquals(remote, merged?.cachedHtmlSource)
                }
                platform.assertBoundedGrowth(rows.toLong() * payload / 2)

                store.merge(SyncPage(hydrated.map { it.copy(subject = "reset-${it.id}", html = remote, cachedHtmlSource = "") }, accounts, "reset", false, reset = true))
                assertNull(store.message(99))
                for (row in hydrated) {
                    val merged = store.message(row.id)
                    assertEquals("reset-${row.id}", merged?.subject)
                    assertEquals(row.html, merged?.html)
                    assertEquals(remote, merged?.cachedHtmlSource)
                }
            }
        }
    }

    class MergeHeapPlatform(client: HttpClient, private val operation: String) : PlatformServices by TestPlatform(client) {
        var largeDecryptions = 0
            private set
        private var baseline = 0L
        private var maximumGrowth = 0L
        private var startedAt = 0L
        private var mergeNs = 0L
        private var measuring = false
        override fun encrypt(bytes: ByteArray) = bytes
        override fun decrypt(bytes: ByteArray): ByteArray {
            if (measuring && bytes.size > 100_000) {
                largeDecryptions++
                System.gc(); System.gc()
                maximumGrowth = maxOf(maximumGrowth, usedHeap() - baseline)
            }
            return bytes
        }
        fun baselineHeap() {
            System.gc(); System.gc()
            baseline = usedHeap()
            maximumGrowth = 0
            largeDecryptions = 0
            measuring = true
            startedAt = System.nanoTime()
        }
        fun finishMerge() {
            measuring = false
            mergeNs = System.nanoTime() - startedAt
        }
        fun assertBoundedGrowth(limit: Long) {
            println("MERGE_HEAP,$operation,max_growth_bytes,$maximumGrowth,large_decryptions,$largeDecryptions,merge_ns,$mergeNs")
            assertTrue(maximumGrowth < limit, "Merge retained $maximumGrowth bytes while reading cached bodies")
        }
        private fun usedHeap() = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    }

    private fun mergeHeapFixture(client: HttpClient, operation: String, block: (MergeHeapPlatform) -> Unit) {
        block(MergeHeapPlatform(client, operation))
    }

    @Test fun repositoryEncryptionRunsOffCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        val page = SyncPage(listOf(Message(1, 1, text = "Synthetic")), listOf(Account(1, "synthetic@example.com")), "cursor", false, true)
        val client = HttpClient(testEngine { respond("{\"code\":200,\"data\":${MailJson.encodeToString(page)}}", headers = headersOf("Content-Type", "application/json")) })
        var encryptedOnCaller = false
        val platform = object : PlatformServices by TestPlatform(client) {
            override val cacheDispatcher = Dispatchers.Default
            override fun encrypt(bytes: ByteArray): ByteArray {
                if (Thread.currentThread() === caller) encryptedOnCaller = true
                return bytes
            }
            override fun decrypt(bytes: ByteArray) = bytes
        }
        try {
            val store = MailStore(platform).apply { owner = "synthetic" }
            var progress = 0
            MailRepository(store) { ApiClient(client, "https://fixture.invalid") { "synthetic" } }.sync { progress = it }
            assertFalse(encryptedOnCaller)
            assertEquals(1, progress)
            assertEquals("cursor", store.cursor())
        } finally { client.close() }
    }
}
