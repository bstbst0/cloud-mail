package com.cloudmail.app

import kotlin.test.*

class AndroidPushTest {
    private val validToken = "fcm-device-token-android-abcdefghijklmnopqrstuvwxyz012345"

    @Test fun validatesPushTokenFormatAndBounds() {
        assertTrue(AndroidPushProtocol.isValidToken(validToken))
        assertFalse(AndroidPushProtocol.isValidToken(null))
        assertFalse(AndroidPushProtocol.isValidToken(""))
        assertFalse(AndroidPushProtocol.isValidToken("too-short"))
        assertFalse(AndroidPushProtocol.isValidToken("bad token with spaces and chars!"))
        assertFalse(AndroidPushProtocol.isValidToken("a".repeat(513)))
    }

    @Test fun acceptsOnlyNewMailWakeUpPayload() {
        assertTrue(AndroidPushProtocol.isWakeUpPayload(mapOf("type" to "new_mail")))
        assertFalse(AndroidPushProtocol.isWakeUpPayload(emptyMap()))
        assertFalse(AndroidPushProtocol.isWakeUpPayload(mapOf("type" to "other")))
        assertFalse(AndroidPushProtocol.isWakeUpPayload(mapOf("subject" to "hello")))
    }

    @Test fun skipsDuplicateRegistrationForUnchangedToken() {
        assertTrue(AndroidPushProtocol.shouldRegister(validToken, null))
        assertTrue(AndroidPushProtocol.shouldRegister(validToken, "different-token-value-01234567890123456789"))
        assertFalse(AndroidPushProtocol.shouldRegister(validToken, validToken))
        assertFalse(AndroidPushProtocol.shouldRegister("short", null))
    }
}
