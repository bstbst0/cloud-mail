@file:Suppress("DEPRECATION")

package com.cloudmail.app

import android.test.InstrumentationTestCase
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Exercise the SDK's real CursorWindow and Keystore with a synthetic cache partition. */
class LargeCacheTest : InstrumentationTestCase() {
    private val platform by lazy { AndroidPlatform(instrumentation.targetContext) }

    private fun withCache(test: (MailStore) -> Unit) {
        val owner = "https://fixture.invalid#${platform.randomId()}"
        platform.databaseDriver().use { driver ->
            val cache = MailStore(object : PlatformServices by platform {
                override fun databaseDriver() = driver
            }).apply { this.owner = owner }
            try {
                test(cache)
            } finally {
                cache.clearOwner(owner)
            }
        }
    }

    fun testLargeDraftReadAndReplace() = withCache { cache ->
        val file = OutgoingAttachment("synthetic.bin", "application/octet-stream", "QUJD".repeat(786_432))
        val draft = Draft("large", 1, attachments = listOf(file))
        cache.saveDraft(draft)
        check(draft == cache.draft(draft.id))
        check(draft == cache.drafts().single())
        val changed = draft.copy(attachments = emptyList())
        cache.saveDraft(changed)
        check(changed == cache.draft(draft.id))
        cache.deleteDraft(draft.id)
        check(cache.drafts().isEmpty())
    }

    fun testLargeMessageScanAndUpdate() = withCache { cache ->
        val message = Message(7, 1, html = "data:image/png;base64," + "QUJD".repeat(786_432))
        val page = SyncPage(listOf(message), listOf(Account(1, "reader@example.invalid")), "one", false)
        cache.merge(page)
        check(cache.summaries().single().html.isEmpty())
        check(cache.message(7) == message)
        cache.merge(page.copy(messages = listOf(message.copy(read = true)), cursor = "two"))
        check(cache.message(7) == message.copy(read = true))
        check(cache.cursor() == "two")
    }

    fun testExpandedTombstonePageReleasesHydratedBodies() = withCache { cache ->
        val accounts = listOf(Account(1, "reader@example.invalid"))
        val html = "data:image/png;base64," + "QUJD".repeat(786_432)
        val ids = (1L..90L).toList()
        ids.chunked(5).forEachIndexed { index, batch ->
            val rows = batch.map { Message(it, 1, html = html, cachedHtmlSource = "cid:image") }
            cache.merge(SyncPage(rows, accounts, "seed-$index", index < 17, reset = index == 0))
        }
        check(cache.mailbox().size == ids.size)
        val removed = ids.map { Message(it, 0, deleted = true) }
        cache.merge(SyncPage(removed, accounts, "deleted", false))
        check(cache.cursor() == "deleted")
        val expected = ids.associateWith { Message(it, 1, deleted = true) }
        check(cache.mailbox() == expected)
        cache.invalidate()
        check(cache.mailbox() == expected)
        for (id in ids) check(cache.message(id) == expected[id])
    }

    fun testSyncCanCommitWhileMailboxPreviewsDecrypt() = withCache { writer ->
        val accounts = listOf(Account(1, "reader@example.invalid"))
        val before = (1L..130L).map { Message(it, 1, subject = "Original $it") }
        val replacement = Message(7, 1, subject = "Updated", html = "x".repeat(600_000))
        writer.merge(SyncPage(before, accounts, "original", false))
        val executor = Executors.newSingleThreadExecutor()
        try {
            platform.databaseDriver().use { driver ->
                var firstRead = true
                val reader = MailStore(object : PlatformServices by platform {
                    override fun databaseDriver() = driver
                    override fun decrypt(bytes: ByteArray): ByteArray {
                        if (firstRead) {
                            firstRead = false
                            executor.submit {
                                writer.merge(SyncPage(listOf(replacement), accounts, "changed", false, reset = true))
                            }.get(10, TimeUnit.SECONDS)
                        }
                        return platform.decrypt(bytes)
                    }
                }).apply { owner = writer.owner }
                check(reader.summaries() == listOf(replacement.summary()))
                check(!firstRead)
                check(reader.message(7) == replacement)
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    fun testConcurrentBackgroundSyncAndOfflineActions() = withCache { foreground ->
        platform.databaseDriver().use { driver ->
            val background = MailStore(object : PlatformServices by platform {
                override fun databaseDriver() = driver
            }).apply { owner = foreground.owner }
            val accounts = listOf(Account(1, "reader@example.invalid"))
            val original = Message(1, 1, text = "Original")
            foreground.merge(SyncPage(listOf(original), accounts, "initial", false))
            val start = CyclicBarrier(2)
            val executor = Executors.newSingleThreadExecutor()
            try {
                for (step in 1..5) {
                    val server = original.copy(text = "Body $step")
                    val update = executor.submit {
                        start.await(5, TimeUnit.SECONDS)
                        background.merge(SyncPage(listOf(server), accounts, "$step", false))
                    }
                    start.await(5, TimeUnit.SECONDS)
                    val read = step % 2 == 1
                    foreground.queue(PendingAction("read-$step", 1, "read", read), original)
                    update.get(10, TimeUnit.SECONDS)
                    check(foreground.message(1) == server.copy(read = read))
                    check(background.pending().map { it.sequence } == (1L..step.toLong()).toList())
                }
            } finally {
                executor.shutdownNow()
                executor.awaitTermination(10, TimeUnit.SECONDS)
            }
        }
    }
}
