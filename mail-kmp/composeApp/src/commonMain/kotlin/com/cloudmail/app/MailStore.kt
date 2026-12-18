package com.cloudmail.app

import com.cloudmail.db.MailDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString

/** All mailbox content, including queued actions and cursors, is authenticated-encrypted before SQL. */
class MailStore(private val platform: PlatformServices) {
    val dispatcher get() = platform.cacheDispatcher
    private val db = MailDatabase(platform.databaseDriver())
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
        val prior = index.value
        val revision = db.cacheQueries.entry(owner, "revision", "mail").executeAsOneOrNull()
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
        val rows = summaries().associateBy { it.id }
        // Read the token before the scan, so a concurrent write always invalidates this snapshot.
        if (revision != null && generation == session) index.compareAndSet(prior, SummaryIndex(session, revision, rows))
        return rows
    }
    private inline fun <reified T> all(kind: String): List<T> = db.cacheQueries.entries(owner, kind).executeAsList().map { MailJson.decodeFromString(platform.decrypt(it.payload).decodeToString()) }
    private inline fun <reified T> put(kind: String, id: String, data: T) { db.cacheQueries.upsert(owner, kind, id, platform.encrypt(MailJson.encodeToString(data).encodeToByteArray())) }
    fun messages() = all<Message>("message")
    /** Decode one row at a time; list UI never retains every full HTML body. */
    fun summaries(search: MailSearch? = null): List<Message> = buildList {
        db.cacheQueries.entries(owner, "message") { _, payload ->
            val message = MailJson.decodeFromString<Message>(platform.decrypt(payload).decodeToString())
            if (search == null || search.matches(message)) add(message.summary())
            Unit
        }.executeAsList()
    }
    fun message(id: Long): Message? = db.cacheQueries.entry(owner, "message", id.toString()).executeAsOneOrNull()?.let {
        MailJson.decodeFromString<Message>(platform.decrypt(it).decodeToString())
    }
    fun messageIds() = db.cacheQueries.entryIds(owner, "message").executeAsList().mapNotNull { it.toLongOrNull() }.toSet()
    fun accounts() = all<Account>("account")
    fun pending() = all<PendingAction>("action").sortedBy { it.sequence }
    fun drafts() = all<Draft>("draft")
    fun draft(id: String): Draft? = db.cacheQueries.entry(owner, "draft", id).executeAsOneOrNull()?.let {
        MailJson.decodeFromString<Draft>(platform.decrypt(it).decodeToString())
    }
    fun settings() = all<Settings>("settings").firstOrNull() ?: Settings()
    fun cursor() = all<String>("cursor").firstOrNull()
    // Older clients persisted partial initial cursors without a replay marker.
    // Keep that first continuation silent, then record completion explicitly.
    fun replaying() = all<Boolean>("replay").firstOrNull() ?: (cursor() != null)
    fun saveSettings(settings: Settings) = put("settings", "settings", settings)
    fun saveDraft(draft: Draft) = put("draft", draft.id, draft)
    fun deleteDraft(id: String) = db.cacheQueries.remove(owner, "draft", id)
    fun queue(action: PendingAction, optimistic: Message) = db.transaction {
        put("action", action.operationId, action.copy(sequence = (pending().maxOfOrNull { it.sequence } ?: 0) + 1))
        put("message", optimistic.id.toString(), optimistic)
        db.cacheQueries.markMailboxChanged(owner)
    }
    fun acknowledge(action: PendingAction, message: Message) = db.transaction { db.cacheQueries.remove(owner, "action", action.operationId); saveMessage(message) }
    fun dropAction(action: PendingAction) = db.cacheQueries.remove(owner, "action", action.operationId)
    fun saveMessage(message: Message) = db.transaction {
        var merged = if (message.deleted) message.tombstone() else message
        pending().filter { it.messageId == message.id }.forEach { merged = applyAction(merged, it) }
        put("message", message.id.toString(), merged)
        db.cacheQueries.markMailboxChanged(owner)
    }
    /** The page, cursor and notification suppression state commit together. */
    fun merge(page: SyncPage, startReplay: Boolean = page.reset, trackArrivals: Boolean = false) = db.transaction {
        // Keep the old ownership map until revoked intentions have been removed.
        // A reset otherwise erases the only account association of queued actions.
        // Normal pages need only their own prior bodies. Scan the mailbox only
        // when ownership actually changes, to remove revoked-account intentions.
        val priorAccounts = accounts()
        val allowedAccounts = page.accounts.map { it.id }.toSet()
        val ownershipChanged = priorAccounts.map { it.id }.toSet() != allowedAccounts
        // Only extend a snapshot of exactly the database version this transaction started with.
        val prior = index.value?.takeIf {
            !page.reset && !ownershipChanged && page.messages.isNotEmpty() && it.generation == generation &&
                it.revision.contentEquals(db.cacheQueries.entry(owner, "revision", "mail").executeAsOneOrNull())
        }
        val changes = prior?.let { mutableListOf<Message>() }
        val cachedMessages = if (ownershipChanged) summaries().associateBy { it.id }
            else page.messages.mapNotNull { message(it.id) }.associateBy { it.id }
        val revokedIds = cachedMessages.values.filter { it.accountId !in allowedAccounts }.map { it.id }.toSet() +
            page.messages.filter { message ->
                message.accountId !in allowedAccounts &&
                    (message.accountId != 0L || cachedMessages[message.id]?.accountId !in allowedAccounts)
            }.map { it.id }
        pending().filter { it.messageId in revokedIds }.forEach { dropAction(it) }
        val queued = pending().groupBy { it.messageId }
        if (page.reset) db.cacheQueries.clearKind(owner, "message")
        revokedIds.forEach { db.cacheQueries.remove(owner, "message", it.toString()) }
        if (priorAccounts.toSet() != page.accounts.toSet()) {
            db.cacheQueries.clearKind(owner, "account")
            page.accounts.forEach { put("account", it.id.toString(), it) }
        }
        if (ownershipChanged) drafts().filter { it.accountId !in allowedAccounts }.forEach { deleteDraft(it.id) }
        val inserted = mutableListOf<Long>()
        page.messages.forEach { message ->
            // Tombstones never receive optimistic overlays or retain mail content.
            // An ordinary deletion keeps only its still-authorized local account
            // association, so a later page does not discard a legitimate undo.
            if (message.accountId !in allowedAccounts) {
                val knownAccount = if (message.accountId == 0L) cachedMessages[message.id]?.accountId?.takeIf { it in allowedAccounts } else null
                val tombstone = Message(message.id, knownAccount ?: 0, deleted = true)
                put("message", message.id.toString(), tombstone)
                changes?.add(tombstone)
            } else {
                val cached = cachedMessages[message.id]?.takeIf { it.accountId in allowedAccounts }
                var merged = if (message.deleted) message.tombstone()
                    else if (cached != null && cached.cachedHtmlSource == message.html && cached.cachedHtmlSource.isNotEmpty()) message.copy(html = cached.html, cachedHtmlSource = cached.cachedHtmlSource) else message
                queued[message.id].orEmpty().forEach { merged = applyAction(merged, it) }
                put("message", merged.id.toString(), merged)
                changes?.add(merged.summary())
                if (cached == null && !merged.deleted) inserted += merged.id
            }
        }
        if (page.reset || revokedIds.isNotEmpty() || page.messages.isNotEmpty()) db.cacheQueries.markMailboxChanged(owner)
        if (prior != null && changes != null) {
            val revision = db.cacheQueries.entry(owner, "revision", "mail").executeAsOne()
            val updated = SummaryIndex(prior.generation, revision, prior.rows, SummaryPage(changes, prior.pending))
            afterCommit { index.compareAndSet(prior, updated) }
        }
        put("cursor", "cursor", page.cursor)
        if (startReplay) db.cacheQueries.clearKind(owner, "arrival")
        if (!page.hasMore || startReplay) put("replay", "replay", page.hasMore)
        if (trackArrivals && !startReplay && inserted.isNotEmpty()) {
            // One encrypted batch per page avoids rewriting older IDs on every continuation.
            put("arrival", platform.randomId(), inserted)
        }
    }

    internal fun takeArrivals(allowed: Set<Long>): List<Message> = db.transactionWithResult {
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
private fun Message.tombstone() = Message(id = id, accountId = accountId, deleted = true)
internal fun Message.summary() = copy(text = text.take(512), html = "", inlineAttachments = emptyList(), cachedHtmlSource = "")

fun applyAction(message: Message, action: PendingAction): Message = when(action.kind) {
    "read" -> message.copy(read = action.value)
    "star" -> message.copy(starred = action.value)
    "delete" -> message.copy(deleted = action.value)
    else -> message
}
