package com.cloudmail.app

internal fun newDraft(id: String, state: AppState, mode: String, original: Message?): Draft? {
    val accountIds = state.accounts.map { it.id }
    val sender = original?.accountId ?: state.selectedAccountId
        ?: state.defaultAccountId?.takeIf { it in accountIds } ?: accountIds.firstOrNull()
    if (sender == null || sender !in accountIds) return null
    if (mode == "new") return Draft(id, sender)
    if (original == null || original.deleted) return null

    val reply = mode == "reply" || mode == "replyAll"
    val sent = original.folder == "sent"
    val direct = when {
        !reply -> emptyList()
        sent -> original.to
        else -> listOf(original.fromAddress)
    }.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    val copies = if (mode == "replyAll") {
        val excluded = (state.accounts.map { it.email } + direct).map { it.lowercase() }.toSet()
        (original.to + original.cc).map { it.trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in excluded }
            .distinctBy { it.lowercase() }
    } else emptyList()
    val subject = when {
        !reply -> "Fwd: ${original.subject}"
        original.subject.trimStart().startsWith("Re:", ignoreCase = true) -> original.subject
        else -> "Re: ${original.subject}"
    }
    return Draft(
        id, sender, to = direct.joinToString(", "), cc = copies.joinToString(", "),
        subject = subject,
        text = "\n\nOn ${original.receivedAt}, ${original.fromAddress} wrote:\n${original.text}",
        replyToId = original.id.takeIf { reply }
    )
}
