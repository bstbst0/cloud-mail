package com.cloudmail.app.presentation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.cloudmail.app.*
import kotlin.test.*

class RecipientSuggestionsTest {
    private val draft = Draft("draft", 1)
    private val state = AppState(
        session = Session("fixture", 1, "login@example.test", 4_000_000_000),
        accounts = listOf(Account(1, "me@example.test"), Account(2, "work@example.test")),
        messages = listOf(
            Message(
                5, 1, " Alice@example.test ", "Alice Baker",
                text = "text@example.test",
                to = listOf("ME@example.test", "list@example.test", "WORK@example.test"),
                cc = listOf("friend@example.test", "LIST@example.test", "login@example.test"),
                bcc = listOf("hidden@example.test"),
            ),
            Message(4, 1, "alice@example.test", "Older name"),
            Message(3, 2, "colleague@example.test", to = listOf("team@example.test")),
            Message(2, 1, "deleted@example.test", deleted = true, cc = listOf("gone@example.test")),
            Message(1, 1, "me@example.test", folder = "sent", to = listOf("sent@example.test"),
                cc = listOf("copy@example.test"), bcc = listOf("private@example.test")),
        ),
        drafts = listOf(draft.copy(to = "draft-only@example.test")),
        offline = true,
    )

    @Test fun onlyVisibleEnvelopeContactsAreAvailableToTheAuthorizedSender() {
        assertEquals(
            listOf(
                RecipientContact("Alice@example.test", "Alice Baker"),
                RecipientContact("list@example.test"),
                RecipientContact("friend@example.test"),
            ),
            visibleRecipientContacts(state, 1),
        )
        assertEquals(
            listOf("sent@example.test", "copy@example.test"),
            visibleRecipientContacts(state.copy(folder = "sent"), 1).map { it.address },
        )
        val results = state.copy(search = com.cloudmail.app.MailSearch(""), messages = listOf(state.messages.last()))
        assertEquals(listOf("sent@example.test", "copy@example.test"), visibleRecipientContacts(results, 1).map { it.address })
        assertEquals(
            listOf("colleague@example.test", "team@example.test"),
            visibleRecipientContacts(state, 2).map { it.address },
        )
    }

    @Test fun revokedSenderAndStaleMailboxSnapshotsDoNotSupplyContacts() {
        assertTrue(visibleRecipientContacts(state.copy(session = null), 1).isEmpty())
        assertTrue(visibleRecipientContacts(state.copy(accounts = state.accounts.drop(1)), 1).isEmpty())
        assertTrue(visibleRecipientContacts(state.copy(selectedAccountId = 2), 1).isEmpty())
        assertTrue(visibleRecipientContacts(state.copy(searching = true), 1).isEmpty())
        assertTrue(visibleRecipientContacts(state.copy(folder = "star"), 1).isEmpty())
        val starred = state.messages.last().copy(starred = true)
        assertEquals(
            listOf("sent@example.test", "copy@example.test"),
            visibleRecipientContacts(state.copy(folder = "star", messages = listOf(starred)), 1).map { it.address },
        )
    }

    @Test fun invalidOrMultipleAddressesCannotBeInsertedFromAnEnvelopeValue() {
        val invalid = listOf(
            "", "no-domain@", "missing-at", "broken@domain", "multi@@example.test", "a..b@example.test",
            "a@example.test;b@example.test", "a@example.test,b@example.test", "a b@example.test",
            "mailto:a@example.test", "a@example.test/path", "a@.example.test", "a@example..test",
            "a\r\nb@example.test", "a\u202Eb@example.test", "<a@example.test>", "x".repeat(321) + "@example.test",
        )
        val messages = listOf(
            Message(2, 1, to = invalid + "first+alias@example.test"),
            Message(1, 1, "FIRST+alias@example.test", "陳\u202E小\r\n明"),
        )
        val contacts = visibleRecipientContacts(state.copy(messages = messages), 1)
        assertEquals(listOf(RecipientContact("first+alias@example.test", "陳小明")), contacts)
        assertEquals(contacts, recipientSuggestions(contacts, draft, "小明"))
        assertEquals(contacts, recipientSuggestions(contacts, draft, "+ALIAS"))
    }

    @Test fun prefixesRankFirstAndEnteredAddressesAcrossAllThreeFieldsAreExcluded() {
        val contacts = visibleRecipientContacts(state, 1)
        assertEquals(listOf(contacts[0]), recipientSuggestions(contacts, draft, " bakeR "))
        assertEquals(listOf(contacts[1], contacts[0]), recipientSuggestions(contacts, draft, "li"))
        val entered = draft.copy(
            to = "first@example.test; ALICE@example.test,  ex",
            cc = "List@example.test ;",
            bcc = " FRIEND@example.test",
        )
        assertTrue(recipientSuggestions(contacts, entered, "ex").isEmpty())
        assertTrue(recipientSuggestions(contacts, draft, " ").isEmpty())
        assertTrue(recipientSuggestions(contacts, draft, "absent").isEmpty())
    }

    @Test fun replacingTheCurrentTokenPreservesOtherRecipientsWhitespaceAndCaret() {
        val text = "first@example.test;  Ali  ,last@example.test"
        val token = assertNotNull(recipientToken(TextFieldValue(text, TextRange(text.indexOf("li")))))
        assertEquals("Ali", token.query)
        val next = token.complete(text, "alice@example.test")
        assertEquals("first@example.test;  alice@example.test  ,last@example.test", next.text)
        assertEquals(TextRange(next.text.indexOf("  ,")), next.selection)
        val last = "first@example.test, a"
        assertEquals("a", recipientToken(TextFieldValue(last, TextRange(last.length)))?.query)
    }

    @Test fun blankTokensAndSelectionsDoNotOfferDestructiveReplacement() {
        for (text in listOf("", "   ", "a@b.test,", "a@b.test;  ", ",;")) {
            assertNull(recipientToken(TextFieldValue(text, TextRange(text.length))))
        }
        assertNull(recipientToken(TextFieldValue("alice,bob", TextRange(2, 7))))
        assertNull(recipientToken(TextFieldValue("alice", TextRange(5, 1))))
    }

    @Test fun tenThousandMessagesStillReturnBoundedResultsAndFindTheLastSender() {
        val messages = List(10_000) { Message(it.toLong() + 1, 1, "person$it@example.test") }
        val contacts = visibleRecipientContacts(state.copy(messages = messages), 1)
        assertEquals(10_000, contacts.size)
        assertEquals(contacts.take(4), recipientSuggestions(contacts, draft, "person"))
        assertEquals(listOf(contacts.last()), recipientSuggestions(contacts, draft, "person9999"))
    }
}
