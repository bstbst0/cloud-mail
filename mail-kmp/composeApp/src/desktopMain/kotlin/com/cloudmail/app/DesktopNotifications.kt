package com.cloudmail.app

import java.awt.AWTError
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.TrayIcon
import java.time.Instant
import javax.imageio.ImageIO

internal interface DesktopTray {
    fun display(title: String, body: String): Boolean
    fun remove()
}

internal class SystemDesktopTray : DesktopTray {
    private var icon: TrayIcon? = null

    override fun display(title: String, body: String): Boolean {
        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return false
        val current = icon ?: run {
            val resource = javaClass.getResource("/cloud-mail.png") ?: return false
            val image = ImageIO.read(resource) ?: return false
            TrayIcon(image, title).apply {
                isImageAutoSize = true
                SystemTray.getSystemTray().add(this)
                icon = this
            }
        }
        current.displayMessage(title, body, TrayIcon.MessageType.INFO)
        return true
    }

    override fun remove() {
        val current = icon ?: return
        SystemTray.getSystemTray().remove(current)
        icon = null
    }
}

internal class DesktopNotifications(private val tray: DesktopTray) : AutoCloseable {
    // The repository compares IDs against the encrypted cache across restarts.
    // Only the expiry and recent IDs are needed for repeated callbacks in this session.
    private class ActiveSession(val expiresAt: Long) {
        val delivered = linkedSetOf<Long>()
    }

    @Volatile private var active: ActiveSession? = null
    private var closed = false

    fun start(encodedSession: String) {
        val session = runCatching { MailJson.decodeFromString<Session>(encodedSession) }.getOrNull() ?: return
        val expiresAt = session.expiresAt
        if (session.token.isBlank() || expiresAt <= Instant.now().epochSecond) return
        onTrayThread {
            if (!closed && active == null) active = ActiveSession(expiresAt)
        }
    }

    fun show(messages: List<Message>) {
        val session = active ?: return
        val ids = messages.asSequence()
            .filter { it.folder == "inbox" && !it.read && !it.deleted }
            .map { it.id }
            .toSet()
        if (ids.isEmpty()) return
        onTrayThread {
            if (session !== active) return@onTrayThread
            if (session.expiresAt <= Instant.now().epochSecond) {
                clear()
                return@onTrayThread
            }
            val delivered = session.delivered
            if (ids.all { it in delivered }) return@onTrayThread
            if (tray.display("Cloud Mail", "You have new mail.")) {
                for (id in ids) {
                    delivered.add(id)
                    if (delivered.size > 1000) delivered.remove(delivered.first())
                }
            }
        }
    }

    fun reset() = onTrayThread { clear() }

    override fun close() = onTrayThread {
        closed = true
        clear()
    }

    private fun clear() {
        active = null
        tray.remove()
    }

    // Serialize display and teardown on AWT. A denied or unavailable tray must
    // never turn a successful mailbox sync into an error.
    private fun onTrayThread(action: () -> Unit) {
        try {
            if (EventQueue.isDispatchThread()) action() else EventQueue.invokeAndWait(action)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Includes denied access and native tray registration failures.
        } catch (_: AWTError) {
            // A display may disappear after the initial capability check.
        } catch (_: LinkageError) {
            // The runtime may lack the native desktop libraries.
        }
    }
}
