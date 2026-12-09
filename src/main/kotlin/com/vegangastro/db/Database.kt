package com.vegangastro.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

class DatabaseClosedException : IllegalStateException("database is closed")

/**
 * Owns the SQLDelight driver. Outside transactions the JDBC SQLite driver opens a fresh connection
 * per statement (pragmas reapplied from [Properties]); this app uses no transactions.
 *
 * The internal constructor is a test seam (e.g. a failing driver); production code uses [open].
 */
class Database internal constructor(val driver: SqlDriver) {
  val queries: RecipientQueries = VeganGastroDb(driver).recipientQueries

  private val closed = AtomicBoolean(false)

  fun ensureOpen() {
    if (closed.get()) throw DatabaseClosedException()
  }

  fun close() {
    if (closed.compareAndSet(false, true)) driver.close()
  }

  companion object {
    private const val SCHEMA_VERSION = 1L

    fun open(path: String): Database {
      File(path).absoluteFile.parentFile?.mkdirs()
      val driver = JdbcSqliteDriver(
        "jdbc:sqlite:$path",
        Properties().apply {
          put("journal_mode", "WAL")
          put("busy_timeout", "5000")
          put("foreign_keys", "true")
        },
      )
      createSchemaIfNeeded(driver)
      return Database(driver)
    }

    /**
     * Runs Schema.create while `user_version` is 0. Every statement is IF NOT EXISTS, so a run that
     * crashed half-way is completed by the next one; `user_version` is set only afterwards.
     */
    internal fun createSchemaIfNeeded(driver: SqlDriver) {
      val version = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
      ).value
      if (version == 0L) {
        VeganGastroDb.Schema.create(driver)
        driver.execute(null, "PRAGMA user_version = $SCHEMA_VERSION", 0)
      }
    }
  }
}
