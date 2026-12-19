package com.cloudmail.app

import kotlin.time.Instant

/** The same filters drive each network page and the encrypted offline scan. */
data class MailSearch(
    val phrase: String,
    val read: Boolean? = null,
    val hasAttachment: Boolean? = null,
    val after: String? = null,
    val before: String? = null,
    val folder: String? = null,
    val accountId: Long? = null,
    val from: String? = null,
    val to: String? = null,
    val subject: String? = null,
    val starred: Boolean? = null,
    val cc: String? = null,
    val bcc: String? = null
) {
    fun matchesFields(message: Message): Boolean {
        if (message.deleted || (accountId != null && accountId != message.accountId)) return false
        if (folder != null && !message.inFolder(folder)) return false
        if (read != null && read != message.read) return false
        if (starred != null && starred != message.starred) return false
        if (hasAttachment != null && hasAttachment != message.attachments.isNotEmpty()) return false
        if (after != null && message.receivedAt.take(10) < after) return false
        if (before != null && message.receivedAt.take(10) > before) return false
        if (from != null && !message.fromAddress.contains(from, true) && !message.fromName.contains(from, true)) return false
        if (to != null && message.to.none { it.contains(to, true) }) return false
        if (cc != null && message.cc.none { it.contains(cc, true) }) return false
        if (bcc != null && (message.folder != "sent" || message.bcc.none { it.contains(bcc, true) })) return false
        return subject == null || message.subject.contains(subject, true)
    }

    fun matches(message: Message): Boolean {
        if (!matchesFields(message)) return false
        if (phrase.isEmpty()) return true
        val originalHtml = message.cachedHtmlSource.ifEmpty { message.html }
        return listOf(message.subject, message.fromAddress, message.fromName, message.text, originalHtml)
            .any { it.contains(phrase, true) } ||
            message.to.any { it.contains(phrase, true) } || message.cc.any { it.contains(phrase, true) } ||
            (message.folder == "sent" && message.bcc.any { it.contains(phrase, true) })
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    fun validationError(): String? {
        if (listOfNotNull(phrase, from, to, cc, bcc, subject).any { it.length > 200 }) {
            return "Use at most 200 characters per search field."
        }
        for (date in listOfNotNull(after, before)) {
            if (date.length != 10 || runCatching { Instant.parse(date + "T00:00:00Z").toString().take(10) }.getOrNull() != date) {
                return "Enter a valid date in YYYY-MM-DD format."
            }
        }
        if (before != null && after != null && before < after) return "The end date must be on or after the start date."
        return null
    }
}

internal fun Message.inFolder(folder: String): Boolean = when (folder) {
    "star", "starred" -> starred
    else -> this.folder == folder
}

private val searchToken = Regex("""(?<!\S)(from|to|cc|bcc|subject|is|in|has|after|before):(?:"([^"]+)"|([^\s"]+))(?=\s|$)""", RegexOption.IGNORE_CASE)

internal fun withoutSearchFilter(query: String, key: String, values: Set<String>): String =
    searchToken.replace(query) { token ->
        val operand = token.groupValues[2].ifEmpty { token.groupValues[3] }
        if (key.equals(token.groupValues[1], true) && operand.lowercase() in values) "" else token.value
    }.trim()

internal fun parseMailSearch(
    query: String,
    accountId: Long?,
    read: Boolean? = null,
    hasAttachment: Boolean? = null,
    after: String? = null,
    before: String? = null
): MailSearch {
    var search = MailSearch("", read, hasAttachment, after, before, accountId = accountId)
    val phrase = searchToken.replace(query) { match ->
        val key = match.groupValues[1].lowercase()
        val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
        search = when (key) {
            "from" -> search.copy(from = value)
            "to" -> search.copy(to = value)
            "cc" -> search.copy(cc = value)
            "bcc" -> search.copy(bcc = value)
            "subject" -> search.copy(subject = value)
            "after" -> search.copy(after = value)
            "before" -> search.copy(before = value)
            "is" -> when (value.lowercase()) {
                "read" -> search.copy(read = true)
                "unread" -> search.copy(read = false)
                "starred" -> search.copy(starred = true)
                else -> return@replace match.value
            }
            "in" -> when (val folder = value.lowercase()) {
                "sent", "inbox", "starred" -> search.copy(folder = folder)
                else -> return@replace match.value
            }
            "has" -> if (value.equals("attachment", true)) search.copy(hasAttachment = true)
                else return@replace match.value
            else -> return@replace match.value
        }
        ""
    }
    return search.copy(phrase = phrase.trim().replace(Regex("""\s{2,}"""), " "))
}
