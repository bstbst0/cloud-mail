package com.cloudmail.app.presentation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.cloudmail.app.AppState
import com.cloudmail.app.Draft

private const val MaxSuggestions = 4
private val separators = charArrayOf(',', ';')
private val bareAddress = Regex("""[^\s,;:<>@."]+(?:\.[^\s,;:<>@."]+)*@[\p{L}\p{N}-]+(?:\.[\p{L}\p{N}-]+)+""")

private fun Char.isInvisibleControl() = isISOControl() || category == CharCategory.FORMAT

internal data class RecipientContact(val address: String, val name: String = "") {
    val addressKey = address.lowercase()
    val nameKey = name.lowercase()
}

/** Only the visible, authorized envelope fields are contacts. Keep the mailbox's existing order. */
internal fun visibleRecipientContacts(state: AppState, accountId: Long): List<RecipientContact> {
    if (state.session == null || state.searching || accountId <= 0 ||
        state.accounts.none { it.id == accountId } ||
        (state.selectedAccountId != null && state.selectedAccountId != accountId)
    ) return emptyList()

    val ownAddresses = state.accounts.mapTo(mutableSetOf()) { it.email.trim().lowercase() }
    ownAddresses += state.session.email.trim().lowercase()
    val contacts = linkedMapOf<String, RecipientContact>()
    fun add(raw: String, name: String = "") {
        val address = raw.trim()
        if (address.length !in 5..320) return
        val key = address.lowercase()
        if (key in ownAddresses) return
        val previous = contacts[key]
        if (previous != null && (previous.name.isNotBlank() || name.isBlank())) return
        if (address.any { it.isWhitespace() || it.isInvisibleControl() } || !bareAddress.matches(address)) return
        val displayName = name.take(100).filterNot { it.isInvisibleControl() }.trim()
            .takeUnless { it.equals(address, ignoreCase = true) }.orEmpty()
        contacts[key] = RecipientContact(previous?.address ?: address, displayName)
    }
    for (message in state.messages) {
        if (message.deleted || message.accountId != accountId) continue
        if (state.folder == "star") {
            if (!message.starred) continue
        } else if (message.folder != state.folder) continue
        add(message.fromAddress, message.fromName)
        message.to.forEach { add(it) }
        message.cc.forEach { add(it) }
    }
    return contacts.values.toList()
}

internal data class RecipientToken(val start: Int, val end: Int, val query: String) {
    fun complete(text: String, address: String): TextFieldValue =
        TextFieldValue(text.replaceRange(start, end, address), TextRange(start + address.length))
}

/** A selection can cover multiple recipients. Only offer completion at an insertion point. */
internal fun recipientToken(value: TextFieldValue): RecipientToken? {
    if (!value.selection.collapsed) return null
    val text = value.text
    val cursor = value.selection.start
    var start = text.lastIndexOfAny(separators, cursor - 1) + 1
    var end = text.indexOfAny(separators, cursor).let { if (it == -1) text.length else it }
    while (start < end && text[start].isWhitespace()) start++
    while (end > start && text[end - 1].isWhitespace()) end--
    if (start == end) return null
    return RecipientToken(start, end, text.substring(start, end))
}

internal fun recipientSuggestions(
    contacts: List<RecipientContact>,
    draft: Draft,
    query: String,
): List<RecipientContact> {
    if (query.isBlank() || contacts.isEmpty()) return emptyList()
    val needle = query.trim().lowercase()
    val entered = listOf(draft.to, draft.cc, draft.bcc)
        .flatMap { it.split(',', ';') }
        .mapTo(mutableSetOf()) { it.trim().lowercase() }

    // Bound work and allocations for common prefixes without sorting the whole mailbox per keystroke.
    val prefixes = mutableListOf<RecipientContact>()
    val others = mutableListOf<RecipientContact>()
    for (contact in contacts) {
        if (contact.addressKey in entered) continue
        if (contact.addressKey.startsWith(needle) || contact.nameKey.startsWith(needle)) {
            prefixes += contact
            if (prefixes.size == MaxSuggestions) return prefixes
        } else if (others.size < MaxSuggestions && (needle in contact.addressKey || needle in contact.nameKey)) {
            others += contact
        }
    }
    return prefixes + others.take(MaxSuggestions - prefixes.size)
}
