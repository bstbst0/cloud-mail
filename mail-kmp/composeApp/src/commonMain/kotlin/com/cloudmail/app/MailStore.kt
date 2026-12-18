package com.cloudmail.app

import app.cash.sqldelight.TransactionCallbacks
import com.cloudmail.db.MailDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString

private const val WINDOW_BYTES = 512L * 1024

/** All mailbox content, including queued actions and cursors, is authenticated-encrypted before SQL. */
class MailStore(private val platform: PlatformServices) {
    val dispatcher get() = platform.cacheDispatcher
    private val db = MailDatabase(platform.databaseDriver())
    private val previews = if (platform.persistMailboxPreviews) MailboxPreviews(db, platform) else null
    var generation: Long = 0
        private set
    var owner: String = ""
        set(value) { field = value; invalidate() }
    fun invalidate() { generation++; index.value = null }
    private class SummaryPage(val changes: List<Message>, val previous: SummaryPage?)
    private class SummaryIndex(
        val generation: Long,
        val revision: ByteArray,
        val rows: Map<Long, Message>,
        val pending: SummaryPage? = null
    )
    private val index = MutableStateFlow<SummaryIndex?>(null)

    /** Warm folder changes reuse previews. A write from another connection changes the token too. */
    internal fun mailbox(): Map<Long, Message> {
        val session = generation
        val partition = owner
        val prior = index.value
        val revision = db.cacheQueries.mailboxRevision(partition).executeAsOneOrNull()
        if (prior != null && prior.generation == session && prior.revision.contentEquals(revision)) {
            if (prior.pending == null) return prior.rows
            // Copy once per publication. Old immutable snapshots can still be in use by readers.
            val updated = prior.rows.toMutableMap()
            val pages = generateSequence(prior.pending) { it.previous }.toList()
            for (page in pages.asReversed()) {
                for (message in page.changes) updated[message.id] = message
            }
            index.compareAndSet(prior, SummaryIndex(session, prior.revision, updated))
            return updated
        }
        val restored = revision?.let { previews?.restore(partition, it) }
        val rows = restored ?: summaries().associateBy { it.id }
        if (restored == null && revision != null && generation == session) {
            previews?.backfill(partition, revision, rows.values)
        }
        // Read the token before the scan, so a concurrent write always invalidates this snapshot.
        if (revision != null && generation == session) index.compareAndSet(prior, SummaryIndex(session, revision, rows))
        return rows
    }
    // Keep the owner and SQLite snapshot fixed for every slice of an authenticated envelope.
    private fun largePayload(partition: String, kind: String, id: String): ByteArray? = db.transactionWithResult {
        fun part(offset: Int) = db.cacheQueries.entryPart(
            (offset + 1L).toString(), WINDOW_BYTES.toString(), partition, kind, id
        ).executeAsOneOrNull()

        val first = part(0) ?: return@transactionWithResult null
        val bytes = ByteArray(first.byteCount.toInt())
        first.payload.copyInto(bytes)
        var offset = first.payload.size
        while (offset < bytes.size) {
            val next = checkNotNull(part(offset))
            check(next.byteCount == first.byteCount && next.payload.isNotEmpty())
            next.payload.copyInto(bytes, offset)
            offset += next.payload.size
        }
        bytes
    }

    private inline fun <reified T> decode(
        partition: String, kind: String, id: String, byteCount: Long, payload: ByteArray
    ): T? {
        val bytes = if (byteCount <= WINDOW_BYTES) payload else largePayload(partition, kind, id) ?: return null
        return MailJson.decodeFromString<T>(platform.decrypt(bytes).decodeToString())
    }

    private inline fun <reified T> one(partition: String, kind: String, id: String): T? {
        val row = db.cacheQueries.entry(WINDOW_BYTES, partition, kind, id).executeAsOneOrNull() ?: return null
        return decode(partition, kind, id, row.byteCount, row.payload)
    }
    private inline fun <reified T> one(kind: String, id: String): T? = one(owner, kind, id)

    // A nested slice query must use the same connection and snapshot as the outer cursor.
    private inline fun <reified T : Any> forEachEntry(
        kind: String, partition: String = owner, crossinline consume: (T) -> Unit
    ) = db.transaction {
        db.cacheQueries.entries(WINDOW_BYTES, partition, kind) { id, byteCount, payload ->
            decode<T>(partition, kind, id, byteCount, payload)?.let(consume)
            Unit
        }.executeAsList()
    }

    private inline fun <reified T : Any> all(kind: String): List<T> = buildList {
        forEachEntry<T>(kind) { add(it) }
    }
    private inline fun <reified T> put(kind: String, id: String, data: T) { db.cacheQueries.upsert(owner, kind, id, platform.encrypt(MailJson.encodeToString(data).encodeToByteArray())) }
    fun messages() = all<Message>("message")
    // Android reserves the writer on transaction start. Read at most 512 KiB or one large
    // envelope per transaction, then release the lock before asking the Keystore to decrypt.
    private fun scanMessages(partition: String, consume: (Message) -> Unit): Boolean {
        // A missing token before and after a legacy logout cannot identify a stable snapshot.
        val revision = db.cacheQueries.mailboxRevision(partition).executeAsOneOrNull() ?: run {
            db.cacheQueries.initializeLegacyRevision(partition)
            db.cacheQueries.mailboxRevision(partition).executeAsOneOrNull() ?: return true
        }
        var after = ""
        while (true) {
            val payloads = db.transactionWithResult {
                if (!revision.contentEquals(db.cacheQueries.mailboxRevision(partition).executeAsOneOrNull())) {
                    return@transactionWithResult null
                }
                val sizes = db.cacheQueries.messageSizes(partition, after).executeAsList()
                val first = sizes.firstOrNull() ?: return@transactionWithResult emptyList<ByteArray>()
                if (first.byteCount > WINDOW_BYTES) {
                    after = first.id
                    return@transactionWithResult listOf(checkNotNull(largePayload(partition, "message", first.id)))
                }
                var bytes = 0L
                for (entry in sizes) {
                    bytes += entry.byteCount
                    if (bytes > WINDOW_BYTES) break
                    after = entry.id
                }
                db.cacheQueries.messagePayloads(partition, first.id, after).executeAsList()
            }
            if (payloads == null) return false
            if (payloads.isEmpty()) return true
            for (bytes in payloads) consume(MailJson.decodeFromString<Message>(platform.decrypt(bytes).decodeToString()))
        }
    }

    fun summaries(search: MailSearch? = null): List<Message> {
        val partition = owner
        val rows = mutableListOf<Message>()
        fun include(message: Message) {
            if (search == null || search.matches(message)) rows.add(message.summary())
        }
        // Never publish a mixed revision. Retry a racing update once before taking a single snapshot.
        repeat(2) {
            if (scanMessages(partition, ::include)) return rows
            rows.clear()
        }
        forEachEntry<Message>("message", partition, ::include)
        return rows
    }
    fun message(id: Long): Message? = one("message", id.toString())
    fun messageIds() = db.cacheQueries.entryIds(owner, "message").executeAsList().mapNotNull { it.toLongOrNull() }.toSet()
    fun accounts() = all<Account>("account")
    fun pending() = all<PendingAction>("action").sortedBy { it.sequence }
    fun drafts() = all<Draft>("draft")
    fun draft(id: String): Draft? = one("draft", id)
    fun settings() = all<Settings>("settings").firstOrNull() ?: Settings()
    fun cursor() = all<String>("cursor").firstOrNull()
    // Older clients persisted partial initial cursors without a replay marker.
    // Keep that first continuation silent, then record completion explicitly.
    fun replaying() = all<Boolean>("replay").firstOrNull() ?: (cursor() != null)
    fun saveSettings(settings: Settings) = put("settings", "settings", settings)
    internal fun draftLinks() = all<DraftLink>("draft-link")
    internal fun draftLink(id: String): DraftLink? = one("draft-link", id)
    internal fun linkDraft(link: DraftLink) = put("draft-link", link.localId, link)
    internal fun unlinkDraft(id: String) = db.cacheQueries.remove(owner, "draft-link", id)
    internal fun <T> draftTransaction(block: () -> T) = db.transactionWithResult { block() }
    internal fun writeDraft(draft: Draft) = put("draft", draft.id, draft)
    fun saveDraft(draft: Draft) = db.transaction {
        writeDraft(draft)
        draftLink(draft.id)?.takeUnless { it.dirty }?.let { linkDraft(it.copy(dirty = true)) }
    }
    fun deleteDraft(id: String) = db.transaction {
        db.cacheQueries.remove(owner, "draft", id)
        unlinkDraft(id)
    }
    internal fun discardDraft(id: String) = db.transaction {
        db.cacheQueries.remove(owner, "draft", id)
        // Keep just the conditional delete and any in-flight PUT identity, never discarded content.
        draftLink(id)?.let { link ->
            linkDraft(link.copy(upload = null, discardedUploadId = link.upload?.operationId,
                deleteId = link.deleteId ?: platform.randomId()))
        }
    }

    // Compare the database token within the write transaction. An external writer
    // invalidates the entire snapshot, even if we are only changing one preview.
    private fun currentIndex() = index.value?.takeIf {
        it.generation == generation && it.revision.contentEquals(db.cacheQueries.mailboxRevision(owner).executeAsOneOrNull())
    }

    private fun TransactionCallbacks.markChanged(prior: SummaryIndex?, changes: List<Message>?, reset: Boolean = false) {
        if (previews != null) previews.commit(owner, changes, reset)
        else db.cacheQueries.markMailboxChanged(owner)
        if (prior == null || changes == null) return
        val revision = db.cacheQueries.mailboxRevision(owner).executeAsOne()
        val updated = SummaryIndex(prior.generation, revision, prior.rows, SummaryPage(changes, prior.pending))
        afterCommit { index.compareAndSet(prior, updated) }
    }

    private fun TransactionCallbacks.writeMessage(message: Message) {
        val prior = currentIndex()
        put("message", message.id.toString(), message)
        markChanged(prior, listOf(message.summary()))
    }

    fun queue(action: PendingAction, fallback: Message) = db.transaction {
        db.cacheQueries.reserveMailboxWrite(owner)
        val saved = message(action.messageId)
        if (action.messageId != fallback.id || (saved != null && saved.accountId != fallback.accountId)) return@transaction
        // A view can still hold a row removed by a reset or address revocation.
        if ((saved == null || accounts().none { it.id == fallback.accountId }) && cursor() != null) return@transaction
        val actions = pending()
        if (actions.any { it.operationId == action.operationId }) return@transaction
        put("action", action.operationId, action.copy(sequence = (actions.lastOrNull()?.sequence ?: 0) + 1))
        // Once delete was acknowledged the body is gone. Wait for the server to restore it.
        if (saved?.deleted == true && actions.none { it.messageId == saved.id && it.kind == "delete" && it.value }) {
            return@transaction
        }
        writeMessage(applyAction(saved ?: fallback, action))
    }
    fun acknowledge(action: PendingAction, message: Message) = db.transaction { db.cacheQueries.remove(owner, "action", action.operationId); saveMessage(message) }
    fun dropAction(action: PendingAction) = db.cacheQueries.remove(owner, "action", action.operationId)
    fun saveMessage(message: Message) = db.transaction {
        db.cacheQueries.reserveMailboxWrite(owner)
        if (message.deleted) {
            // A successful DELETE returns an anonymous tombstone. Keep only a still-authorized
            // association so Undo can be queued without trusting a stale message from the UI.
            val previous = if (message.accountId == 0L) message(message.id) else null
            writeMessage(message.tombstone(previous, accounts().map { it.id }.toSet()))
            return@transaction
        }
        var merged = message
        pending().filter { it.messageId == message.id }.forEach { merged = applyAction(merged, it) }
        writeMessage(merged)
    }
    /** The page, cursor and notification suppression state commit together. */
    fun merge(page: SyncPage, startReplay: Boolean = page.reset, trackArrivals: Boolean = false) = db.transaction {
        db.cacheQueries.reserveMailboxWrite(owner)
        // Keep the old ownership map until revoked intentions have been removed.
        // A reset otherwise erases the only account association of queued actions.
        val priorAccounts = accounts()
        val allowedAccounts = page.accounts.map { it.id }.toSet()
        val ownershipChanged = priorAccounts.map { it.id }.toSet() != allowedAccounts
        val prior = if (!page.reset && !ownershipChanged && page.messages.isNotEmpty()) currentIndex() else null
        val changes = if (prior != null || (previews != null && (page.reset || !ownershipChanged))) {
            mutableListOf<Message>()
        } else null
        val queued = pending().groupBy { it.messageId }
        val pageIds = page.messages.mapTo(mutableSetOf()) { it.id }
        val revokedIds = mutableSetOf<Long>()
        val inserted = mutableListOf<Long>()

        fun dropPending(id: Long) {
            queued[id].orEmpty().forEach { dropAction(it) }
        }
        fun revoke(id: Long) {
            if (revokedIds.add(id)) dropPending(id)
        }
        fun incomingRevoked(remote: Message, cached: Message?) =
            (cached != null && cached.accountId !in allowedAccounts) ||
                (remote.accountId !in allowedAccounts &&
                    (remote.accountId != 0L || cached?.accountId !in allowedAccounts))

        // Move only rows needed by this reset aside inside the same transaction. The
        // full clear below then stays one SQL statement, while cached inline HTML can
        // still be inspected and discarded one row at a time.
        val staging = if (page.reset) owner + "\u0001merge-" + platform.randomId() else null
        if (staging != null) {
            pageIds.forEach { db.cacheQueries.stashMessage(staging, owner, it.toString()) }
        }

        if (ownershipChanged) {
            if (page.reset) {
                // Reset deletes every other row anyway; only queued intentions still
                // need the ownership stored in those rows.
                (queued.keys - pageIds).forEach { id ->
                    if ((message(id)?.accountId ?: 0L) !in allowedAccounts) revoke(id)
                }
            } else {
                // Page rows are decrypted once while being applied below. Inspect every
                // other cached row separately so large HTML is never retained page-wide.
                messageIds().forEach { id ->
                    if (id !in pageIds) {
                        val cached = message(id)
                        if (cached != null && cached.accountId !in allowedAccounts) {
                            revoke(id)
                            db.cacheQueries.remove(owner, "message", id.toString())
                        }
                    }
                }
            }
        }
        if (page.reset) db.cacheQueries.clearKind(owner, "message")

        if (priorAccounts.toSet() != page.accounts.toSet()) {
            db.cacheQueries.clearKind(owner, "account")
            page.accounts.forEach { put("account", it.id.toString(), it) }
        }
        if (ownershipChanged) {
            drafts().filter { it.accountId !in allowedAccounts }.forEach { deleteDraft(it.id) }
            draftLinks().filter { it.accountId !in allowedAccounts ||
                (it.upload != null && it.upload.draft.accountId !in allowedAccounts) }.forEach { link ->
                draft(link.localId)?.let { writeDraft(it.copy(needsReview = true)) }
                unlinkDraft(link.localId)
            }
        }

        fun applyPageMessage(remote: Message) {
            val cached = if (staging != null) one<Message>(staging, "message", remote.id.toString()) else message(remote.id)
            if (incomingRevoked(remote, cached)) revoke(remote.id)
            // Tombstones never receive optimistic overlays or retain mail content.
            // An ordinary deletion keeps only its still-authorized local account
            // association, so a later page does not discard a legitimate undo.
            if (remote.deleted || remote.accountId !in allowedAccounts) {
                val tombstone = remote.tombstone(cached, allowedAccounts)
                put("message", remote.id.toString(), tombstone)
                changes?.add(tombstone)
            } else {
                val reusable = cached?.takeIf { it.accountId in allowedAccounts }
                var merged = if (reusable != null && reusable.cachedHtmlSource == remote.html && reusable.cachedHtmlSource.isNotEmpty()) {
                    remote.copy(html = reusable.html, cachedHtmlSource = reusable.cachedHtmlSource)
                } else remote
                if (remote.id !in revokedIds) queued[remote.id].orEmpty().forEach { merged = applyAction(merged, it) }
                put("message", merged.id.toString(), merged)
                changes?.add(merged.summary())
                if (cached == null && !merged.deleted) inserted += merged.id
            }
        }
        page.messages.forEach(::applyPageMessage)
        if (staging != null) db.cacheQueries.clearKind(staging, "message")

        if (page.reset || revokedIds.isNotEmpty() || page.messages.isNotEmpty()) markChanged(prior, changes, page.reset)
        put("cursor", "cursor", page.cursor)
        if (startReplay) db.cacheQueries.clearKind(owner, "arrival")
        if (!page.hasMore || startReplay) put("replay", "replay", page.hasMore)
        if (trackArrivals && !startReplay && inserted.isNotEmpty()) {
            // One encrypted batch per page avoids rewriting older IDs on every continuation.
            put("arrival", platform.randomId(), inserted)
        }
    }

    internal fun takeArrivals(allowed: Set<Long>): List<Message> = db.transactionWithResult {
        db.cacheQueries.reserveMailboxWrite(owner)
        val pending = all<List<Long>>("arrival")
        if (pending.isEmpty()) return@transactionWithResult emptyList()
        val arrivals = pending.flatten().distinct().sorted().mapNotNull { id ->
            message(id)?.takeIf { it.accountId in allowed && it.folder == "inbox" && !it.deleted }?.summary()
        }
        db.cacheQueries.clearKind(owner, "arrival")
        arrivals
    }
    fun clear() = clearOwner(owner)
    fun clearOwner(owner: String) {
        db.cacheQueries.clearOwner(owner)
        if (owner == this.owner) index.value = null
    }
}
private fun Message.tombstone(previous: Message?, allowed: Set<Long>): Message {
    val association = if (accountId == 0L) previous?.accountId else accountId
    return Message(id, association?.takeIf { it in allowed } ?: 0L, deleted = true)
}
internal fun Message.summary() = copy(text = text.take(512), html = "", inlineAttachments = emptyList(), cachedHtmlSource = "")

fun applyAction(message: Message, action: PendingAction): Message = when(action.kind) {
    "read" -> message.copy(read = action.value)
    "star" -> message.copy(starred = action.value)
    "delete" -> message.copy(deleted = action.value)
    else -> message
}
