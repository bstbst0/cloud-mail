package com.cloudmail.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * From mail-kmp on Linux, with JDK 21:
 * CLOUD_MAIL_SCALE=1 xvfb-run -a ./gradlew --dependency-verification=strict :composeApp:desktopTest --tests '*MailboxScaleTest' --rerun
 *
 * Read MAILBOX_SCALE rows in the JUnit XML under composeApp/build/test-results/desktopTest.
 * Each row is a total for the indicated number of calls. Allocations cover the calling
 * JVM thread only (-1 if unavailable). Divide total_ns by calls for average page
 * time. Each trial uses a fresh database. No wall-clock threshold gates correctness.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailboxScaleTest {
    private val accounts = listOf(Account(1, "reader@example.invalid"), Account(2, "other@example.invalid"))
    private val padding = "Synthetic mailbox fixture. ".repeat(32)

    @Test
    fun encryptedMailboxAtThreeScales() {
        assumeTrue("Set CLOUD_MAIL_SCALE=1 to run mailbox benchmarks", System.getenv("CLOUD_MAIL_SCALE") == "1")
        println("JVM ${Runtime.version()}, ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, " +
            "max heap ${Runtime.getRuntime().maxMemory()} bytes, page size $PAGE_SIZE")
        println("MAILBOX_SCALE,trial,messages,operation,calls,total_ns,thread_alloc_bytes," +
            "encryptions,decryptions,decrypted_bytes,db_bytes")
        exercise(size = 1_000, trial = 0) // Unreported warm-up with the same correctness checks.
        for (trial in 1..3) {
            for (size in listOf(100, 1_000, 10_000)) exercise(size, trial)
        }
    }

    private fun exercise(size: Int, trial: Int) {
        val directory = Files.createTempDirectory("mailbox-scale-").toFile()
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        try {
            HttpClient(testEngine { throw IOException("Synthetic offline transport") }).use { client ->
                MailboxScaleFixture(client, directory.resolve("mail.db"), size, trial).use { fixture ->
                    populate(fixture, size)
                    fixture.reopen()
                    checkReads(fixture, size)
                    checkPolling(fixture, size, scheduler)
                    checkOfflineViewModel(fixture, size, scheduler)
                    checkWarmUpdates(fixture, size)
                }
            }
        } finally {
            Dispatchers.resetMain()
            check(directory.deleteRecursively())
        }
    }

    private fun message(id: Int, revised: Boolean): Message {
        val account = if (id % 4 == 2) accounts.last() else accounts.first()
        val subject = if (revised) "Updated #$id" else "Message #$id"
        // Four matches per 20 beyond the preview: one eligible, one other account,
        // one sent, and one already read.
        val suffix = if (id % 20 in 1..4) "MailboxNeedle" else "End"
        val body = "$subject $padding $suffix"
        val rich = id % 10 == 0
        val image = "cid:cloud-mail-$id"
        return Message(
            id = id.toLong(), accountId = account.id, to = listOf(account.email),
            fromAddress = "sender-${id % 17}@example.invalid", subject = subject,
            text = body, html = "<p>$body</p>" + if (rich) "<img src=\"$image\">" else "",
            receivedAt = Instant.ofEpochSecond(1_700_000_000L + id / 2).toString(),
            folder = if (id % 5 == 3) "sent" else "inbox",
            read = id % 4 == 0, starred = revised,
            attachments = if (rich) listOf(Attachment(id.toLong(), "note.txt", "text/plain", 16)) else emptyList(),
            inlineAttachments = if (rich) listOf(InlineAttachment(id.toLong(), "icon.png", "image/png", 64, image)) else emptyList(),
        )
    }

    private fun populate(fixture: MailboxScaleFixture, size: Int) {
        val store = MailStore(fixture).apply { owner = OWNER }
        fun mergePages(firstId: Int, revised: Boolean) {
            fixture.batch(if (revised) "steady_merge" else "initial_merge") {
                for (first in firstId..size step PAGE_SIZE) {
                    val last = first + PAGE_SIZE - 1
                    val page = SyncPage(
                        (first..last).map { message(it, revised) }, accounts,
                        cursor = if (revised) "updated-$last" else "initial-$last",
                        hasMore = last < size, reset = first == 1 && !revised,
                    )
                    val before = fixture.decryptions
                    time { store.merge(page) }
                    // Reuse MailPerformanceTest's bounded-decryption guard at every scale.
                    val reads = fixture.decryptions - before
                    assertTrue(reads < 20, "Page ending at $last of $size decrypted $reads records")
                }
            }
        }
        mergePages(1, revised = false)
        assertTrue(fixture.encryptions >= size, "Fewer encrypted records than messages")
        assertEquals("initial-$size", store.cursor())
        val ids = fixture.measure("message_ids") { store.messageIds() }
        assertTrue(ids == (1L..size.toLong()).toSet(), "Initial sync missed message IDs")
        mergePages(size - UPDATED_MESSAGES + 1, revised = true)
        assertEquals("updated-$size", store.cursor())
    }

    private fun checkReads(fixture: MailboxScaleFixture, size: Int) {
        val store = MailStore(fixture).apply { owner = OWNER }
        // Cold is the first lookup after reopening SQLite, with the OS page cache intact.
        val cold = fixture.measure("detail_cold") { store.message(size.toLong()) }
        assertTrue(fixture.decryptions in 1..19, "Cold detail must decrypt a bounded number of records")
        val warm = fixture.measure("detail_warm") { store.message(size.toLong()) }
        assertTrue(cold == message(size, revised = true), "Reopened detail lost content or an update")
        assertTrue(warm == cold, "Repeated detail lookup differed")
        assertEquals("updated-$size", store.cursor())
        assertEquals(accounts, store.accounts().sortedBy { it.id })

        val rows = fixture.measure("summaries") { store.summaries() }
        assertEquals(size, rows.size)
        assertTrue(rows.map { it.id }.toSet() == (1L..size.toLong()).toSet(), "Missing or duplicate summaries")
        assertTrue(rows.all {
            it.text.length <= 512 && it.html.isEmpty() && it.inlineAttachments.isEmpty() &&
                it.cachedHtmlSource.isEmpty() && it.starred == (it.id > size - UPDATED_MESSAGES)
        }, "Unexpected summary content or stale flags")
        assertTrue(cold.text.take(512) == rows.single { it.id == size.toLong() }.text, "Stale detail preview")
    }

    private fun checkPolling(fixture: MailboxScaleFixture, size: Int, scheduler: TestCoroutineScheduler) {
        val store = MailStore(fixture).apply { owner = OWNER }
        val changes = (size - PAGE_SIZE + 1..size).map { message(it, revised = true) }
        for ((operation, messages) in listOf("poll_empty" to emptyList(), "poll_existing" to changes)) {
            val page = MailJson.encodeToString(SyncPage(messages, accounts, "poll-$operation", false))
            HttpClient(testEngine { respond("""{"code":200,"data":$page}""") }).use { client ->
                val repository = MailRepository(store) { ApiClient(client, SERVER) { "synthetic" } }
                val arrived = fixture.measure(operation) {
                    val result = CoroutineScope(Dispatchers.Main).async { repository.sync() }
                    scheduler.runCurrent()
                    result.getCompleted()
                }
                assertTrue(arrived.isEmpty(), "Polling existing mail produced a new-mail alert")
                assertTrue(fixture.decryptions < 20, "A $operation poll decrypted ${fixture.decryptions} records")
            }
        }
    }

    private fun checkOfflineViewModel(fixture: MailboxScaleFixture, size: Int, scheduler: TestCoroutineScheduler) {
        val session = Session("synthetic", 1, accounts.first().email, Long.MAX_VALUE)
        fixture.putSecret("server", SERVER)
        fixture.putSecret("session", MailJson.encodeToString(session))
        val model = MailViewModel(fixture)
        try {
            // Let the automatic refresh fail offline. Advance the debounce and HTTP
            // retry delays in virtual time, keeping the actual cache work on this thread.
            scheduler.advanceTimeBy(2_000)
            assertFalse(model.state.value.loading)
            assertTrue(model.state.value.offline)
            val inbox = fixture.measure("inbox_list") {
                model.setAccount(accounts.first().id)
                scheduler.runCurrent()
                model.state.value.messages
            }
            val expected = (size downTo 1).filter { it % 4 != 2 && it % 5 != 3 }.map(Int::toLong)
            assertTrue(expected == inbox.map { it.id }, "Incorrect account, folder or inbox order")
            assertTrue(fixture.decryptions < 20, "A warm folder change decrypted ${fixture.decryptions} records")

            val search = fixture.measure("offline_search") {
                model.search("in:inbox mailboxneedle", read = false)
                scheduler.advanceTimeBy(2_000)
                model.state.value
            }
            assertFalse(search.searching)
            assertTrue(search.offline)
            assertEquals((1L..size.toLong() step 20).toList(), search.messages.map { it.id }.sorted())
            model.search("mailboxneedle", read = false)
            scheduler.advanceTimeBy(2_000)
            val all = model.state.value
            assertTrue(all.offline)
            assertFalse(all.searching)
            assertEquals((size downTo 1).filter { it % 20 == 1 || it % 20 == 3 }.map(Int::toLong),
                all.messages.map { it.id })
        } finally {
            model.dispose()
            scheduler.runCurrent()
        }
    }

    private fun checkWarmUpdates(fixture: MailboxScaleFixture, size: Int) {
        val store = MailStore(fixture).apply { owner = OWNER }
        val id = size.toLong()
        val original = message(size, revised = true)
        val action = PendingAction("unstar-$size", id, "star", false)
        val updated = original.copy(starred = false)
        val before = store.mailbox()
        val after = fixture.measure("unstar_and_acknowledge") {
            store.queue(action, updated)
            val optimistic = store.mailbox()
            store.acknowledge(action, updated)
            optimistic to store.mailbox()
        }
        assertTrue(before.getValue(id).starred)
        assertEquals(updated.summary(), after.first[id])
        assertEquals(updated.summary(), after.second[id])
        assertEquals(size, after.second.size)
        assertTrue(fixture.decryptions < 20, "Updating one star decrypted ${fixture.decryptions} records")
    }

    private companion object {
        const val SERVER = "https://mailbox-scale.invalid"
        const val OWNER = "$SERVER#1"
        const val PAGE_SIZE = 5 // ApiClient.sync limit
        const val UPDATED_MESSAGES = 10 * PAGE_SIZE
    }
}
