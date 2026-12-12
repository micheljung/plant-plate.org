package com.plantplate.db

import com.plantplate.outreach.Business
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.SubmitResult
import com.plantplate.support.MutableClock
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Schema v1/v2 -> v3: the recipient table gains pixel_token and opened_at (v2), then osm_ref,
 * business_name, business_city, business_website and delisted_at (v3), always in CREATE order; the
 * discovery tables (v2) and the submission table (v3) are added.
 */
class MigrationTest {
  private val dir = Files.createTempDirectory("plant-plate-migration").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun jdbc(): Connection = DriverManager.getConnection("jdbc:sqlite:$path")

  private fun exec(vararg sql: String) = jdbc().use { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }

  /** The v1 recipient table and three rows: queued, sent and failed. */
  private fun createV1Table() = exec(
    V1_TABLE,
    """INSERT INTO recipient (address, language, upload_token, status, attempts, next_attempt_at, created_at, updated_at)
       VALUES ('a@restaurant.ch', 'de', 'tok-a', 'queued', 0, 1000, 1000, 1000)""",
    """INSERT INTO recipient (address, language, upload_token, status, attempts, next_attempt_at, created_at, updated_at, sent_at)
       VALUES ('b@restaurant.ch', 'en', 'tok-b', 'sent', 1, 2000, 2000, 3000, 3000)""",
    """INSERT INTO recipient (address, language, upload_token, status, failure_kind, attempts, next_attempt_at, created_at, updated_at)
       VALUES ('c@restaurant.ch', 'de', 'tok-c', 'failed', 'post_data', 1, 4000, 4000, 5000)""",
  )

  private fun createV1File() {
    createV1Table()
    exec(*V1_INDEXES.toTypedArray(), "PRAGMA user_version = 1")
  }

  /** A v2 file: the v1 rows with v2 columns, pixel tokens, v2 indexes and user_version 2. */
  private fun createV2File() {
    createV1File()
    exec(
      "ALTER TABLE recipient ADD COLUMN pixel_token TEXT",
      "ALTER TABLE recipient ADD COLUMN opened_at INTEGER",
      "UPDATE recipient SET pixel_token = lower(hex(randomblob(16)))",
      "UPDATE recipient SET opened_at = 3500 WHERE address = 'b@restaurant.ch'",
      "CREATE UNIQUE INDEX IF NOT EXISTS recipient_pixel_token ON recipient(pixel_token)",
      "PRAGMA user_version = 2",
    )
  }

  /** The recipient column names, in order, of a file created fresh by the current code. */
  private fun freshColumns(): List<String> {
    val freshPath = dir.resolve("fresh.db").path
    Database.open(freshPath).close()
    return DriverManager.getConnection("jdbc:sqlite:$freshPath").use { c ->
      c.createStatement().use { s ->
        s.executeQuery("PRAGMA table_info(recipient)").use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } }
      }
    }
  }

  /** The v3 columns of every row, by address. */
  private fun v3Values(): Map<String, List<Any?>> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT address, ${V3_COLUMNS.joinToString()} FROM recipient").use { rs ->
        buildMap { while (rs.next()) put(rs.getString("address"), V3_COLUMNS.map { rs.getObject(it) }) }
      }
    }
  }

  /** Every v1 column of every row, by address. */
  private fun v1Rows(): Map<String, List<Any?>> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT ${V1_COLUMNS.joinToString()} FROM recipient").use { rs ->
        buildMap { while (rs.next()) put(rs.getString("address"), V1_COLUMNS.map { rs.getObject(it) }) }
      }
    }
  }

  private fun pixelTokens(): Map<String, String?> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT address, pixel_token FROM recipient").use { rs ->
        buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) }
      }
    }
  }

  private fun columnNames(table: String): List<String> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery("PRAGMA table_info($table)").use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } }
    }
  }

  private fun indexNames(): Set<String> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_autoindex_%'")
        .use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
    }
  }

  private fun userVersion(): Long = jdbc().use { c ->
    c.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } }
  }

  private fun openAndClose() = Database.open(path).close()

  private fun assertV3(rowsBefore: Map<String, List<Any?>>) {
    assertEquals(3L, userVersion())
    assertEquals(V3_INDEXES, indexNames())
    assertEquals(freshColumns(), columnNames("recipient"), "column order equals a fresh file's")
    assertEquals(listOf("pixel_token", "opened_at") + V3_COLUMNS, columnNames("recipient").takeLast(7))
    assertTrue(columnNames("search_job").isNotEmpty())
    assertTrue(columnNames("candidate").isNotEmpty())
    assertTrue(columnNames("submission").isNotEmpty())
    assertEquals(rowsBefore, v1Rows())
    v3Values().values.forEach { values -> assertTrue(values.all { it == null }, values.toString()) }
    val tokens = pixelTokens()
    tokens.values.forEach { assertTrue(Regex("^[0-9a-f]{32}$").matches(assertNotNull(it)), it) }
    assertEquals(tokens.size, tokens.values.toSet().size)
  }

  @Test
  fun v1FileIsMigratedWithoutChangingRows() {
    createV1File()
    val before = v1Rows()
    assertEquals(3, before.size)

    openAndClose()
    assertV3(before)
  }

  @Test
  fun v2FileIsMigratedWithoutChangingRows() {
    createV2File()
    val before = v1Rows()
    val tokens = pixelTokens()

    openAndClose()
    assertV3(before)
    assertEquals(tokens, pixelTokens(), "v2 pixel tokens are kept")
    jdbc().use { c ->
      c.createStatement().use { s ->
        s.executeQuery("SELECT opened_at FROM recipient WHERE address = 'b@restaurant.ch'").use { rs -> assertEquals(3500L, rs.getLong(1)) }
      }
    }
  }

  @Test
  fun reopeningAMigratedFileChangesNothing() {
    createV1File()
    val before = v1Rows()
    openAndClose()
    val tokens = pixelTokens()
    val columns = columnNames("recipient")

    openAndClose()
    assertV3(before)
    assertEquals(tokens, pixelTokens())
    assertEquals(columns, columnNames("recipient"))
  }

  @Test
  fun partialMigrationIsCompletedOnTheNextOpen() {
    createV1File()
    val before = v1Rows()
    // Crash after the first ALTER: one new column, no tokens, user_version still 1.
    exec("ALTER TABLE recipient ADD COLUMN pixel_token TEXT")

    openAndClose()
    assertV3(before)
  }

  @Test
  fun partialV3MigrationIsCompletedOnTheNextOpen() {
    createV2File()
    val before = v1Rows()
    val tokens = pixelTokens()
    // Crash after the second v3 ALTER: two of the five v3 columns, user_version still 2.
    exec("ALTER TABLE recipient ADD COLUMN osm_ref TEXT", "ALTER TABLE recipient ADD COLUMN business_name TEXT")

    openAndClose()
    assertV3(before)
    assertEquals(tokens, pixelTokens())
  }

  @Test
  fun v1EraFileLeftAtUserVersionZeroIsMigrated() {
    // A v1 run that crashed after CREATE TABLE: v1 table and rows, no indexes, user_version 0.
    createV1Table()
    val before = v1Rows()
    assertEquals(0L, userVersion())

    openAndClose()
    assertV3(before)
  }

  @Test
  fun migratedRowsWorkWithTheRepository() = runBlocking<Unit> {
    createV1File()
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock, 100)
      val sent = assertNotNull(repo.findByAddress("b@restaurant.ch"))
      assertNull(sent.opened_at)
      assertTrue(repo.markOpened(assertNotNull(sent.pixel_token)))
      assertEquals(clock.millis(), assertNotNull(repo.findByAddress("b@restaurant.ch")).opened_at)
      assertEquals(SubmitResult.AlreadyContacted, repo.submit("a@restaurant.ch", "de"))
      assertEquals(SubmitResult.Queued, repo.submit("d@restaurant.ch", "de", business = Business("node/1", "Hiltl", "Zürich", null)))
      val queued = assertNotNull(repo.findByAddress("d@restaurant.ch"))
      assertEquals(listOf("node/1", "Hiltl", "Zürich", null, null), listOf(queued.osm_ref, queued.business_name, queued.business_city, queued.business_website, queued.delisted_at))
    } finally {
      db.close()
    }
  }

  private companion object {
    /** The literal v1 DDL of `Recipient.sq`. */
    const val V1_TABLE = """CREATE TABLE IF NOT EXISTS recipient (
  id INTEGER PRIMARY KEY,
  address TEXT NOT NULL UNIQUE,
  language TEXT NOT NULL CHECK (language IN ('de','en')),
  upload_token TEXT NOT NULL UNIQUE,
  status TEXT NOT NULL CHECK (status IN ('queued','sending','sent','failed')),
  failure_kind TEXT CHECK (failure_kind IN ('pre_data_permanent','retry_exhausted','post_data','interrupted','internal')),
  attempts INTEGER NOT NULL DEFAULT 0,
  next_attempt_at INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  sent_at INTEGER
)"""

    val V1_INDEXES = listOf(
      "CREATE INDEX IF NOT EXISTS recipient_status_next_attempt ON recipient(status, next_attempt_at)",
      "CREATE INDEX IF NOT EXISTS recipient_created_at ON recipient(created_at)",
      "CREATE INDEX IF NOT EXISTS recipient_updated_at ON recipient(updated_at)",
    )

    val V1_COLUMNS = listOf(
      "id", "address", "language", "upload_token", "status", "failure_kind",
      "attempts", "next_attempt_at", "created_at", "updated_at", "sent_at",
    )

    val V3_COLUMNS = listOf("osm_ref", "business_name", "business_city", "business_website", "delisted_at")

    val V3_INDEXES = setOf(
      "recipient_status_next_attempt",
      "recipient_created_at",
      "recipient_updated_at",
      "recipient_pixel_token",
      "recipient_status_sent_at",
      "search_job_status",
      "candidate_job",
      "submission_status",
    )
  }
}
