package com.plantplate.db

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.testRequests
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.plantplate.outreach.Business
import com.plantplate.outreach.LandingCounts
import com.plantplate.outreach.Listing
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.SubmissionRepository
import com.plantplate.outreach.QueueResult
import com.plantplate.outreach.Uploadable
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Schema v1/v2/v3/v4 -> v5: the recipient table gains pixel_token and opened_at (v2), then osm_ref,
 * business_name, business_city, business_website and delisted_at (v3), always in CREATE order; the
 * discovery tables (v2) and the submission table (v3) are added; v4 adds `request` and `outbox` and
 * backfills one `legacy` request and one `restaurant` mail per recipient with its send state (B1, B2),
 * then freezes queued and sending recipients as failed/internal (B3). v5 adds `osm_listing`, `osm_delisted`,
 * `import_job` and the `recipient_osm_ref` index and runs no backfill. v6 adds `request.basket_hash`. v7 adds
 * `recipient.opted_out_at`, `recipient.old_promise_at`, `submission.photo`, `submission.revision` and the
 * `mail_stopped` view (recreated on every start) and, below v7, backfills `old_promise_at` on every recipient
 * whose restaurant mail may have been delivered (B7).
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

  /** The [table] column names, in order, of a file created fresh by the current code. */
  private fun freshColumns(table: String = "recipient"): List<String> = fresh { c ->
    c.createStatement().use { s ->
      s.executeQuery("PRAGMA table_info($table)").use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } }
    }
  }

  /** The `mail_stopped` view SQL of a file created fresh by the current code. */
  private fun freshViewSql(): String? = fresh { c -> viewSql(c) }

  private fun <T> fresh(block: (Connection) -> T): T {
    val freshPath = dir.resolve("fresh.db").path
    Database.open(freshPath).close()
    return DriverManager.getConnection("jdbc:sqlite:$freshPath").use(block)
  }

  private fun viewSql(c: Connection = jdbc()): String? = c.use {
    it.createStatement().use { s ->
      s.executeQuery("SELECT sql FROM sqlite_master WHERE type = 'view' AND name = 'mail_stopped'")
        .use { rs -> if (rs.next()) rs.getString(1) else null }
    }
  }

  /** Addresses whose recipient carries `old_promise_at` (migration B7). */
  private fun oldPromise(): Set<String> =
    query("SELECT address FROM recipient WHERE old_promise_at IS NOT NULL").map { it[0] as String }.toSet()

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

  private fun query(sql: String): List<List<Any?>> = jdbc().use { c ->
    c.createStatement().use { s ->
      s.executeQuery(sql).use { rs ->
        val n = rs.metaData.columnCount
        buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
      }
    }
  }

  /**
   * The v4 state after a migration of [rowsBefore] (every v1 column by address): each recipient has
   * exactly one `legacy` request and one `restaurant` mail carrying its former send state, and no
   * recipient is left queued or sending (B3 freezes those as failed/internal; their mail keeps the state).
   */
  private fun assertV4(rowsBefore: Map<String, List<Any?>>, v3Columns: Boolean = false) {
    assertEquals(7L, userVersion())
    assertEquals(V5_INDEXES, indexNames())
    assertEquals(freshColumns(), columnNames("recipient"), "column order equals a fresh file's")
    assertEquals(freshColumns("submission"), columnNames("submission"), "column order equals a fresh file's")
    assertEquals(listOf("pixel_token", "opened_at") + V3_COLUMNS + V7_COLUMNS, columnNames("recipient").takeLast(9))
    assertEquals(freshViewSql(), viewSql(), "the stop view equals a fresh file's")
    assertTrue(viewSql() != null)
    // B7: every recipient whose mail may have been delivered (sent, sending, failed post_data/interrupted).
    assertEquals(
      rowsBefore.filterValues { it[4] in setOf("sent", "sending") || (it[4] == "failed" && it[5] in setOf("post_data", "interrupted")) }.keys,
      oldPromise(),
    )
    for (table in listOf("search_job", "candidate", "submission", "request", "outbox", "osm_listing", "osm_delisted", "import_job")) assertTrue(columnNames(table).isNotEmpty(), table)
    val frozen = rowsBefore.mapValues { (_, row) ->
      if (row[4] in setOf("queued", "sending")) row.toMutableList().also { it[4] = "failed"; it[5] = "internal" } else row
    }
    assertEquals(frozen, v1Rows())
    if (!v3Columns) v3Values().values.forEach { values -> assertTrue(values.all { it == null }, values.toString()) }
    val tokens = pixelTokens()
    tokens.values.forEach { assertTrue(Regex("^[0-9a-f]{32}$").matches(assertNotNull(it)), it) }
    assertEquals(tokens.size, tokens.values.toSet().size)

    val requests = query(
      "SELECT r.address, q.origin, q.language, q.osm_ref, q.business_name, q.confirmed_at, q.created_at, r.language, r.osm_ref, r.business_name, r.created_at " +
        "FROM request q JOIN recipient r ON r.id = q.recipient_id",
    )
    assertEquals(rowsBefore.keys, requests.map { it[0] }.toSet())
    assertEquals(rowsBefore.size, requests.size, "one request per recipient")
    for (q in requests) {
      assertEquals("legacy", q[1])
      assertEquals(listOf(q[7], q[8], q[9], q[10], q[10]), listOf(q[2], q[3], q[4], q[5], q[6]), q[0].toString())
    }
    val mails = query(
      "SELECT r.address, o.kind, o.status, o.failure_kind, o.attempts, o.next_attempt_at, o.sent_at, o.updated_at, o.request_id = q.id " +
        "FROM outbox o JOIN recipient r ON r.id = o.recipient_id JOIN request q ON q.recipient_id = r.id",
    ).associateBy { it[0] }
    assertEquals(rowsBefore.size, query("SELECT id FROM outbox").size, "one mail per recipient")
    for ((address, before) in rowsBefore) {
      val mail = assertNotNull(mails[address], address)
      // status, failure_kind, attempts, next_attempt_at, sent_at, updated_at as the recipient had them.
      assertEquals(listOf("restaurant", before[4], before[5], before[6], before[7], before[10], before[9], 1), mail.drop(1), address)
    }
    assertEquals(emptyList(), query("SELECT id FROM recipient WHERE status IN ('queued','sending')"))
  }

  @Test
  fun v1FileIsMigratedWithoutChangingRows() {
    createV1File()
    val before = v1Rows()
    assertEquals(3, before.size)

    openAndClose()
    assertV4(before)
  }

  @Test
  fun v2FileIsMigratedWithoutChangingRows() {
    createV2File()
    val before = v1Rows()
    val tokens = pixelTokens()

    openAndClose()
    assertV4(before)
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
    assertV4(before)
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
    assertV4(before)
  }

  @Test
  fun partialV3MigrationIsCompletedOnTheNextOpen() {
    createV2File()
    val before = v1Rows()
    val tokens = pixelTokens()
    // Crash after the second v3 ALTER: two of the five v3 columns, user_version still 2.
    exec("ALTER TABLE recipient ADD COLUMN osm_ref TEXT", "ALTER TABLE recipient ADD COLUMN business_name TEXT")

    openAndClose()
    assertV4(before)
    assertEquals(tokens, pixelTokens())
  }

  @Test
  fun v1EraFileLeftAtUserVersionZeroIsMigrated() {
    // A v1 run that crashed after CREATE TABLE: v1 table and rows, no indexes, user_version 0.
    createV1Table()
    val before = v1Rows()
    assertEquals(0L, userVersion())

    openAndClose()
    assertV4(before)
  }

  @Test
  fun migratedRowsWorkWithTheRepository() = runBlocking<Unit> {
    createV1File()
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock)
      val sent = assertNotNull(repo.findByAddress("b@restaurant.ch"))
      assertNull(sent.opened_at)
      assertTrue(repo.markOpened(assertNotNull(sent.pixel_token)))
      assertEquals(clock.millis(), assertNotNull(repo.findByAddress("b@restaurant.ch")).opened_at)
      val seed = Seed(repo, OutboxRepository(db, clock, Duration.ofSeconds(60), 10), testRequests(db, clock))
      assertEquals(QueueResult.AlreadyContacted, seed.enqueue("a@restaurant.ch", "de"))
      assertEquals(QueueResult.Queued, seed.enqueue("d@restaurant.ch", "de", business = Business("node/1", "Hiltl", "Zürich", null)))
      val queued = assertNotNull(repo.findByAddress("d@restaurant.ch"))
      assertEquals(listOf("node/1", "Hiltl", "Zürich", null, null), listOf(queued.osm_ref, queued.business_name, queued.business_city, queued.business_website, queued.delisted_at))
      assertEquals("queued", seed.mail("d@restaurant.ch").status)
      // The migrated queued row is still due, as its outbox row.
      assertEquals("queued", seed.mail("a@restaurant.ch").status)
    } finally {
      db.close()
    }
  }

  /**
   * A v3 file (frozen v3 DDL): recipients queued, sending, sent (one 31 days ago, unanswered; one with
   * an approved submission; one nameless), failed post_data (one with a pending submission).
   */
  private fun createV3File() {
    val now = clock.millis()
    val old = now - Duration.ofDays(31).toMillis()
    fun row(address: String, status: String, name: String?, sentAt: Long? = null, failure: String? = null) =
      "INSERT INTO recipient (address, language, upload_token, status, failure_kind, attempts, next_attempt_at, created_at, " +
        "updated_at, sent_at, pixel_token, osm_ref, business_name, business_city, business_website) VALUES " +
        "('$address', 'de', 'tok-$address', '$status', ${failure?.let { "'$it'" } ?: "NULL"}, " +
        "${if (status == "queued") 0 else 1}, $old, $old, ${sentAt ?: old}, ${sentAt ?: "NULL"}, " +
        "lower(hex(randomblob(16))), ${name?.let { "'node/${address.length}'" } ?: "NULL"}, ${name?.let { "'$it'" } ?: "NULL"}, " +
        "${name?.let { "'Bern'" } ?: "NULL"}, ${name?.let { "'https://${address.substringAfter('@')}/'" } ?: "NULL"})"
    exec(
      V3_RECIPIENT_TABLE, V3_SUBMISSION_TABLE, V3_SEARCH_JOB_TABLE, V3_CANDIDATE_TABLE, *V3_INDEX_DDL.toTypedArray(),
      row("q@v3.ch", "queued", "Queued"),
      row("i@v3.ch", "sending", "Sending"),
      row("s@v3.ch", "sent", "Silent", sentAt = old),
      row("l@v3.ch", "sent", "Listed", sentAt = old),
      row("n@v3.ch", "sent", null, sentAt = old),
      row("f@v3.ch", "failed", "Failed", failure = "post_data"),
      row("p@v3.ch", "failed", "Pending", failure = "post_data"),
      "INSERT INTO submission (recipient_id, menu_url, note, status, created_at, decided_at) " +
        "SELECT id, 'https://l.ch/menu', NULL, 'approved', $old, $old FROM recipient WHERE address = 'l@v3.ch'",
      "INSERT INTO submission (recipient_id, menu_url, note, status, created_at) " +
        "SELECT id, NULL, 'a note', 'pending', $old FROM recipient WHERE address = 'p@v3.ch'",
      "PRAGMA user_version = 3",
    )
  }

  /** The v3 file's lists and counts, as v3 code computed them from the recipient send columns. */
  private fun assertV3ValuesKept() = runBlocking<Unit> {
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock)
      val submissions = SubmissionRepository(db, clock)
      assertEquals(LandingCounts(sent = 3, catalogue = 1, noReaction = 1, replied = 1), repo.landingCounts())
      assertEquals(listOf(Listing("Listed", "Bern", "https://v3.ch/", "https://l.ch/menu")), repo.catalogue(0))
      // A pre-v4 visitor confirm (a legacy request with a business) counts 1.
      assertEquals(listOf(Listing("Silent", "Bern", "https://v3.ch/", requests = 1)), repo.noReaction(0))
      assertEquals(3L, repo.countSent())
      val pending = submissions.listPending(10).single()
      assertEquals(listOf<Any?>("Pending", "a note", null), listOf(pending.name, pending.note, pending.sentAt))
      assertEquals(
        listOf("Failed" to "failed", "Listed" to "sent", "Pending" to "failed", "Queued" to "queued", "Sending" to "sending", "Silent" to "sent"),
        repo.listable(null).map { it.name to it.status },
      )
      // Sent and post_data rows without a submission still open the upload form.
      assertEquals("Silent", assertNotNull<Uploadable>(submissions.findUploadable("tok-s@v3.ch")).name)
      assertEquals("Failed", assertNotNull<Uploadable>(submissions.findUploadable("tok-f@v3.ch")).name)
      assertNull(submissions.findUploadable("tok-q@v3.ch"))
      assertNull(submissions.findUploadable("tok-l@v3.ch"))
      // A pending answer may be replaced.
      assertEquals("pending", assertNotNull<Uploadable>(submissions.findUploadable("tok-p@v3.ch")).status)
    } finally {
      db.close()
    }
  }

  @Test
  fun v3FileIsBackfilledOneToOne() {
    createV3File()
    val before = v1Rows()
    assertEquals(7, before.size)

    openAndClose()
    assertV4(before, v3Columns = true)
    assertV3ValuesKept()
  }

  /**
   * A crash after each backfill statement (user_version still 3): the next open completes the
   * migration without a duplicate request or mail.
   */
  @Test
  fun aV3MigrationInterruptedAfterEachBackfillStatementIsCompletedOnce() {
    val steps: List<(PlantPlateDb) -> Unit> = listOf(
      { it.requestQueries.adoptOrphanRecipients() },
      { it.outboxQueries.backfillLegacy() },
      { it.recipientQueries.freezeBackfilled() },
    )
    for (done in 1..steps.size) {
      dir.listFiles()?.forEach { it.deleteRecursively() }
      createV3File()
      val before = v1Rows()
      val driver = JdbcSqliteDriver("jdbc:sqlite:$path")
      try {
        PlantPlateDb.Schema.create(driver)
        steps.take(done).forEach { it(PlantPlateDb(driver)) }
      } finally {
        driver.close()
      }
      assertEquals(3L, userVersion())

      openAndClose()
      assertV4(before, v3Columns = true)
      openAndClose()
      assertV4(before, v3Columns = true)
      assertV3ValuesKept()
    }
  }

  /** A v4 file (the fresh schema minus the v5 additions) with live queued rows: v5 changes none of them. */
  @Test
  fun v4FileGainsTheV5TablesAndKeepsLiveOutboxRows() = runBlocking<Unit> {
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock)
      val seed = Seed(repo, OutboxRepository(db, clock, Duration.ofSeconds(60), 10), testRequests(db, clock))
      assertEquals(QueueResult.Queued, seed.enqueue("a@restaurant.ch", "de", business = Business("node/1", "Hiltl", "Zürich", null)))
      assertEquals("queued", seed.mail("a@restaurant.ch").status)
    } finally {
      db.close()
    }
    exec(
      "DROP TABLE osm_listing", "DROP TABLE osm_delisted", "DROP TABLE import_job",
      "DROP INDEX recipient_osm_ref", "PRAGMA user_version = 4",
    )
    val outbox = query("SELECT * FROM outbox")
    val requests = query("SELECT * FROM request")
    val recipients = query("SELECT * FROM recipient")
    assertTrue(outbox.size >= 2, "confirm and restaurant mail")
    assertEquals(4L, userVersion())

    openAndClose()
    assertEquals(7L, userVersion())
    assertEquals(outbox, query("SELECT * FROM outbox"), "live outbox rows are untouched")
    assertEquals(requests, query("SELECT * FROM request"))
    assertEquals(recipients, query("SELECT * FROM recipient"), "no backfill freezes a queued row")
    assertEquals(V5_INDEXES, indexNames())
    for (table in listOf("osm_listing", "osm_delisted", "import_job")) assertTrue(columnNames(table).isNotEmpty(), table)
    openAndClose()
    assertEquals(outbox, query("SELECT * FROM outbox"))
  }

  /** A v5 file (no `request.basket_hash`) with live rows gains the column and its index; nothing is backfilled. */
  @Test
  fun v5FileGainsTheBasketColumnWithoutABackfill() = runBlocking<Unit> {
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock)
      val seed = Seed(repo, OutboxRepository(db, clock, Duration.ofSeconds(60), 10), testRequests(db, clock))
      assertEquals(QueueResult.Queued, seed.enqueue("a@restaurant.ch", "de", business = Business("node/1", "Hiltl", "Zürich", null)))
    } finally {
      db.close()
    }
    val fresh = columnNames("request")
    exec("DROP INDEX request_basket_hash", "ALTER TABLE request DROP COLUMN basket_hash", "PRAGMA user_version = 5")
    val outbox = query("SELECT * FROM outbox")
    val requests = query("SELECT * FROM request")
    val recipients = query("SELECT * FROM recipient")

    openAndClose()
    assertEquals(7L, userVersion())
    assertEquals(fresh, columnNames("request"), "column order equals a fresh file's")
    assertEquals("basket_hash", fresh.last())
    assertEquals(V5_INDEXES, indexNames())
    assertEquals(requests.map { it + null }, query("SELECT * FROM request"))
    assertEquals(outbox, query("SELECT * FROM outbox"), "the v4 backfill does not run again")
    assertEquals(recipients, query("SELECT * FROM recipient"))
    openAndClose()
    assertEquals(outbox, query("SELECT * FROM outbox"))
  }

  /** A fresh file opens again without a migration. */
  @Test
  fun v7FileStaysAtUserVersion7() {
    openAndClose()
    assertEquals(7L, userVersion())
    val tables = query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
    val indexes = indexNames()
    openAndClose()
    assertEquals(7L, userVersion())
    assertEquals(tables, query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name"))
    assertEquals(indexes, indexNames())
  }

  /** A v7 file whose stop view is stale (an older definition) gets the current one on the next start. */
  @Test
  fun aStaleStopViewIsReplacedOnStart() {
    openAndClose()
    val current = assertNotNull(viewSql())
    exec("DROP VIEW mail_stopped", "CREATE VIEW mail_stopped AS SELECT recipient_id, 'approved' AS reason FROM submission")
    assertTrue(viewSql() != current)
    openAndClose()
    assertEquals(current, viewSql())
    assertEquals(7L, userVersion())
  }

  /**
   * A v6 file: a restaurant mailed under the old text that answered (pending) and got a further
   * confirmed request without a mail (the old rule blocked it), a restaurant mailed but silent, and one
   * whose only mail is still queued. v7 marks the first two (B7); the startup reconcile then queues no
   * mail for the answered one, and opening twice gives the same file.
   */
  @Test
  fun v6FileGetsTheOldPromiseAndQueuesNothingForAnAnsweredRestaurant() = runBlocking<Unit> {
    val db = Database.open(path)
    try {
      val repo = RecipientRepository(db, clock)
      val seed = Seed(repo, OutboxRepository(db, clock, Duration.ofSeconds(60), 10), testRequests(db, clock))
      val answered = seed.sent("a@restaurant.ch", business = Business("node/1", "Answered", "Bern", null))
      seed.sent("b@restaurant.ch", business = Business("node/2", "Silent", "Bern", null))
      seed.queued("c@restaurant.ch", business = Business("node/3", "Queued", "Bern", null))
      assertTrue(SubmissionRepository(db, clock).submit(answered.upload_token, null, "a note", photo = PROOF_PHOTO))
      // The old rule: a further confirm of the answered restaurant got no restaurant mail.
      db.driver.execute(
        null,
        "INSERT INTO request (origin, recipient_id, restaurant_address, language, confirmed_at, created_at) " +
          "VALUES ('visitor', ${answered.id}, 'a@restaurant.ch', 'de', ${clock.millis()}, ${clock.millis()})",
        0,
      )
    } finally {
      db.close()
    }
    exec(
      "DROP VIEW mail_stopped",
      "ALTER TABLE recipient DROP COLUMN old_promise_at", "ALTER TABLE recipient DROP COLUMN opted_out_at",
      "ALTER TABLE submission DROP COLUMN revision", "ALTER TABLE submission DROP COLUMN photo",
      "PRAGMA user_version = 6",
    )
    val outbox = query("SELECT * FROM outbox")

    openAndClose()
    assertEquals(7L, userVersion())
    assertEquals(setOf("a@restaurant.ch", "b@restaurant.ch"), oldPromise())
    assertEquals(freshColumns(), columnNames("recipient"))
    assertEquals(freshColumns("submission"), columnNames("submission"))
    assertEquals(freshViewSql(), viewSql())
    val recipients = query("SELECT * FROM recipient")
    val submissions = query("SELECT * FROM submission")
    openAndClose()
    assertEquals(recipients, query("SELECT * FROM recipient"), "a second open changes nothing")
    assertEquals(submissions, query("SELECT * FROM submission"))
    assertEquals(outbox, query("SELECT * FROM outbox"))

    val reopened = Database.open(path)
    try {
      assertEquals(0L, testRequests(reopened, clock).reconcileConfirmed(startup = true), "no mail for the answered restaurant")
    } finally {
      reopened.close()
    }
    assertEquals(outbox, query("SELECT * FROM outbox"))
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

    val V7_COLUMNS = listOf("opted_out_at", "old_promise_at")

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

    val V4_INDEXES = V3_INDEXES + setOf(
      "request_visitor_hash_confirmed",
      "request_recipient_confirmed",
      "request_confirmed_expires",
      "request_restaurant_address",
      "request_unlinked",
      "request_rate_hash",
      "request_created_at",
      "outbox_request_kind",
      "outbox_status_kind_next_attempt",
      "outbox_recipient_kind_last_attempt",
      "outbox_status_updated_at",
    )

    val V5_INDEXES = V4_INDEXES + setOf("recipient_osm_ref", "osm_listing_country", "import_job_status", "request_basket_hash")

    /** The literal v3 DDL of `Recipient.sq`. */
    const val V3_RECIPIENT_TABLE = """CREATE TABLE IF NOT EXISTS recipient (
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
  sent_at INTEGER,
  pixel_token TEXT,
  opened_at INTEGER,
  osm_ref TEXT,
  business_name TEXT,
  business_city TEXT,
  business_website TEXT,
  delisted_at INTEGER
)"""

    /** The literal v3 DDL of `Submission.sq`. */
    const val V3_SUBMISSION_TABLE = """CREATE TABLE IF NOT EXISTS submission (
  id INTEGER PRIMARY KEY,
  recipient_id INTEGER NOT NULL UNIQUE REFERENCES recipient(id),
  menu_url TEXT,
  note TEXT,
  status TEXT NOT NULL CHECK (status IN ('pending','approved','rejected')),
  created_at INTEGER NOT NULL,
  decided_at INTEGER
)"""

    /** The literal v3 DDL of `SearchJob.sq`. */
    const val V3_SEARCH_JOB_TABLE = """CREATE TABLE IF NOT EXISTS search_job (
  id INTEGER PRIMARY KEY,
  country TEXT NOT NULL CHECK (country IN ('CH','DE')),
  city TEXT NOT NULL,
  region TEXT,
  status TEXT NOT NULL CHECK (status IN ('queued','running','done','failed')),
  message TEXT,
  places_found INTEGER NOT NULL DEFAULT 0,
  scraped INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
)"""

    /** The literal v3 DDL of `Candidate.sq`. */
    const val V3_CANDIDATE_TABLE = """CREATE TABLE IF NOT EXISTS candidate (
  id INTEGER PRIMARY KEY,
  job_id INTEGER NOT NULL REFERENCES search_job(id),
  osm_id TEXT NOT NULL UNIQUE,
  name TEXT,
  website TEXT,
  address TEXT,
  language TEXT NOT NULL CHECK (language IN ('de','en')),
  looks_safe INTEGER NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('pending','approved','duplicate','ignored')),
  scraped_at INTEGER,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
)"""

    val V3_INDEX_DDL = listOf(
      "CREATE INDEX IF NOT EXISTS recipient_status_next_attempt ON recipient(status, next_attempt_at)",
      "CREATE INDEX IF NOT EXISTS recipient_created_at ON recipient(created_at)",
      "CREATE INDEX IF NOT EXISTS recipient_updated_at ON recipient(updated_at)",
      "CREATE UNIQUE INDEX IF NOT EXISTS recipient_pixel_token ON recipient(pixel_token)",
      "CREATE INDEX IF NOT EXISTS recipient_status_sent_at ON recipient(status, sent_at)",
      "CREATE INDEX IF NOT EXISTS search_job_status ON search_job(status, id)",
      "CREATE INDEX IF NOT EXISTS candidate_job ON candidate(job_id, id)",
      "CREATE INDEX IF NOT EXISTS submission_status ON submission(status, created_at)",
    )
  }
}
