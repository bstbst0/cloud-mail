package com.cloudmail.app

import kotlinx.serialization.Serializable

// The wire format deliberately excludes files, local paths, delivery status and operations.
@Serializable
internal data class DraftBody(
    val id: String, val accountId: Long, val to: String = "", val cc: String = "", val bcc: String = "",
    val subject: String = "", val text: String = "", val html: String = "", val replyToId: Long? = null
) {
    fun local(localId: String) = Draft(localId, accountId, to, cc, bcc, subject, text, html, replyToId)
}

internal fun Draft.bodyFor(remoteId: String) =
    DraftBody(remoteId, accountId, to, cc, bcc, subject, text, html, replyToId)

@Serializable internal data class DraftRef(val id: String, val version: Long)
@Serializable internal data class DraftIndex(val epoch: String, val createPrefix: String, val drafts: List<DraftRef>)
@Serializable internal data class DraftRecord(
    val id: String, val version: Long, val deleted: Boolean, val draft: DraftBody?, val operationId: String?
)
@Serializable internal data class PutDraft(val draft: DraftBody, val version: Long, val operationId: String)
@Serializable internal data class DeleteDraft(val version: Long, val operationId: String)

/** Stored in the encrypted owner partition, independently of the editable local body. */
@Serializable internal data class DraftLink(
    val localId: String, val remoteId: String, val accountId: Long, val epoch: String,
    val version: Long = 0, val dirty: Boolean = true, val upload: PutDraft? = null,
    val deleteId: String? = null, val discardedUploadId: String? = null
)
