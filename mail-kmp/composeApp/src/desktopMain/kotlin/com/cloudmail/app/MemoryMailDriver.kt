package com.cloudmail.app

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.cloudmail.db.MailDatabase
import java.sql.Connection
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal fun memoryMailDriver(): SqlDriver = MemoryMailDriver().also { MailDatabase.Schema.create(it) }

// SQLDelight's SQLite memory driver shares both its connection and its current transaction
// across threads. Use JdbcDriver's thread-local nesting and lend the connection to one
// standalone statement or one complete outer transaction at a time.
private class MemoryMailDriver : JdbcDriver() {
    // An empty JDBC path permits SQLite to spill the temporary database to disk.
    private val sqlite = JdbcSqliteDriver("jdbc:sqlite::memory:")
    private val connection = sqlite.getConnection()
    private val lock = ReentrantLock(true)

    override fun getConnection(): Connection {
        lock.lock()
        return connection
    }

    override fun closeConnection(connection: Connection) = lock.unlock()

    override fun Connection.beginTransaction() {
        try {
            sqlite.run { this@beginTransaction.beginTransaction() }
        } catch (failure: Throwable) {
            transaction = null
            lock.unlock()
            throw failure
        }
    }

    override fun Connection.endTransaction() {
        try {
            sqlite.run { this@endTransaction.endTransaction() }
        } finally {
            lock.unlock()
        }
    }

    override fun Connection.rollbackTransaction() {
        try {
            sqlite.run { this@rollbackTransaction.rollbackTransaction() }
        } finally {
            lock.unlock()
        }
    }

    override fun close() = lock.withLock { sqlite.close() }
    override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
        sqlite.addListener(*queryKeys, listener = listener)
    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
        sqlite.removeListener(*queryKeys, listener = listener)
    override fun notifyListeners(vararg queryKeys: String) = sqlite.notifyListeners(*queryKeys)
}
