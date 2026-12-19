package com.cloudmail.app

private val replyPrefix = Regex("""^(re|回覆|回复)\s*[:：]""", RegexOption.IGNORE_CASE)
private val forwardPrefix = Regex("""^(fw|fwd|轉寄|转发)\s*[:：]""", RegexOption.IGNORE_CASE)

internal fun newDraft(id: String, state: AppState, mode: String, original: Message?): Draft? {
    val accountIds = state.accounts.map { it.id }
    val sender = original?.accountId ?: state.selectedAccountId?.takeIf { it in accountIds }
        ?: state.defaultAccountId?.takeIf { it in accountIds } ?: accountIds.firstOrNull()
    if (sender == null || sender !in accountIds) return null
    if (mode == "new") return Draft(id, sender)
    if (original == null || original.deleted) return null

    val reply = mode == "reply" || mode == "replyAll"
    val sent = original.folder == "sent"
    val own = state.accounts.map { it.email.trim().lowercase() }.toSet()
    val direct = when {
        !reply -> emptyList()
        sent -> original.to.filterNot { it.trim().lowercase() in own }
        else -> listOf(original.fromAddress)
    }.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    val copies = if (mode == "replyAll") {
        val excluded = own + direct.map { it.lowercase() }
        (original.to + original.cc).map { it.trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in excluded }
            .distinctBy { it.lowercase() }
    } else emptyList()
    val prefix = if (reply) replyPrefix else forwardPrefix
    val subject = if (prefix.containsMatchIn(original.subject.trimStart())) original.subject
        else (if (reply) "Re: " else "Fwd: ") + original.subject
    val author = original.fromAddress.ifBlank { original.fromName }.ifBlank { "Unknown sender" }
    val attribution = when {
        !reply -> buildString {
            appendLine("---------- Forwarded message ----------")
            append("From: $author")
            if (original.receivedAt.isNotBlank()) append("\nDate: ${original.receivedAt}")
            if (original.subject.isNotBlank()) append("\nSubject: ${original.subject}")
        }
        original.receivedAt.isBlank() -> "$author wrote:"
        else -> "On ${original.receivedAt}, $author wrote:"
    }
    return Draft(
        id, sender, to = direct.joinToString(", "), cc = copies.joinToString(", "),
        subject = subject,
        text = "\n\n$attribution\n${original.text}",
        replyToId = original.id.takeIf { reply },
        forwardOfId = original.id.takeUnless { reply },
        pendingForwardAttachments = if (reply) emptyList() else original.attachments
    )
}
