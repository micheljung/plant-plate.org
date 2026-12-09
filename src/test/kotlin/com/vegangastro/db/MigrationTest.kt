package com.vegangastro.db

import com.vegangastro.outreach.RecipientRepository
import com.vegangastro.outreach.SubmitResult
import com.vegangastro.support.MutableClock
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

/** Schema v1 -> v2: the recipient table gains pixel_token and opened_at; discovery tables are added. */
class MigrationTest {
  private val dir = Files.createTempDirectory("vegan-gastro-migration").toFile()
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

  private fun assertV2(rowsBefore: Map<String, List<Any?>>) {
    assertEquals(2L, userVersion())
    assertEquals(V2_INDEXES, indexNames())
    assertEquals(listOf("pixel_token", "opened_at"), columnNames("recipient").takeLast(2))
    assertTrue(columnNames("search_job").isNotEmpty())
    assertTrue(columnNames("candidate").isNotEmpty())
    assertEquals(rowsBefore, v1Rows())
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
    assertV2(before)
  }

  @Test
  fun reopeningAMigratedFileChangesNothing() {
    createV1File()
    val before = v1Rows()
    openAndClose()
    val tokens = pixelTokens()

    openAndClose()
    assertV2(before)
    assertEquals(tokens, pixelTokens())
  }

  @Test
  fun partialMigrationIsCompletedOnTheNextOpen() {
    createV1File()
    val before = v1Rows()
    // Crash after the first ALTER: one new column, no tokens, user_version still 1.
    exec("ALTER TABLE recipient ADD COLUMN pixel_token TEXT")

    openAndClose()
    assertV2(before)
  }

  @Test
  fun v1EraFileLeftAtUserVersionZeroIsMigrated() {
    // A v1 run that crashed after CREATE TABLE: v1 table and rows, no indexes, user_version 0.
    createV1Table()
    val before = v1Rows()
    assertEquals(0L, userVersion())

    openAndClose()
    assertV2(before)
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
      assertEquals(SubmitResult.Queued, repo.submit("d@restaurant.ch", "de"))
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

    val V2_INDEXES = setOf(
      "recipient_status_next_attempt",
      "recipient_created_at",
      "recipient_updated_at",
      "recipient_pixel_token",
      "search_job_status",
      "candidate_job",
    )
  }
}
