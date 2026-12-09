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
  private val db = VeganGastroDb(driver)
  val queries: RecipientQueries = db.recipientQueries
  val searchJobQueries: SearchJobQueries = db.searchJobQueries
  val candidateQueries: CandidateQueries = db.candidateQueries

  private val closed = AtomicBoolean(false)

  fun ensureOpen() {
    if (closed.get()) throw DatabaseClosedException()
  }

  fun close() {
    if (closed.compareAndSet(false, true)) driver.close()
  }

  companion object {
    private const val SCHEMA_VERSION = 2L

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
      ensureSchemaV2(driver)
      return Database(driver)
    }

    /**
     * Brings a file at `user_version` 0 (new, or a v1 run that crashed before setting it) or 1 to
     * version 2. Every step is one idempotent statement and `user_version` is set last, so a run that
     * crashed half-way is completed by the next one:
     * 1. add the v2 recipient columns if a recipient table already exists without them;
     * 2. give every row without one a pixel token (same 32 hex format as the app's tokens);
     * 3. Schema.create, all IF NOT EXISTS: new tables and indexes, existing ones are skipped.
     * The columns come first because Schema.create skips an existing recipient table and would then
     * fail on the pixel_token index of a v1-era table.
     */
    internal fun ensureSchemaV2(driver: SqlDriver) {
      val version = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
      ).value
      if (version >= SCHEMA_VERSION) return
      val columns = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA table_info(recipient)",
        mapper = { cursor ->
          QueryResult.Value(buildSet { while (cursor.next().value) add(cursor.getString(1)) })
        },
        parameters = 0,
      ).value
      if (columns.isNotEmpty()) {
        if ("pixel_token" !in columns) driver.execute(null, "ALTER TABLE recipient ADD COLUMN pixel_token TEXT", 0)
        if ("opened_at" !in columns) driver.execute(null, "ALTER TABLE recipient ADD COLUMN opened_at INTEGER", 0)
        driver.execute(
          null,
          "UPDATE recipient SET pixel_token = lower(hex(randomblob(16))) WHERE pixel_token IS NULL",
          0,
        )
      }
      VeganGastroDb.Schema.create(driver)
      driver.execute(null, "PRAGMA user_version = $SCHEMA_VERSION", 0)
    }
  }
}
