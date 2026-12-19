package com.cloudmail.app
import kotlin.test.*
class ContractTest {
    @Test fun offlineSearchUsesOriginalHtmlAndPreservesQuotedSearchTerms() {
        val message = Message(7, 1, html = """<img src="data:image/png;base64,AAAA">""",
            cachedHtmlSource = """<img src="cid:original">""")
        assertFalse(MailSearch("base64").matches(message))
        assertTrue(MailSearch("cid:original").matches(message))
        assertEquals("""subject:"Update is:read" is:starred""",
            withoutSearchFilter("""subject:"Update is:read" is:starred IS:Read""", "is", setOf("read", "unread")))
    }

    @Test fun typedSearchCombinesOperatorsWithPlainTextWithoutCrossingAccountOrBccBoundaries() {
        val search = parseMailSearch("""FROM:"Ana Smith" to:team subject:"New role" is:starred in:sent update""", 5)
        val message = Message(9, 5, fromName = "Ana Smith", subject = "NEW ROLE",
            to = listOf("team@example.com"), text = "A".repeat(550) + "Update", starred = true, folder = "sent")
        assertEquals("update", search.phrase)
        assertTrue(search.matches(message))
        assertFalse(search.matches(message.copy(accountId = 6)))
        assertFalse(search.matches(message.copy(starred = false)))
        assertFalse(search.matches(message.copy(to = emptyList(), bcc = message.to)))
        val hidden = Message(1, 5, bcc = listOf("hidden@example.com"))
        assertFalse(parseMailSearch("hidden", 5).matches(hidden))
        assertFalse(parseMailSearch("bcc:hidden", 5).matches(hidden))
        assertTrue(parseMailSearch("bcc:hidden cc:team", 5).matches(hidden.copy(folder = "sent", cc = message.to)))
        assertEquals("https://example.com", parseMailSearch("https://example.com", null).phrase)
    }
    @Test fun searchDatesUseInclusiveUtcCalendarDaysAndRejectInvalidRanges() {
        val criteria = parseMailSearch("after:2024-02-29 before:2024-02-29 is:unread has:attachment", null)
        assertNull(criteria.validationError())
        val mail = Message(1, 1, receivedAt = "2024-02-29T23:59:59Z", attachments = listOf(Attachment(1, "x")))
        assertTrue(criteria.matches(mail))
        assertFalse(criteria.matches(mail.copy(receivedAt = "2024-03-01T00:00:00Z")))
        assertNotNull(criteria.copy(after = "2023-02-29").validationError())
        assertNotNull(criteria.copy(before = "2024-01-01").validationError())
        assertNotNull(criteria.copy(subject = "x".repeat(201)).validationError())
    }
    @Test fun normalizedWireModelsAndUnknownFields() {
        val message = MailJson.decodeFromString<Message>("""{"id":123,"accountId":4,"fromAddress":"a@example.com","read":true,"starred":false,"unknown":"ignored"}""")
        assertTrue(message.read); assertEquals("inbox", message.folder)
        assertEquals(message, MailJson.decodeFromString<Message>(MailJson.encodeToString(message)))
    }
    @Test fun rawSessionContract() {
        val session = MailJson.decodeFromString<Session>("""{"token":"raw-jwt","userId":2,"email":"me@example.com","expiresAt":1000}""")
        assertEquals("raw-jwt", session.token)
    }
    @Test fun optimisticActionChangesOnlyOwnedStateField() {
        val message = Message(1, 2, subject = "Keep", starred = true)
        assertEquals(message.copy(read = true), applyAction(message, PendingAction("id", 1, "read", true)))
        assertEquals(message.copy(deleted = true), applyAction(message, PendingAction("id", 1, "delete", true)))
    }
    @Test fun serverRejectsTransportAndCredentials() {
        assertFails { ApiClient.validatedServer("http://example.com") }
        assertFails { ApiClient.validatedServer("https://") }
        assertFails { ApiClient.validatedServer("http://example.com", allowLocalHttp = true) }
        assertFails { ApiClient.validatedServer("https://user:password@example.com") }
        assertFails { ApiClient.validatedServer("https://example.com?token=x") }
        assertEquals("https://example.com", ApiClient.validatedServer("https://example.com/"))
        assertEquals("http://localhost:8787", ApiClient.validatedServer("http://localhost:8787", allowLocalHttp = true))
    }
    @Test fun attachmentByteCountAccountsForBase64Padding() {
        assertEquals(1L, OutgoingAttachment("one", "text/plain", "YQ==").size)
        assertEquals(2L, OutgoingAttachment("two", "text/plain", "YWI=").size)
        assertEquals(3L, OutgoingAttachment("three", "text/plain", "YWJj").size)
    }

}
