@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.cloudmail.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class DesktopNotificationsTest {
    private val root = Files.createTempDirectory("cloud-mail-notification-test").toFile()
    private val vault = FixtureVault()
    private val tray = RecordingTray()
    private val session = Session("fixture", 1, "owner@example.invalid", 4_000_000_000)
    private val mail = Message(
        7, 1, fromAddress = "private@example.invalid", fromName = "Private sender",
        subject = "Private subject", text = "Private body", html = "<p>Private HTML</p>",
        to = listOf(session.email)
    )

    @AfterTest fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun unreadInboxBatchesUseOnlyGenericTextAndDeduplicateById() {
        DesktopPlatform(root, vault, tray).use { platform ->
            platform.putSecret("session", MailJson.encodeToString(session))
            platform.notifyMail(emptyList())
            platform.notifyMail(listOf(mail.copy(read = true), mail.copy(deleted = true), mail.copy(folder = "sent")))
            assertTrue(tray.alerts.isEmpty())

            val second = mail.copy(id = 8)
            platform.notifyMail(listOf(mail, mail, second))
            platform.putSecret("session", MailJson.encodeToString(session))
            platform.notifyMail(listOf(second, mail.copy(subject = "Changed")))
            assertEquals(listOf("Cloud Mail" to "You have new mail."), tray.alerts)
            platform.notifyMail(listOf(mail, mail.copy(id = 9)))
            assertEquals(2, tray.alerts.size)
            assertTrue(tray.onEventThread)
        }
        assertFalse(tray.registered)
    }

    @Test fun invalidExpiredAndClearedSessionsCannotPostAndCloseIsFinal() {
        val platform = DesktopPlatform(root, vault, tray)
        val live = MailJson.encodeToString(session)
        val expired = MailJson.encodeToString(session.copy(expiresAt = 1))
        for (credential in listOf(null, "broken", expired, MailJson.encodeToString(session.copy(token = "")))) {
            platform.putSecret("session", credential)
            platform.notifyMail(listOf(mail))
        }
        assertTrue(tray.alerts.isEmpty())
        platform.putSecret("session", live)
        platform.notifyMail(listOf(mail))
        assertTrue(tray.registered)
        platform.putSecret("session", null)
        assertFalse(tray.registered)
        platform.notifyMail(listOf(mail.copy(id = 8)))
        assertEquals(1, tray.alerts.size)
        platform.putSecret("session", MailJson.encodeToString(session.copy(userId = 2)))
        platform.notifyMail(listOf(mail))
        assertEquals(2, tray.alerts.size)
        platform.close()
        platform.close()
        platform.notifyMail(listOf(mail.copy(id = 9)))
        assertFalse(tray.registered)
        assertEquals(2, tray.alerts.size)
    }

    @Test fun deniedOrUnavailableTrayDoesNotBreakSyncOrMarkMailDelivered() {
        DesktopPlatform(root, vault, tray).use { platform ->
            platform.putSecret("session", MailJson.encodeToString(session))
            tray.allow = { false }
            platform.notifyMail(listOf(mail))
            tray.allow = { throw SecurityException("Tray access denied") }
            platform.notifyMail(listOf(mail))
            assertTrue(tray.alerts.isEmpty())
            tray.allow = { true }
            platform.notifyMail(listOf(mail))
            assertEquals(1, tray.alerts.size)
        }
    }

    @Test fun memoryOnlyLoginCannotReappearInTheNextProcess() {
        val unavailable = FixtureVault(available = false)
        DesktopPlatform(root, unavailable, tray).use { platform ->
            assertFalse(platform.persistentSecureStorage)
            platform.putSecret("session", MailJson.encodeToString(session))
            platform.notifyMail(listOf(mail))
            assertEquals(1, tray.alerts.size)
        }
        DesktopPlatform(root, unavailable, tray).use { restarted ->
            assertNull(restarted.secret("session"))
            restarted.notifyMail(listOf(mail.copy(id = 8)))
            assertEquals(1, tray.alerts.size)
            assertFalse(tray.registered)
        }
    }

    @Test fun repeatedRestorationKeepsDeduplicationAndAlertsDoNotReadTheVault() {
        vault.write("session", MailJson.encodeToString(session))
        DesktopPlatform(root, vault, tray).use { platform ->
            repeat(2) {
                assertNotNull(platform.secret("session"))
                platform.notifyMail(listOf(mail))
            }
            assertEquals(1, tray.alerts.size)
            assertEquals(2, vault.sessionReads)
            platform.putSecret("server", "https://second.example.invalid")
            platform.notifyMail(listOf(mail.copy(id = 8)))
            assertFalse(tray.registered)
            assertEquals(1, tray.alerts.size)
        }
    }

    @Test fun trayIsDisabledBeforeARejectedVaultDelete() {
        DesktopPlatform(root, vault, tray).use { platform ->
            platform.putSecret("session", MailJson.encodeToString(session))
            platform.notifyMail(listOf(mail))
            assertTrue(tray.registered)
            vault.rejectDeletes = true
            assertFailsWith<IllegalStateException> { platform.putSecret("session", null) }
            platform.notifyMail(listOf(mail.copy(id = 8)))
            assertFalse(tray.registered)
            assertEquals(1, tray.alerts.size)
        }
    }

    @Test fun logoutDropsAnInFlightBatchEvenAfterAnotherLogin() {
        DesktopPlatform(root, vault, tray).use { platform ->
            platform.putSecret("session", MailJson.encodeToString(session))
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val delayed = object : AbstractList<Message>() {
                override val size = 1
                override fun get(index: Int): Message {
                    started.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    return mail
                }
            }
            val pending = CompletableFuture.runAsync { platform.notifyMail(delayed) }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                platform.putSecret("session", null)
                platform.putSecret("session", MailJson.encodeToString(session.copy(userId = 2)))
            } finally {
                resume.countDown()
            }
            pending.get(5, TimeUnit.SECONDS)
            assertTrue(tray.alerts.isEmpty())
            platform.notifyMail(listOf(mail))
            assertEquals(1, tray.alerts.size)
        }
    }

    @Test fun initialPagesAreSilentPollingNotifiesAndRememberedCacheSurvivesRestart() = runTest {
        val account = Account(1, session.email)
        val pages = ArrayDeque(listOf(
            SyncPage(listOf(mail), listOf(account), "first", true, reset = true),
            SyncPage(listOf(mail.copy(id = 8)), listOf(account), "second", false),
            SyncPage(listOf(mail.copy(id = 9)), listOf(account), "third", false),
            SyncPage(listOf(mail, mail.copy(id = 9)), listOf(account), "fourth", false),
            SyncPage(listOf(mail.copy(id = 10)), listOf(account), "last", false)
        ))
        val cursors = mutableListOf<String?>()
        fun withApp(checks: (MailViewModel) -> Unit) {
            DesktopPlatform(root, vault, tray).use { platform ->
                val client = HttpClient(testEngine { request ->
                    val data = when (request.url.encodedPath.substringAfterLast('/')) {
                        "login" -> MailJson.encodeToString(session)
                        "sync" -> {
                            cursors += request.url.parameters["cursor"]
                            MailJson.encodeToString(pages.removeFirst())
                        }
                        "logout" -> "null"
                        else -> error("Unexpected route")
                    }
                    respond("""{"code":200,"data":$data}""")
                })
                val driver = platform.databaseDriver()
                val model = MailViewModel(object : PlatformServices by platform {
                    override fun databaseDriver() = driver
                    override fun httpClient() = client
                    override val cacheDispatcher = Dispatchers.Main
                })
                try {
                    checks(model)
                } finally {
                    model.dispose()
                    driver.close()
                }
            }
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            withApp { model ->
                model.login("https://mail.example.invalid", session.email, "fixture")
                runCurrent()
                assertEquals(2, model.state.value.messages.size)
                assertTrue(tray.alerts.isEmpty())
                advanceTimeBy(15 * 60_000L)
                runCurrent()
                assertEquals(1, tray.alerts.size)
                assertTrue(tray.registered)
            }
            assertFalse(tray.registered)
            withApp { model ->
                runCurrent()
                assertEquals(3, model.state.value.messages.size)
                assertEquals(1, tray.alerts.size)
                model.refresh()
                runCurrent()
                assertEquals(2, tray.alerts.size)
                model.logout()
                runCurrent()
                assertFalse(tray.registered)
                advanceTimeBy(30 * 60_000L)
                runCurrent()
                assertEquals(listOf(null, "first", "second", "third", "fourth"), cursors)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun nativeTrayAddsAtMostOneIconAndRemovesItWhenSupported() {
        val headless = GraphicsEnvironment.isHeadless()
        val system = if (!headless && SystemTray.isSupported()) SystemTray.getSystemTray() else null
        val original = system?.trayIcons?.toSet().orEmpty()
        val adapter = SystemDesktopTray()
        EventQueue.invokeAndWait {
            try {
                repeat(2) {
                    assertEquals(system != null, adapter.display("Cloud Mail test", "Synthetic notification"))
                    val added = system?.trayIcons?.toSet().orEmpty() - original
                    assertEquals(if (system == null) 0 else 1, added.size)
                }
            } finally {
                adapter.remove()
            }
        }
        assertEquals(original, system?.trayIcons?.toSet().orEmpty())
        println("Desktop tray headless=$headless supported=${system != null} restored=true")
    }

    private class FixtureVault(override val available: Boolean = true) : DesktopSecretStore {
        var sessionReads = 0
        var rejectDeletes = false
        private val values = mutableMapOf<String, String>()
        override fun read(key: String): String? {
            check(available)
            if (key == "session") sessionReads++
            return values[key]
        }
        override fun write(key: String, value: String?) {
            check(available && !(rejectDeletes && value == null))
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class RecordingTray : DesktopTray {
        val alerts = mutableListOf<Pair<String, String>>()
        var allow: () -> Boolean = { true }
        var registered = false
        var onEventThread = true
        override fun display(title: String, body: String): Boolean {
            onEventThread = onEventThread && EventQueue.isDispatchThread()
            if (!allow()) return false
            alerts += title to body
            registered = true
            return true
        }
        override fun remove() {
            onEventThread = onEventThread && EventQueue.isDispatchThread()
            registered = false
        }
    }
}
