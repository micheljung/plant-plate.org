package com.plantplate.db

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
  private val db = PlantPlateDb(driver)
  val queries: RecipientQueries = db.recipientQueries
  val searchJobQueries: SearchJobQueries = db.searchJobQueries
  val candidateQueries: CandidateQueries = db.candidateQueries
  val submissionQueries: SubmissionQueries = db.submissionQueries
  val requestQueries: RequestQueries = db.requestQueries
  val outboxQueries: OutboxQueries = db.outboxQueries
  val osmListingQueries: OsmListingQueries = db.osmListingQueries
  val importJobQueries: ImportJobQueries = db.importJobQueries
  val mailStopQueries: MailStopQueries = db.mailStopQueries

  private val closed = AtomicBoolean(false)

  fun ensureOpen() {
    if (closed.get()) throw DatabaseClosedException()
  }

  fun close() {
    if (closed.compareAndSet(false, true)) driver.close()
  }

  companion object {
    private const val SCHEMA_VERSION = 7L

    fun open(path: String): Database {
      File(path).absoluteFile.parentFile?.mkdirs()
      val driver = JdbcSqliteDriver(
        "jdbc:sqlite:$path",
        Properties().apply {
          put("journal_mode", "WAL")
          put("busy_timeout", "5000")
          put("foreign_keys", "true")
          // Zeroes deleted content (ciphertexts, hashes) in the main file. Set here, not by a one-off
          // PRAGMA, because every statement opens its own connection. WAL frames keep old page
          // images until the next checkpoint; no plaintext visitor address is ever written.
          put("secure_delete", "true")
        },
      )
      ensureSchema(driver)
      return Database(driver)
    }

    /**
     * The recipient columns added after v1 by ALTER TABLE, in CREATE order (`Recipient.sq`): v2
     * `pixel_token`, `opened_at`; v3 the business columns and `delisted_at`; v7 `opted_out_at`, `old_promise_at`.
     */
    private val addedColumns = listOf(
      "pixel_token" to "TEXT",
      "opened_at" to "INTEGER",
      "osm_ref" to "TEXT",
      "business_name" to "TEXT",
      "business_city" to "TEXT",
      "business_website" to "TEXT",
      "delisted_at" to "INTEGER",
      "opted_out_at" to "INTEGER",
      "old_promise_at" to "INTEGER",
    )

    /** The request columns added after v4, in CREATE order (`Request.sq`): v6 `basket_hash`. */
    private val addedRequestColumns = listOf("basket_hash" to "TEXT")

    /** The submission columns added after v3, in CREATE order (`Submission.sq`): v7 `photo`, `revision`. */
    private val addedSubmissionColumns = listOf("photo" to "BLOB", "revision" to "INTEGER NOT NULL DEFAULT 0")

    /** The stop-rule view (`MailStop.sq`); dropped and recreated by [ensureSchema] on every start. */
    private const val DROP_STOP_VIEW = "DROP VIEW IF EXISTS mail_stopped"

    /** The column names of [table]; empty when it does not exist. */
    private fun columnsOf(driver: SqlDriver, table: String): Set<String> = driver.executeQuery(
      identifier = null,
      sql = "PRAGMA table_info($table)",
      mapper = { cursor ->
        QueryResult.Value(buildSet { while (cursor.next().value) add(cursor.getString(1)!!) })
      },
      parameters = 0,
    ).value

    /**
     * Brings a file at `user_version` 0 (new, or a v1 run that crashed before setting it), 1 to 6 to
     * [SCHEMA_VERSION]. Every step is one idempotent statement and `user_version` is set last, so a run
     * that crashed half-way is completed by the next one:
     * 1. add each missing column of [addedColumns] and [addedRequestColumns], in list order, if the
     *    table already exists (a partial upgrade thus still ends in CREATE order);
     * 2. give every row without one a pixel token (same 32 hex format as the app's tokens);
     * 3. Schema.create, all IF NOT EXISTS: new tables and indexes, existing ones are skipped;
     * 4. v4 backfill, each statement guarded by NOT EXISTS: B1 a `legacy` request per recipient, B2 its
     *    `restaurant` outbox row with the recipient's send state, B3 freeze the recipient's queued and
     *    sending rows as failed/internal, so a pre-v4 binary on this file mails nothing.
     * v5 only adds tables and indexes (step 3): `osm_listing`, `osm_delisted`, `import_job` and
     * `recipient_osm_ref`; the backfill (step 4) runs only for a file below v4, so live outbox rows of a
     * v4 file are never touched. v6 adds `request.basket_hash` (step 1) and its index (step 3); no backfill.
     * v7 adds `recipient.opted_out_at`, `recipient.old_promise_at`, `submission.photo` and
     * `submission.revision` (step 1), the `mail_stopped` view (step 3) and, only for a file below v7,
     * backfill B7 after step 4: every recipient whose restaurant mail may have been delivered under the old
     * text gets `old_promise_at` (guarded by `old_promise_at IS NULL`).
     * The columns come first because Schema.create skips an existing recipient table and would then
     * fail on the pixel_token index of a v1-era table. A v4 or newer file never runs step 4 again.
     *
     * The `mail_stopped` view is dropped before the ALTERs and recreated by Schema.create, and on a file
     * already at [SCHEMA_VERSION] (or newer) it is dropped and recreated too, so a changed view
     * definition always reaches existing files.
     */
    internal fun ensureSchema(driver: SqlDriver) {
      val version = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
      ).value
      driver.execute(null, DROP_STOP_VIEW, 0)
      if (version >= SCHEMA_VERSION) {
        // Every statement is IF NOT EXISTS: on a complete file this only recreates the view.
        PlantPlateDb.Schema.create(driver)
        return
      }
      val columns = columnsOf(driver, "recipient")
      if (columns.isNotEmpty()) {
        for ((name, type) in addedColumns) {
          if (name !in columns) driver.execute(null, "ALTER TABLE recipient ADD COLUMN $name $type", 0)
        }
        driver.execute(
          null,
          "UPDATE recipient SET pixel_token = lower(hex(randomblob(16))) WHERE pixel_token IS NULL",
          0,
        )
      }
      val requestColumns = columnsOf(driver, "request")
      if (requestColumns.isNotEmpty()) {
        for ((name, type) in addedRequestColumns) {
          if (name !in requestColumns) driver.execute(null, "ALTER TABLE request ADD COLUMN $name $type", 0)
        }
      }
      val submissionColumns = columnsOf(driver, "submission")
      if (submissionColumns.isNotEmpty()) {
        for ((name, type) in addedSubmissionColumns) {
          if (name !in submissionColumns) driver.execute(null, "ALTER TABLE submission ADD COLUMN $name $type", 0)
        }
      }
      PlantPlateDb.Schema.create(driver)
      val db = PlantPlateDb(driver)
      if (version < 4) {
        db.requestQueries.adoptOrphanRecipients()
        db.outboxQueries.backfillLegacy()
        db.recipientQueries.freezeBackfilled()
      }
      if (version < 7) db.recipientQueries.markOldPromise(System.currentTimeMillis())
      driver.execute(null, "PRAGMA user_version = $SCHEMA_VERSION", 0)
    }
  }
}
