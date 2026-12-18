package com.cloudmail.app

import com.cloudmail.db.MailDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val PREVIEW_KIND = "preview-v1"
private const val PAGE_SIZE = 96
private const val PAGE_BYTES = 192 * 1024
private const val MAX_BACKFILL_BYTES = 12 * 1024 * 1024

@Serializable
private data class PreviewPage(val owner: String, val messages: List<Message>)

/**
 * A disposable index for Android. Message rows remain authoritative. A revision
 * mismatch (including a write by a client without this index) forces a rescan.
 */
internal class MailboxPreviews(private val db: MailDatabase, private val platform: PlatformServices) {
    private val queries = db.cacheQueries
    private val json = Json { ignoreUnknownKeys = true }

    private fun key(id: Long) = id.toString().padStart(19, '0')

    private fun decode(owner: String, id: String, bytes: ByteArray): List<Message> {
        val page = json.decodeFromString<PreviewPage>(platform.decrypt(bytes).decodeToString())
        require(page.owner == owner && key(page.messages.last().id) == id)
        return page.messages
    }

    fun restore(owner: String, revision: ByteArray): Map<Long, Message>? {
        if (!revision.contentEquals(queries.previewRevision(owner).executeAsOneOrNull())) return null
        val ids = queries.entryIds(owner, PREVIEW_KIND).executeAsList()
        val rows = mutableMapOf<Long, Message>()
        for (id in ids) {
            val page = queries.previewPage(owner, id).executeAsOneOrNull() ?: return null
            if (page.id != id) return null
            val previews = try {
                decode(owner, id, page.payload)
            } catch (_: Exception) {
                return null
            }
            for (message in previews) rows[message.id] = message
        }
        val messages = queries.entryIds(owner, "message").executeAsList()
        if (rows.size != messages.size || messages.any { it.toLong() !in rows }) return null
        return rows.takeIf { revision.contentEquals(queries.mailboxRevision(owner).executeAsOneOrNull()) }
    }

    // Keep groups bounded even with unusually long subjects, recipients or attachment metadata.
    private fun encode(owner: String, rows: List<Message>, save: (String, ByteArray) -> Unit) {
        val bytes = json.encodeToString(PreviewPage(owner, rows)).encodeToByteArray()
        if (bytes.size <= PAGE_BYTES) {
            save(key(rows.last().id), platform.encrypt(bytes))
        } else {
            require(rows.size > 1)
            val middle = rows.size / 2
            encode(owner, rows.subList(0, middle), save)
            encode(owner, rows.subList(middle, rows.size), save)
        }
    }

    private fun clear(owner: String) {
        queries.clearKind(owner, PREVIEW_KIND)
        queries.remove(owner, "revision", PREVIEW_KIND)
    }

    // A legacy cache is upgraded only after its complete, stable scan. Encrypt outside
    // the SQLite writer lock, then recheck the same token before publishing any page.
    fun backfill(owner: String, revision: ByteArray, rows: Collection<Message>) {
        if (rows.isEmpty()) return
        val pages = mutableMapOf<String, ByteArray>()
        var totalBytes = 0
        try {
            for (group in rows.sortedBy { it.id }.chunked(PAGE_SIZE)) {
                encode(owner, group) { id, bytes ->
                    totalBytes += bytes.size
                    require(totalBytes <= MAX_BACKFILL_BYTES)
                    pages[id] = bytes
                }
            }
        } catch (_: Exception) {
            return
        }
        db.transaction {
            if (!revision.contentEquals(queries.mailboxRevision(owner).executeAsOneOrNull())) return@transaction
            clear(owner)
            for ((id, bytes) in pages) queries.upsert(owner, PREVIEW_KIND, id, bytes)
            queries.upsert(owner, "revision", PREVIEW_KIND, revision)
        }
    }

    // Called inside the message write transaction. Sparse IDs need no per-message
    // SQL index. Only pages whose upper bounds cover changed rows are rewritten.
    private fun update(owner: String, changes: List<Message>?, reset: Boolean): Boolean {
        val prior = queries.mailboxRevision(owner).executeAsOneOrNull()
        val valid = prior != null && prior.contentEquals(queries.previewRevision(owner).executeAsOneOrNull())
        if (reset || !valid || changes == null) clear(owner)
        if (changes == null || (!reset && !valid)) return false
        val sorted = changes.sortedBy { it.id }
        var offset = 0
        while (offset < sorted.size) {
            val page = queries.previewPage(owner, key(sorted[offset].id)).executeAsOneOrNull()
            val upper = page?.id?.toLong() ?: Long.MAX_VALUE
            val messages = mutableMapOf<Long, Message>()
            if (page != null) {
                for (row in decode(owner, page.id, page.payload)) messages[row.id] = row
            }
            while (offset < sorted.size && sorted[offset].id <= upper) {
                val row = sorted[offset++]
                messages[row.id] = row
            }
            for (group in messages.values.sortedBy { it.id }.chunked(PAGE_SIZE)) {
                encode(owner, group) { id, bytes -> queries.upsert(owner, PREVIEW_KIND, id, bytes) }
            }
        }
        return true
    }

    fun commit(owner: String, changes: List<Message>?, reset: Boolean) {
        val indexed = try {
            update(owner, changes, reset)
        } catch (_: Exception) {
            clear(owner)
            false
        }
        queries.markMailboxChanged(owner)
        if (indexed) {
            queries.upsert(owner, "revision", PREVIEW_KIND, queries.mailboxRevision(owner).executeAsOne())
        }
    }
}
