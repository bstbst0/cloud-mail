package com.cloudmail.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NotificationTargetTest {
    @Test fun localNotificationIdentifierIsBoundToTheCurrentOwnerAndMessage() {
        val owner = "https://mail.example#7"
        val identifier = "$owner#42"
        assertEquals(NotificationTarget(42, owner), NotificationRouting.resolveIdentifier(42, identifier, owner))
        assertNull(NotificationRouting.resolveIdentifier(42, identifier, null))
        assertNull(NotificationRouting.resolveIdentifier(42, identifier, "https://mail.example#8"))
        assertNull(NotificationRouting.resolveIdentifier(42, identifier, "https://other.example#7"))
        assertNull(NotificationRouting.resolveIdentifier(43, identifier, owner))
        assertNull(NotificationRouting.resolveIdentifier(0, "$owner#0", owner))
        assertNull(NotificationRouting.resolveIdentifier(42, "42", owner))
    }

    @Test fun notificationOwnerRequiresBothServerAndUnexpiredSession() {
        val session = Session("fixture", 7, "user@example.invalid", 100)
        val secrets = mutableMapOf("session" to MailJson.encodeToString(Session.serializer(), session))
        assertNull(NotificationRouting.currentOwner(secrets::get, 99))
        secrets["server"] = "https://mail.example"
        assertEquals("https://mail.example#7", NotificationRouting.currentOwner(secrets::get, 99))
        assertNull(NotificationRouting.currentOwner(secrets::get, 100))
        secrets.remove("session")
        assertNull(NotificationRouting.currentOwner(secrets::get, 99))
    }
}
