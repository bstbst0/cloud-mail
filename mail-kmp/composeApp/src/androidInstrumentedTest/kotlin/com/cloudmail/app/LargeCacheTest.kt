@file:Suppress("DEPRECATION")

package com.cloudmail.app

import android.test.InstrumentationTestCase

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
}
