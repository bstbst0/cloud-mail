package com.cloudmail.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val BATCH_SIZE = 12
private val draftIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val generationPattern = Regex("d2_([A-Za-z0-9-]+)_([0-9]+)_")
private const val CHANGED = "This draft changed or was removed on another device. Review your local copy."

/** One coordinator per signed-in foreground session. Local keystrokes never wait on HTTP. */
internal class DraftSync(
    private val store: MailStore,
    private val client: ApiClient,
    private val newId: () -> String,
    private val editing: () -> String? = { null }
) {
    private val generation = store.generation
    private val mutex = Mutex()

    private suspend fun checkSession() {
        currentCoroutineContext().ensureActive()
        if (generation != store.generation || !store.settings().syncDrafts) {
            throw CancellationException("Draft sync stopped")
        }
    }

    private suspend fun index(): DraftIndex {
        checkSession()
        val result = client.draftIndex()
        checkSession()
        val prefix = generationPattern.matchEntire(result.createPrefix) ?: invalidResponse()
        if (prefix.groupValues[1] != result.epoch || prefix.groupValues[2].toLongOrNull() == null ||
            result.createPrefix.length > 92 ||
            result.drafts.size > 100 || result.drafts.distinctBy { it.id }.size != result.drafts.size ||
            result.drafts.any { !draftIdPattern.matches(it.id) || it.version <= 0 }) invalidResponse()
        return result
    }

    /** Returns true when the next bounded batch should be scheduled. */
    suspend fun sync(): Boolean = withContext(store.dispatcher) {
        mutex.withLock {
            val index = index()
            val versions = index.drafts.associate { it.id to it.version }
            val links = store.draftLinks()
            val known = links.map { it.remoteId }.toSet()
            val local = store.drafts().associateBy { it.id }
            var remaining = BATCH_SIZE
            var more = false
            var problem: MailException? = null
            suspend fun process(action: suspend () -> Unit) {
                if (remaining-- <= 0) { more = true; return }
                checkSession()
                try {
                    action()
                } catch (error: MailException) {
                    if (error.code !in listOf(400, 404, 413)) throw error
                    // An invalid reply or an oversized draft must not block other records.
                    problem = error
                }
            }
            for (link in links) {
                val version = versions[link.remoteId]
                if (link.epoch == index.epoch && link.version == version && !link.dirty && link.deleteId == null) continue
                if (link.localId !in local && version == null) {
                    // A timed-out first PUT can still reach the server after this index was read.
                    // Remember its ID without retaining any text until that ID is inadmissible.
                    if (!link.awaitingDiscardedCreate(index)) store.unlinkDraft(link.localId)
                    continue
                }
                process {
                    if (reconcile(link, version, index.epoch)) more = true
                }
            }
            for (ref in index.drafts) {
                if (ref.id !in known) process { download(ref, index.epoch, null) }
            }
            val linkedIds = links.map { it.localId }.toSet()
            for (draft in local.values) {
                if (draft.id !in linkedIds && draft.canUpload()) process { upload(draft.id, index) }
            }
            problem?.let { throw it }
            more
        }
    }

    private fun Draft.canUpload() = !localFilesOrForward && !needsReview && operationId == null

    private fun DraftLink.awaitingDiscardedCreate(index: DraftIndex): Boolean {
        if (epoch != index.epoch || version != 0L || discardedUploadId == null) return false
        val current = index.createPrefix.removePrefix("d2_${epoch}_").dropLast(1).toLong()
        val created = remoteId.removePrefix("d2_${epoch}_").substringBefore('_').toLongOrNull() ?: return false
        return created == current || created == current - 1
    }

    /** A missing clean copy was deleted elsewhere. Preserve open or divergent work for review. */
    private fun conflict(link: DraftLink, missingTarget: Boolean = false) = store.draftTransaction {
        val current = store.draftLink(link.localId)
        if (current?.remoteId != link.remoteId) return@draftTransaction
        store.draft(link.localId)?.let {
            store.writeDraft(it.copy(needsReview = true, missingReply = missingTarget && it.replyToId != null))
        }
        store.unlinkDraft(link.localId)
    }

    private suspend fun reconcile(link: DraftLink, remoteVersion: Long?, epoch: String): Boolean {
        val draft = store.draft(link.localId)
        if (link.epoch != epoch) {
            conflict(link)
            return true
        }
        if (draft == null) {
            return remoteVersion != null && discard(link, remoteVersion)
        }
        if (link.upload != null) {
            if (!commitUpload(link)) return true
            return store.draftLink(link.localId)?.dirty == true
        }
        if (link.deleteId != null || draft.localFilesOrForward) {
            remove(link)
            return draft.canUpload()
        }
        if (remoteVersion != link.version) {
            if (link.dirty || editing() == link.localId) {
                conflict(link)
                return remoteVersion != null
            }
            if (remoteVersion == null) {
                store.draftTransaction {
                    if (store.draftLink(link.localId) == link && editing() != link.localId) {
                        store.deleteDraft(link.localId)
                    }
                }
            } else {
                download(DraftRef(link.remoteId, remoteVersion), epoch, link)
            }
        } else if (link.dirty && draft.canUpload()) {
            upload(link.localId, null)
        }
        return false
    }

    private suspend fun download(ref: DraftRef, epoch: String, prior: DraftLink?) {
        val record = try { client.draft(ref.id) } catch (error: MailException) {
            if (error.code != 404) throw error
            return
        }
        checkSession()
        if (record.id != ref.id || record.version < ref.version) invalidResponse()
        if (record.deleted) return
        saveRemote(record, epoch, prior)
    }

    private fun saveRemote(record: DraftRecord, epoch: String, prior: DraftLink?) {
        val body = record.draft?.takeIf { it.id == record.id } ?: invalidResponse()
        store.draftTransaction {
            if (store.accounts().none { it.id == body.accountId }) return@draftTransaction
            if (prior != null && (store.draftLink(prior.localId) != prior || editing() == prior.localId)) {
                return@draftTransaction
            }
            val previous = prior?.let { store.draft(it.localId) }
            val discarded = prior != null && previous == null
            if (discarded) store.unlinkDraft(prior.localId)
            val localId = previous?.id ?: newId()
            store.writeDraft(body.local(localId).copy(keptNewerVersion = discarded || previous?.keptNewerVersion == true))
            store.linkDraft(DraftLink(localId, record.id, body.accountId, epoch, record.version, dirty = false))
        }
    }

    private suspend fun upload(localId: String, index: DraftIndex?, refreshId: Boolean = true) {
        val pending = store.draftTransaction {
            val draft = store.draft(localId)?.takeIf { it.canUpload() } ?: return@draftTransaction null
            if (store.accounts().none { it.id == draft.accountId }) return@draftTransaction null
            val link = store.draftLink(localId) ?: index?.let {
                DraftLink(localId, it.createPrefix + newId(), draft.accountId, it.epoch)
            } ?: return@draftTransaction null
            val request = PutDraft(draft.bodyFor(link.remoteId), link.version, newId())
            link.copy(upload = request).also(store::linkDraft)
        } ?: return
        try {
            commitUpload(pending, canRefreshId = refreshId && pending.version == 0L)
        } catch (error: MailException) {
            if (error.code != 409 || error.reason != "draft_generation_expired" || !refreshId) throw error
            val fresh = index()
            if (fresh.epoch != pending.epoch) {
                conflict(pending)
                return
            }
            val retry = store.draftTransaction {
                if (store.draftLink(localId) != pending) return@draftTransaction false
                store.unlinkDraft(localId)
                true
            }
            if (retry) upload(localId, fresh, refreshId = false)
        }
    }

    private suspend fun commitUpload(link: DraftLink, canRefreshId: Boolean = false): Boolean {
        val request = requireNotNull(link.upload)
        checkSession()
        val result = try { client.putDraft(request) } catch (error: MailException) {
            checkSession()
            if (error.code == 409) {
                // Replaying a previous attempt may refer to a draft already sent and retired.
                if (canRefreshId && error.reason == "draft_generation_expired") throw error
                store.draftTransaction {
                    // Discard may have replaced this upload with a conditional delete in flight.
                    if (store.draftLink(link.localId)?.upload == request) conflict(link)
                }
                return false
            }
            if (error.code == 404 && error.reason == "draft_target_missing") {
                conflict(link, missingTarget = true)
                return false
            }
            if (error.code in listOf(400, 404, 413)) store.draftTransaction {
                if (store.draftLink(link.localId) == link) {
                    if (link.version == 0L) store.unlinkDraft(link.localId)
                    else store.linkDraft(link.copy(upload = null))
                }
            }
            throw error
        }
        checkSession()
        if (result.id != link.remoteId || result.operationId != request.operationId ||
            result.version != link.version + 1 || result.deleted || result.draft != request.draft) invalidResponse()
        store.draftTransaction {
            val current = store.draftLink(link.localId) ?: return@draftTransaction
            if (current.remoteId != link.remoteId) return@draftTransaction
            val latest = store.draft(link.localId)
            val changed = latest == null || !latest.canUpload() || latest.bodyFor(link.remoteId) != request.draft
            store.linkDraft(current.copy(version = result.version, accountId = request.draft.accountId,
                dirty = changed, upload = null, discardedUploadId = null))
        }
        return true
    }

    private suspend fun discard(link: DraftLink, remoteVersion: Long): Boolean {
        var version = link.version
        if (version != remoteVersion) {
            // An interrupted save may have completed just before the user discarded the draft.
            val record = client.draft(link.remoteId)
            checkSession()
            if (record.id != link.remoteId || record.version < remoteVersion) invalidResponse()
            if (record.deleted) {
                store.unlinkDraft(link.localId)
                return false
            }
            if (link.discardedUploadId == null || record.operationId != link.discardedUploadId ||
                record.version != version + 1) {
                saveRemote(record, link.epoch, link)
                return false
            }
            version = record.version
        }
        return !remove(link.copy(version = version))
    }

    /** Persist the conditional DELETE before HTTP so a lost claim response is safe to replay. */
    private suspend fun remove(link: DraftLink): Boolean {
        checkSession()
        val pending = store.draftTransaction {
            val current = store.draftLink(link.localId) ?: return@draftTransaction null
            if (current.remoteId != link.remoteId) return@draftTransaction null
            current.copy(version = link.version, deleteId = current.deleteId ?: newId()).also(store::linkDraft)
        } ?: return false
        val request = DeleteDraft(pending.version, requireNotNull(pending.deleteId))
        val result = try { client.deleteDraft(link.remoteId, request) } catch (error: MailException) {
            checkSession()
            if (error.code !in listOf(404, 409)) throw error
            if (error.code == 409 && store.draft(link.localId) == null) {
                // Keep the discard identity until we can distinguish a late save from a newer edit.
                return false
            }
            conflict(link)
            return false
        }
        checkSession()
        if (result.id != link.remoteId || result.operationId != request.operationId ||
            result.version != request.version + 1 || !result.deleted || result.draft != null) invalidResponse()
        store.unlinkDraft(link.localId)
        return true
    }

    /** No send ID exists until any previously shared copy has been claimed. */
    suspend fun prepareSend(original: Draft): Draft = withContext(store.dispatcher) {
        mutex.withLock {
            checkSession()
            val link = store.draftLink(original.id)
            if (link != null) {
                if (index().epoch != link.epoch) {
                    conflict(link)
                    throw MailException(409, CHANGED)
                }
                if (link.upload != null && !commitUpload(link)) throw MailException(409, CHANGED)
                val current = store.draftLink(original.id) ?: throw MailException(409, CHANGED)
                if (!remove(current)) throw MailException(409, CHANGED)
            }
            checkSession()
            store.draftTransaction {
                if (original.needsReview || store.draft(original.id) != original ||
                    store.accounts().none { it.id == original.accountId }) throw MailException(409, CHANGED)
                original.copy(operationId = newId(), sendStatus = "pending").also(store::writeDraft)
            }
        }
    }

    private fun invalidResponse(): Nothing =
        throw MailException(502, "The server returned inconsistent draft data. Try syncing again.", transient = false)
}
