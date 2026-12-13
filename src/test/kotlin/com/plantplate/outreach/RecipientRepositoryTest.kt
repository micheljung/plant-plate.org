package com.plantplate.outreach

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.plantplate.db.Database
import com.plantplate.db.DatabaseClosedException
import com.plantplate.support.MutableClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.Properties
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecipientRepositoryTest {
  private val dir = Files.createTempDirectory("plant-plate-repo").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val toClose = mutableListOf<Database>()

  @AfterTest
  fun tearDown() {
    toClose.forEach { it.close() }
    dir.deleteRecursively()
  }

  private fun openDb(): Database = Database.open(path).also { toClose += it }

  private fun repo(db: Database = openDb(), queueCap: Int = 100) = RecipientRepository(db, clock, queueCap)

  private fun jdbc(): Connection = DriverManager.getConnection("jdbc:sqlite:$path")

  private suspend fun RecipientRepository.idOf(address: String): Long = assertNotNull(findByAddress(address)).id

  @Test
  fun submitQueuesDedupesAndEnforcesQueueCap() = runBlocking<Unit> {
    val repo = repo(queueCap = 2)
    assertEquals(SubmitResult.Queued, repo.submit("a@restaurant.ch", "de"))
    assertEquals(SubmitResult.AlreadyContacted, repo.submit("a@restaurant.ch", "en"))
    assertEquals(SubmitResult.Queued, repo.submit("b@restaurant.ch", "en"))
    assertEquals(SubmitResult.QueueCapReached, repo.submit("c@restaurant.ch", "de"))
    // A duplicate is still labelled as such once the cap is reached.
    assertEquals(SubmitResult.AlreadyContacted, repo.submit("a@restaurant.ch", "de"))
    assertEquals(2L, repo.countCreatedSince(RecipientRepository.utcDayStart(clock.millis())))

    val row = assertNotNull(repo.findByAddress("a@restaurant.ch"))
    assertEquals("de", row.language)
    assertEquals("queued", row.status)
    assertEquals(0L, row.attempts)
    assertNull(row.failure_kind)
    assertEquals(clock.millis(), row.next_attempt_at)
    assertEquals(22, row.upload_token.length)
    assertTrue(row.upload_token != assertNotNull(repo.findByAddress("b@restaurant.ch")).upload_token)

    // The cap counts rows created since UTC midnight.
    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    assertEquals(SubmitResult.Queued, repo.submit("c@restaurant.ch", "de"))
  }

  @Test
  fun pixelTokensAreDistinctLowercaseHex() = runBlocking<Unit> {
    val repo = repo()
    val tokens = (1..20).map { i ->
      repo.submit("r$i@restaurant.ch", "de")
      assertNotNull(assertNotNull(repo.findByAddress("r$i@restaurant.ch")).pixel_token)
    }
    tokens.forEach { assertTrue(Regex("^[0-9a-f]{32}$").matches(it), it) }
    assertEquals(tokens.size, tokens.toSet().size)
  }

  @Test
  fun markOpenedSetsOpenedAtOnceAndLeavesUpdatedAtAndSendCapAlone() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("info@restaurant.ch", "de")
    val id = repo.idOf("info@restaurant.ch")
    assertTrue(repo.claim(id))
    assertTrue(repo.markSent(id))
    val sent = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertNull(sent.opened_at)

    // The next UTC day: the open must not move the row into that day's send cap.
    clock.now = Instant.parse("2026-12-09T08:00:00Z")
    val dayStart = RecipientRepository.utcDayStart(clock.millis())
    assertEquals(0L, repo.countSendCapSince(dayStart))
    assertTrue(repo.markOpened(assertNotNull(sent.pixel_token)))
    val opened = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals(clock.millis(), opened.opened_at)
    assertEquals(sent.updated_at, opened.updated_at)
    assertEquals("sent", opened.status)
    assertEquals(0L, repo.countSendCapSince(dayStart))

    // A repeat or unknown token changes nothing.
    clock.advance(Duration.ofHours(1))
    assertFalse(repo.markOpened(assertNotNull(sent.pixel_token)))
    assertFalse(repo.markOpened("0".repeat(32)))
    assertEquals(opened, repo.findByAddress("info@restaurant.ch"))
  }

  @Test
  fun submitWithALowerCapStopsEarlyWhileTheDefaultCapStillQueues() = runBlocking<Unit> {
    val repo = repo(queueCap = 3)
    assertEquals(SubmitResult.Queued, repo.submit("a@restaurant.ch", "de", cap = 2))
    assertEquals(SubmitResult.Queued, repo.submit("b@restaurant.ch", "de", cap = 2))
    assertEquals(SubmitResult.QueueCapReached, repo.submit("c@restaurant.ch", "de", cap = 2))
    assertEquals(SubmitResult.AlreadyContacted, repo.submit("a@restaurant.ch", "de", cap = 2))
    assertEquals(SubmitResult.Queued, repo.submit("c@restaurant.ch", "de"))
    assertEquals(SubmitResult.QueueCapReached, repo.submit("d@restaurant.ch", "de"))
  }

  @Test
  fun twoInstances() = runBlocking<Unit> {
    val repos = listOf(repo(openDb()), repo(openDb()))
    val start = CountDownLatch(1)
    val results = (0 until 50).map { i ->
      async(Dispatchers.IO) {
        start.await()
        repos[i % 2].submit("info@restaurant.ch", "de")
      }
    }.also { start.countDown() }.awaitAll()

    assertEquals(1, results.count { it == SubmitResult.Queued })
    assertEquals(49, results.count { it == SubmitResult.AlreadyContacted })
    assertEquals(1L, openDb().queries.healthCheck().executeAsOne())
  }

  @Test
  fun twoInstancesQueueCap() = runBlocking<Unit> {
    val cap = 5
    val repos = listOf(repo(openDb(), cap), repo(openDb(), cap))
    val start = CountDownLatch(1)
    val results = (0 until 40).map { i ->
      async(Dispatchers.IO) {
        start.await()
        repos[i % 2].submit("r$i@restaurant.ch", "de")
      }
    }.also { start.countDown() }.awaitAll()

    assertEquals(cap, results.count { it == SubmitResult.Queued })
    assertEquals(40 - cap, results.count { it == SubmitResult.QueueCapReached })
    assertEquals(cap.toLong(), openDb().queries.healthCheck().executeAsOne())
  }

  @Test
  fun claimSucceedsOnceThenFails() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("info@restaurant.ch", "de")
    val id = repo.idOf("info@restaurant.ch")
    assertTrue(repo.claim(id))
    assertFalse(repo.claim(id))
    assertFalse(repo(openDb()).claim(id))
    assertEquals("sending", assertNotNull(repo.findByAddress("info@restaurant.ch")).status)
  }

  @Test
  fun markFailedFromQueued() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("info@restaurant.ch", "de")
    val id = repo.idOf("info@restaurant.ch")

    assertTrue(repo.markFailed(id, TerminalFailure.Internal))
    val row = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals("failed", row.status)
    assertEquals("internal", row.failure_kind)
    assertEquals(0L, row.attempts)
    assertFalse(repo.claim(id))
    assertFalse(repo.markFailed(id, TerminalFailure.PostData))
  }

  @Test
  fun markFailedFromSending() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("info@restaurant.ch", "de")
    val id = repo.idOf("info@restaurant.ch")
    assertTrue(repo.claim(id))

    assertTrue(repo.markFailed(id, TerminalFailure.PostData))
    val row = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals("failed", row.status)
    assertEquals("post_data", row.failure_kind)
    assertEquals(1L, row.attempts)
    assertFalse(repo.markSent(id))
  }

  @Test
  fun retryRevertAndSendLifecycle() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("info@restaurant.ch", "de")
    val id = repo.idOf("info@restaurant.ch")
    assertEquals(listOf(id), repo.selectDue(10).map { it.id })

    // A transport pause returns the row to the queue without consuming an attempt.
    assertTrue(repo.claim(id))
    assertTrue(repo.revertToQueued(id))
    assertFalse(repo.revertToQueued(id))
    assertEquals(0L, assertNotNull(repo.findByAddress("info@restaurant.ch")).attempts)

    // A retry consumes an attempt and the row is not due before nextAttemptAt.
    assertTrue(repo.claim(id))
    val nextAttemptAt = clock.millis() + Duration.ofMinutes(5).toMillis()
    assertTrue(repo.markRetry(id, nextAttemptAt))
    val retried = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals("queued", retried.status)
    assertEquals(1L, retried.attempts)
    assertEquals(nextAttemptAt, retried.next_attempt_at)
    assertTrue(repo.selectDue(10).isEmpty())
    clock.advance(Duration.ofMinutes(5))
    assertEquals(listOf(id), repo.selectDue(10).map { it.id })

    assertTrue(repo.claim(id))
    assertTrue(repo.markSent(id))
    assertFalse(repo.markSent(id))
    val sent = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals("sent", sent.status)
    assertEquals(clock.millis(), sent.sent_at)
    assertEquals(1L, repo.countSent())
    assertTrue(repo.selectDue(10).isEmpty())
  }

  @Test
  fun countSendCapSinceCountsOnlyAttemptsThatMayHaveReachedData() = runBlocking<Unit> {
    val repo = repo()
    val ids = (1..7).map { i ->
      repo.submit("r$i@restaurant.ch", "de")
      repo.idOf("r$i@restaurant.ch")
    }
    ids.forEach { assertTrue(repo.claim(it)) }
    // Counted: sent, sending, failed/post_data, failed/interrupted.
    assertTrue(repo.markSent(ids[0]))
    // ids[1] stays sending.
    assertTrue(repo.markFailed(ids[2], TerminalFailure.PostData))
    // Not counted: pre-DATA failures, internal failures, rows back in the queue.
    assertTrue(repo.markFailed(ids[3], TerminalFailure.PreDataPermanent))
    assertTrue(repo.markFailed(ids[4], TerminalFailure.RetryExhausted))
    assertTrue(repo.markFailed(ids[5], TerminalFailure.Internal))
    assertTrue(repo.revertToQueued(ids[6]))

    val dayStart = RecipientRepository.utcDayStart(clock.millis())
    assertEquals(3L, repo.countSendCapSince(dayStart))
    assertEquals(1L, repo.failInterrupted())
    assertEquals(3L, repo.countSendCapSince(dayStart))
    assertEquals("interrupted", assertNotNull(repo.findByAddress("r2@restaurant.ch")).failure_kind)
    // updated_at before `since` is not counted.
    assertEquals(0L, repo.countSendCapSince(clock.millis() + 1))
  }

  @Test
  fun failInterruptedFailsOnlySendingRows() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("a@restaurant.ch", "de")
    repo.submit("b@restaurant.ch", "de")
    assertTrue(repo.claim(repo.idOf("a@restaurant.ch")))

    assertEquals(1L, repo.failInterrupted())
    val a = assertNotNull(repo.findByAddress("a@restaurant.ch"))
    assertEquals("failed", a.status)
    assertEquals("interrupted", a.failure_kind)
    assertEquals("queued", assertNotNull(repo.findByAddress("b@restaurant.ch")).status)
    assertEquals(0L, repo.failInterrupted())
  }

  /** A repository on a driver with busy_timeout=0, so a held write lock fails fast with SQLITE_BUSY. */
  private fun noWaitRepo(): RecipientRepository {
    openDb() // creates the schema
    val driver = JdbcSqliteDriver(
      "jdbc:sqlite:$path",
      Properties().apply {
        put("journal_mode", "WAL")
        put("busy_timeout", "0")
      },
    )
    return RecipientRepository(Database(driver).also { toClose += it }, clock, 100)
  }

  @Test
  fun busyIsRetriedUntilTheLockIsReleased() = runBlocking<Unit> {
    val repo = noWaitRepo()
    val lock = jdbc()
    lock.createStatement().use { it.execute("BEGIN IMMEDIATE") }
    val retries = Collections.synchronizedList(mutableListOf<Int>())
    repo.onBusyRetry = { tries ->
      retries += tries
      if (tries == 2) lock.createStatement().use { it.execute("ROLLBACK") }
    }
    try {
      assertEquals(SubmitResult.Queued, repo.submit("info@restaurant.ch", "de"))
    } finally {
      lock.close()
    }
    assertEquals(listOf(1, 2), retries)
  }

  @Test
  fun busyRetryIsBounded() = runBlocking<Unit> {
    val repo = noWaitRepo()
    val retries = Collections.synchronizedList(mutableListOf<Int>())
    repo.onBusyRetry = { retries += it }
    jdbc().use { lock ->
      lock.createStatement().use { it.execute("BEGIN IMMEDIATE") }
      assertFailsWith<DatabaseBusyException> { repo.submit("info@restaurant.ch", "de") }
      assertFailsWith<DatabaseBusyException> { repo.claim(1) }
      lock.createStatement().use { it.execute("ROLLBACK") }
    }
    assertEquals(listOf(1, 2, 3, 4, 1, 2, 3, 4), retries)
    assertEquals(SubmitResult.Queued, repo.submit("info@restaurant.ch", "de"))
  }

  @Test
  fun reopenKeepsRows() = runBlocking<Unit> {
    val first = openDb()
    repo(first).submit("info@restaurant.ch", "en")
    first.close()

    val reopened = repo(openDb())
    val row = assertNotNull(reopened.findByAddress("info@restaurant.ch"))
    assertEquals("queued", row.status)
    assertEquals("en", row.language)
    assertEquals(SubmitResult.AlreadyContacted, reopened.submit("info@restaurant.ch", "de"))
    assertEquals(3L, userVersion())
  }

  @Test
  fun schemaRerunCreatesMissingIndexes() = runBlocking<Unit> {
    val first = openDb()
    repo(first).submit("info@restaurant.ch", "de")
    first.close()
    val expected = setOf(
      "recipient_status_next_attempt",
      "recipient_created_at",
      "recipient_updated_at",
      "recipient_pixel_token",
      "recipient_status_sent_at",
      "search_job_status",
      "candidate_job",
      "submission_status",
    )
    assertEquals(expected, indexNames())

    // Simulate a crash after CREATE TABLE: only the table exists and user_version was never set.
    jdbc().use { c ->
      c.createStatement().use { s ->
        expected.forEach { s.execute("DROP INDEX $it") }
        s.execute("PRAGMA user_version = 0")
      }
    }
    assertEquals(emptySet(), indexNames())

    val reopened = repo(openDb())
    assertEquals(expected, indexNames())
    assertEquals(3L, userVersion())
    assertNotNull(reopened.findByAddress("info@restaurant.ch"))
  }

  @Test
  fun callsAfterCloseThrowDatabaseClosedException() = runBlocking<Unit> {
    val db = openDb()
    val repo = repo(db)
    repo.submit("info@restaurant.ch", "de")
    assertTrue(repo.isHealthy())
    db.close()

    assertFailsWith<DatabaseClosedException> { repo.submit("other@restaurant.ch", "de") }
    assertFailsWith<DatabaseClosedException> { repo.countSent() }
    assertFailsWith<DatabaseClosedException> { repo.claim(1) }
    assertFailsWith<DatabaseClosedException> { repo.failInterrupted() }
    assertFalse(repo.isHealthy())
  }

  /** Queues [address] as a visitor confirm of business [name] and marks it sent now. */
  private suspend fun RecipientRepository.sent(address: String, name: String?, city: String? = "Zürich"): Long {
    val business = name?.let { Business("node/${address.length}", it, city, "https://$it.ch/".lowercase().replace(" ", "")) }
    assertEquals(SubmitResult.Queued, submit(address, "de", business = business))
    val id = idOf(address)
    assertTrue(claim(id))
    assertTrue(markSent(id))
    return id
  }

  private suspend fun RecipientRepository.tokenOf(address: String): String = assertNotNull(findByAddress(address)).upload_token

  @Test
  fun submitWithoutBusinessLeavesTheBusinessColumnsNull() = runBlocking<Unit> {
    val repo = repo()
    repo.submit("admin@restaurant.ch", "de")
    val row = assertNotNull(repo.findByAddress("admin@restaurant.ch"))
    assertEquals(listOf(null, null, null, null, null), listOf(row.osm_ref, row.business_name, row.business_city, row.business_website, row.delisted_at))
  }

  /**
   * The bar segments split the sent rows: replied (approved, named, not delisted), no reaction (the
   * no-reaction list) and open (every other sent row). An approved `failed post_data` row is in the
   * catalogue but in no segment; a queued row counts nowhere.
   */
  @Test
  fun landingCountsAndListsFollowTheListingRules() = runBlocking<Unit> {
    val db = openDb()
    val repo = repo(db)
    val submissions = SubmissionRepository(db, clock)
    repo.sent("silent@a.ch", "Silent") // no reaction after 30 days
    repo.sent("listed@b.ch", "Listed") // replied
    repo.sent("nameless@c.ch", null) // open at any age
    repo.sent("delisted@d.ch", "Delisted") // approved but delisted: open
    repo.sent("rejected@e.ch", "Rejected") // open
    repo.sent("pending@f.ch", "Pending") // open
    repo.submit("failed@g.ch", "de", business = Business("node/7", "Failed", null, null))
    repo.claim(repo.idOf("failed@g.ch"))
    repo.markFailed(repo.idOf("failed@g.ch"), TerminalFailure.PostData) // approved: catalogue only
    repo.submit("queued@h.ch", "de", business = Business("node/8", "Queued", null, null)) // nowhere
    for (address in listOf("listed@b.ch", "rejected@e.ch", "pending@f.ch", "delisted@d.ch", "failed@g.ch")) {
      assertTrue(submissions.submit(repo.tokenOf(address), "https://menu.ch/", null), address)
    }
    val pending = submissions.listPending(50).associateBy { it.name }
    assertTrue(submissions.approve(assertNotNull(pending["Listed"]).id))
    assertTrue(submissions.approve(assertNotNull(pending["Delisted"]).id))
    assertTrue(submissions.approve(assertNotNull(pending["Failed"]).id))
    assertTrue(submissions.reject(assertNotNull(pending["Rejected"]).id))
    assertTrue(repo.delist(repo.idOf("delisted@d.ch")))
    // A delisted non-responder, so delisting is checked on both lists.
    repo.sent("silentdelisted@i.ch", "Silent Delisted")
    assertTrue(repo.delist(repo.idOf("silentdelisted@i.ch")))

    val fresh = repo.landingCounts()
    assertEquals(LandingCounts(sent = 7, catalogue = 2, noReaction = 0, replied = 1), fresh)
    assertEquals(6L, fresh.open)
    assertEquals(
      listOf(Listing("Failed", null, null, "https://menu.ch/"), Listing("Listed", "Zürich", "https://listed.ch/", "https://menu.ch/")),
      repo.catalogue(0),
    )
    assertEquals(2L, repo.countCatalogue())
    assertEquals(emptyList(), repo.noReaction(0))

    // Mailed 25 days later: still open once the others are 30 days old.
    clock.advance(Duration.ofDays(25))
    repo.sent("young@j.ch", "Young")
    clock.advance(Duration.ofDays(5))
    val counts = repo.landingCounts()
    assertEquals(LandingCounts(sent = 8, catalogue = 2, noReaction = 1, replied = 1), counts)
    // Young, nameless, delisted, rejected, pending, silent delisted.
    assertEquals(6L, counts.open)
    assertEquals(counts.sent, counts.replied + counts.open + counts.noReaction)
    assertEquals(listOf(Listing("Silent", "Zürich", "https://silent.ch/")), repo.noReaction(0))
    assertEquals(1L, repo.countNoReaction())
  }

  @Test
  fun noReactionCutoffIsThirtyDaysAfterSending() = runBlocking<Unit> {
    val repo = repo()
    repo.sent("silent@a.ch", "Silent")
    clock.advance(Duration.ofDays(29))
    assertEquals(0L, repo.landingCounts().noReaction)
    clock.advance(Duration.ofDays(1).minusMillis(1))
    assertEquals(0L, repo.landingCounts().noReaction)
    assertEquals(emptyList(), repo.noReaction(0))
    clock.advance(Duration.ofMillis(1))
    assertEquals(1L, repo.landingCounts().noReaction)
    assertEquals(1, repo.noReaction(0).size)
  }

  @Test
  fun listsAreOrderedByNameThenIdAndPagedByFifty() = runBlocking<Unit> {
    val repo = repo()
    repo.sent("z@a.ch", "Zeta")
    repo.sent("b2@a.ch", "Beta")
    repo.sent("b1@a.ch", "Beta", city = "Bern")
    (1..48).forEach { repo.sent("m$it@a.ch", "Mid ${it.toString().padStart(2, '0')}") }
    clock.advance(Duration.ofDays(30))
    val first = repo.noReaction(0)
    assertEquals(RecipientRepository.PAGE_SIZE, first.size)
    // Same name: the earlier id first ("b2" was queued before "b1").
    assertEquals(listOf("Zürich", "Bern"), first.take(2).map { it.city })
    assertEquals(listOf("Zeta"), repo.noReaction(1).map { it.name })
    assertEquals(51L, repo.countNoReaction())
  }

  @Test
  fun listableFiltersByEscapedNameAndShowsOnlyTheDomain() = runBlocking<Unit> {
    val repo = repo()
    repo.sent("info@hiltl.ch", "Hiltl")
    repo.sent("info@percent.ch", "100% Vegan")
    repo.sent("info@under.ch", "A_b")
    repo.sent("info@backslash.ch", "Back\\slash")
    repo.sent("info@nameless.ch", null)
    repo.sent("info@gone.ch", "Hiltl Gone")
    repo.delist(repo.idOf("info@gone.ch"))
    repo.submit("queued@tibits.ch", "de", business = Business("node/1", "Tibits", null, null))

    val all = repo.listable(null)
    assertEquals(listOf("100% Vegan", "A_b", "Back\\slash", "Hiltl", "Tibits"), all.map { it.name })
    assertEquals(listOf("percent.ch", "under.ch", "backslash.ch", "hiltl.ch", "tibits.ch"), all.map { it.domain })
    assertEquals(listOf("sent", "sent", "sent", "sent", "queued"), all.map { it.status })
    assertEquals(all, repo.listable("  "))
    assertEquals(listOf("Hiltl"), repo.listable("hIL").map { it.name })
    assertEquals(listOf("100% Vegan"), repo.listable("%").map { it.name })
    assertEquals(listOf("A_b"), repo.listable("_").map { it.name })
    assertEquals(listOf("Back\\slash"), repo.listable("\\").map { it.name })
    assertEquals(emptyList(), repo.listable("x"))
    all.forEach { assertFalse("@" in it.toString(), it.toString()) }
  }

  @Test
  fun delistOnceAndLeaveUpdatedAtAlone() = runBlocking<Unit> {
    val repo = repo()
    val id = repo.sent("info@hiltl.ch", "Hiltl")
    val before = assertNotNull(repo.findByAddress("info@hiltl.ch"))
    val sendCap = repo.countSendCapSince(clock.millis())
    clock.advance(Duration.ofHours(1))
    assertTrue(repo.delist(id))
    assertFalse(repo.delist(id))
    assertFalse(repo.delist(9999))
    val after = assertNotNull(repo.findByAddress("info@hiltl.ch"))
    assertEquals(clock.millis(), after.delisted_at)
    assertEquals(before.updated_at, after.updated_at)
    assertEquals(sendCap, repo.countSendCapSince(before.updated_at))
    assertEquals(1L, repo.landingCounts().sent)
  }

  @Test
  fun businessToStringsHoldNoField() {
    val texts = listOf(
      Business("node/1", "Zq8Name", "Zq8stadt", "https://zq8.ch/").toString(),
      Listing("Zq8Name", "Zq8stadt", "https://zq8.ch/", "https://zq8.ch/menu").toString(),
      Listable(1, "Zq8Name", "Zq8stadt", "sent", "zq8.ch").toString(),
    )
    for (text in texts) for (field in listOf("node/1", "Zq8", "zq8")) assertFalse(field in text, text)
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
}
