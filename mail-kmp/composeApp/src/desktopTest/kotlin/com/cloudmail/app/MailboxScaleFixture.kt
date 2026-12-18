package com.cloudmail.app

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.cloudmail.db.MailDatabase
import com.sun.management.ThreadMXBean
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.lang.management.ManagementFactory
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DesktopPlatform probes the user's vault on construction. Mirror its AES-256-GCM
 * operations with a fresh, in-memory key per fixture and never access the native vault.
 */
internal class MailboxScaleFixture(
    client: HttpClient,
    private val file: File,
    private val size: Int,
    private val trial: Int,
) : PlatformServices by TestPlatform(client), AutoCloseable {
    override val cacheDispatcher = Dispatchers.Main
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private var driver = openDriver().also { MailDatabase.Schema.create(it) }
    var encryptions = 0
        private set
    var decryptions = 0
        private set
    private var decryptedBytes = 0L

    private fun openDriver() = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    override fun databaseDriver() = driver
    override fun close() = driver.close()

    fun reopen() {
        driver.close()
        driver = openDriver()
    }

    override fun encrypt(bytes: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        encryptions++
        return iv + cipher.doFinal(bytes)
    }

    override fun decrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        decryptions++
        decryptedBytes += plain.size
        return plain
    }

    fun <T> measure(operation: String, block: () -> T): T = batch(operation) { time(block) }

    /** Only time the cache operations. Generate each input page outside its timed block. */
    fun <T> batch(operation: String, block: Timer.() -> T): T {
        encryptions = 0
        decryptions = 0
        decryptedBytes = 0
        val timer = Timer()
        val result = timer.block()
        if (trial > 0) {
            println("MAILBOX_SCALE,$trial,$size,$operation,${timer.calls},${timer.elapsedNs},${timer.allocatedBytes}," +
                "$encryptions,$decryptions,$decryptedBytes,${file.length()}")
        }
        return result
    }

    class Timer {
        private val bean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
        var calls = 0
            private set
        var elapsedNs = 0L
            private set
        var allocatedBytes = if (bean == null) -1L else 0L
            private set

        fun <T> time(block: () -> T): T {
            val allocated = bean?.currentThreadAllocatedBytes ?: 0L
            val start = System.nanoTime()
            val result = block()
            elapsedNs += System.nanoTime() - start
            if (bean != null) allocatedBytes += bean.currentThreadAllocatedBytes - allocated
            calls++
            return result
        }
    }
}
