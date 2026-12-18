package com.cloudmail.app

import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MailRepository(val store: MailStore, private val sessionIsValid: () -> Boolean = { true }, private val api: () -> ApiClient) {
    companion object { private val syncLock = Mutex() }
    suspend fun clear() {
        val generation = store.generation
        val owner = store.owner
        syncLock.withLock { if (store.generation == generation) store.clearOwner(owner) }
    }
    suspend fun clearOwnerIf(owner: String, allowed: () -> Boolean) = syncLock.withLock {
        if (allowed()) store.clearOwner(owner)
    }
    private suspend fun checkSession(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (store.generation != generation || !sessionIsValid()) throw CancellationException("Session changed")
    }
    suspend fun sync(onPage: suspend (Int) -> Unit = {}): List<Message> = withContext(store.dispatcher) {
        val generation = store.generation
        val client = api()
        return@withContext syncLock.withLock {
            checkSession(generation)
            // Each operation keeps its ID until acknowledged. A rejected action is
            // removed before applying the authoritative state and later intentions.
            for (action in store.pending()) {
                try {
                    val result = client.action(action)
                    checkSession(generation)
                    store.acknowledge(action, result.message)
                } catch (error: MailException) {
                    checkSession(generation)
                    if (error.code !in listOf(403, 404, 410)) throw error
                    val authoritative = try { client.message(action.messageId) }
                    catch (detailError: MailException) {
                        checkSession(generation)
                        // A transient failure must retain the queued action for retry.
                        if (detailError.code !in listOf(403, 404, 410)) throw detailError
                        store.message(action.messageId)?.copy(deleted = true)
                    }
                    checkSession(generation)
                    store.dropAction(action)
                    authoritative?.let { store.saveMessage(it) }
                }
            }
            val inserted = mutableSetOf<Long>()
            var synced = 0
            var page: SyncPage
            var cursor = store.cursor()
            var replaying = cursor == null || store.replaying()
            do {
                page = try { client.sync(cursor) } catch (error: MailException) {
                    checkSession(generation)
                    if (cursor == null || error.code !in listOf(400, 409, 410)) throw error
                    cursor = null
                    client.sync(null)
                }
                checkSession(generation)
                if (page.hasMore && page.cursor == cursor) throw MailException(502, "The server did not advance synchronization. Try refreshing again.")
                val startReplay = cursor == null || page.reset
                replaying = replaying || startReplay
                val newIds = store.merge(page, startReplay)
                if (!replaying) inserted.addAll(newIds)
                cursor = page.cursor
                synced += page.messages.size
                onPage(synced)
            } while (page.hasMore)
            checkSession(generation)
            if (replaying || inserted.isEmpty()) return@withLock emptyList()
            // A later page can replace an arrival with a read, tombstone or revoked address.
            val allowed = page.accounts.map { it.id }.toSet()
            inserted.mapNotNull { id ->
                store.message(id)?.takeIf { it.accountId in allowed && it.folder == "inbox" && !it.deleted }?.summary()
            }
        }
    }
    fun action(message: Message, kind: String, value: Boolean, operationId: String) {
        if (!sessionIsValid() || (store.accounts().isNotEmpty() && store.accounts().none { it.id == message.accountId })) return
        val current = store.message(message.id) ?: message
        val action = PendingAction(operationId, current.id, kind, value)
        store.queue(action, applyAction(current, action))
    }
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    suspend fun detail(id: Long): Message = withContext(store.dispatcher) {
        val generation = store.generation
        val client = api()
        return@withContext syncLock.withLock {
            checkSession(generation)
            val message = client.message(id)
            checkSession(generation)
            var html = message.html; var total = 0L
            for (image in message.inlineAttachments) {
                if (image.mimeType !in setOf("image/png", "image/jpeg", "image/gif", "image/webp") || image.size > 2 * 1024 * 1024 || total + image.size > 5 * 1024 * 1024) continue
                val bytes = try { client.attachment(image.id) } catch (error: MailException) { if (error.code == 401) throw error else continue }
                checkSession(generation)
                if (bytes.size > 2 * 1024 * 1024 || total + bytes.size > 5 * 1024 * 1024) continue
                total += bytes.size
                val data = "data:${image.mimeType};base64,${kotlin.io.encoding.Base64.Default.encode(bytes)}"
                html = html.replace("\"${image.reference}\"", "\"$data\"").replace("'${image.reference}'", "'$data'")
            }
            checkSession(generation)
            message.copy(html = html, cachedHtmlSource = if (html != message.html) message.html else "").also { store.saveMessage(it) }
        }
    }
    suspend fun searchPage(filters: MailSearch, cursor: String?): MessagePage = withContext(store.dispatcher) {
        val generation = store.generation
        val client = api()
        return@withContext syncLock.withLock {
            checkSession(generation)
            val page = client.searchPage(filters, cursor)
            checkSession(generation)
            val allowed = store.accounts().map { it.id }.toSet()
            val messages = page.messages.filter { it.accountId in allowed }.mapNotNull { message ->
                store.saveMessage(message)
                store.message(message.id)?.takeIf(filters::matchesFields)?.summary()
            }
            page.copy(messages = messages)
        }
    }
    suspend fun send(draft: Draft): SendResult {
        require(draft.operationId != null) { "A persisted send operation is required." }
        fun addresses(value: String) = value.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        return api().send(SendRequest(draft.operationId, draft.accountId, addresses(draft.to), addresses(draft.cc), addresses(draft.bcc), draft.subject, draft.text, draft.html, draft.replyToId, draft.attachments))
    }
    suspend fun sendStatus(operationId: String) = api().sendStatus(operationId)
    suspend fun attachment(id: Long, progress: (Float?) -> Unit = {}) = api().attachment(id, progress)
}
