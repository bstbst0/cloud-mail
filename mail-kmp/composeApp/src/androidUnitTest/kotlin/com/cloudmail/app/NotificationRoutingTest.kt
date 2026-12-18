package com.cloudmail.app

import kotlin.test.*

class NotificationRoutingTest {
    private fun session(userId: Long, expiresAt: Long) =
        MailJson.encodeToString(Session.serializer(), Session("token-$userId", userId, "u$userId@example.com", expiresAt))

    private fun secrets(server: String? = "https://mail.example.com", session: String?): (String) -> String? = { key ->
        when (key) {
            "server" -> server
            "session" -> session
            else -> null
        }
    }

    private val future = System.currentTimeMillis() / 1000 + 3600

    @Test fun validTapForCurrentOwnerOpensMessage() {
        val owner = NotificationRouting.currentOwner(secrets(session = session(7, future)))
        assertEquals("https://mail.example.com#7", owner)
        assertEquals(42L, NotificationRouting.resolve(42, "https://mail.example.com#7", owner)?.id)
    }

    @Test fun tapAfterSignOutDoesNotOpenMessage() {
        assertNull(NotificationRouting.currentOwner(secrets(session = null)))
        assertNull(NotificationRouting.resolve(42, "https://mail.example.com#7", null))
    }

    @Test fun tapAfterAccountChangeDoesNotOpenPreviousOwnersMessage() {
        val current = NotificationRouting.currentOwner(secrets(session = session(9, future)))
        assertNull(NotificationRouting.resolve(42, "https://mail.example.com#7", current))
    }

    @Test fun tapOnExpiredSessionDoesNotOpenMessage() {
        val expired = NotificationRouting.currentOwner(secrets(session = session(7, 1)))
        assertNull(expired)
        assertNull(NotificationRouting.resolve(42, "https://mail.example.com#7", expired))
    }

    @Test fun malformedSessionDoesNotOpenMessage() {
        assertNull(NotificationRouting.currentOwner(secrets(session = "not-json")))
        assertNull(NotificationRouting.currentOwner(secrets(server = null, session = session(7, future))))
    }

    @Test fun missingOrInvalidIdsNeverOpen() {
        val owner = "https://mail.example.com#7"
        assertNull(NotificationRouting.resolve(-1, owner, owner))
        assertNull(NotificationRouting.resolve(0, owner, owner))
        assertNull(NotificationRouting.resolve(42, null, owner))
    }

    @Test fun inboxHandsOffExactlyOnce() {
        val target = NotificationTarget(42, "https://mail.example.com#7")
        NotificationOpenInbox.offer(target)
        assertEquals(target, NotificationOpenInbox.take())
        assertNull(NotificationOpenInbox.take())
        NotificationOpenInbox.offer(target)
        NotificationOpenInbox.offer(null)
        assertNull(NotificationOpenInbox.take())
    }

    @Test fun pendingTargetExpiresWhenMailboxIdentityChangesDuringLoading() {
        val target = NotificationTarget(42, "https://mail.example.com#7")
        val state = AppState(serverUrl = "https://mail.example.com", session = Session("fixture", 7, "u7@example.com", future))
        assertTrue(target.matches(state))
        assertFalse(target.matches(state.copy(serverUrl = "https://other.example.com")))
        assertFalse(target.matches(state.copy(session = null)))
        assertFalse(target.matches(state.copy(session = state.session!!.copy(userId = 9))))
        assertFalse(target.matches(state, nowSeconds = future))
    }
}
