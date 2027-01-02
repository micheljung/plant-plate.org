package com.plantplate.outreach

import com.plantplate.support.approve
import com.plantplate.support.reject
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.plantplate.db.Database
import com.plantplate.support.testRequests
import com.plantplate.db.DatabaseClosedException
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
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

  /** The database of each repository, so [outbox] and [seed] work on the same file. */
  private val dbs = mutableMapOf<RecipientRepository, Database>()

  /** The daily queue cap and admin reserve of each repository's [seed] ([RequestRepository]). */
  private val caps = mutableMapOf<RecipientRepository, Pair<Int, Int>>()

  private fun repo(db: Database = openDb(), queueCap: Int = 100, adminReserve: Int = 0) =
    RecipientRepository(db, clock).also {
      dbs[it] = db
      caps[it] = queueCap to adminReserve
    }

  private val RecipientRepository.outbox: OutboxRepository
    get() = OutboxRepository(dbs.getValue(this), clock, Duration.ofSeconds(60), 10)

  private val RecipientRepository.seed: Seed
    get() {
      val (cap, reserve) = caps[this] ?: (100 to 0)
      return Seed(this, outbox, testRequests(dbs.getValue(this), clock, cap, reserve))
    }

  private fun jdbc(): Connection = DriverManager.getConnection("jdbc:sqlite:$path")

  private suspend fun RecipientRepository.idOf(address: String): Long = assertNotNull(findByAddress(address)).id

  @Test
  fun submitQueuesDedupesAndEnforcesQueueCap() = runBlocking<Unit> {
    val repo = repo(queueCap = 2)
    assertEquals(QueueResult.Queued, repo.seed.enqueue("a@restaurant.ch", "de"))
    assertEquals(QueueResult.AlreadyContacted, repo.seed.enqueue("a@restaurant.ch", "en"))
    assertEquals(QueueResult.Queued, repo.seed.enqueue("b@restaurant.ch", "en"))
    assertEquals(QueueResult.QueueCapReached, repo.seed.enqueue("c@restaurant.ch", "de"))
    // A duplicate is still labelled as such once the cap is reached.
    assertEquals(QueueResult.AlreadyContacted, repo.seed.enqueue("a@restaurant.ch", "de"))
    assertEquals(2L, repo.countCreatedSince(RecipientRepository.utcDayStart(clock.millis())))

    val row = assertNotNull(repo.findByAddress("a@restaurant.ch"))
    assertEquals("de", row.language)
    // The send columns are frozen: the filler an old binary never sends; the mail is an outbox row.
    assertEquals("failed" to "internal", row.status to row.failure_kind)
    assertEquals(0L, row.attempts)
    assertEquals(clock.millis(), row.next_attempt_at)
    val mail = repo.outbox.restaurantMails(row.id).single()
    assertEquals("queued", mail.status)
    assertEquals(0L, mail.attempts)
    assertNull(mail.failure_kind)
    assertEquals(clock.millis(), mail.next_attempt_at)
    assertEquals(22, row.upload_token.length)
    assertTrue(row.upload_token != assertNotNull(repo.findByAddress("b@restaurant.ch")).upload_token)

    // The cap counts rows created since UTC midnight.
    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    assertEquals(QueueResult.Queued, repo.seed.enqueue("c@restaurant.ch", "de"))
  }

  @Test
  fun pixelTokensAreDistinctLowercaseHex() = runBlocking<Unit> {
    val repo = repo()
    val tokens = (1..20).map { i ->
      repo.seed.enqueue("r$i@restaurant.ch", "de")
      assertNotNull(assertNotNull(repo.findByAddress("r$i@restaurant.ch")).pixel_token)
    }
    tokens.forEach { assertTrue(Regex("^[0-9a-f]{32}$").matches(it), it) }
    assertEquals(tokens.size, tokens.toSet().size)
  }

  @Test
  fun markOpenedSetsOpenedAtOnceAndLeavesUpdatedAtAndSendCapAlone() = runBlocking<Unit> {
    val repo = repo()
    val sent = repo.seed.sent("info@restaurant.ch")
    assertNull(sent.opened_at)

    // The next UTC day: the open must not move the mail into that day's send cap.
    clock.now = Instant.parse("2026-12-09T08:00:00Z")
    val dayStart = RecipientRepository.utcDayStart(clock.millis())
    val restaurant = setOf(MailKind.Restaurant)
    assertEquals(0L, repo.outbox.countSendCapSince(dayStart, restaurant))
    assertTrue(repo.markOpened(assertNotNull(sent.pixel_token)))
    val opened = assertNotNull(repo.findByAddress("info@restaurant.ch"))
    assertEquals(clock.millis(), opened.opened_at)
    assertEquals(sent.updated_at, opened.updated_at)
    assertEquals("sent", repo.seed.mail("info@restaurant.ch").status)
    assertEquals(0L, repo.outbox.countSendCapSince(dayStart, restaurant))

    // A repeat or unknown token changes nothing.
    clock.advance(Duration.ofHours(1))
    assertFalse(repo.markOpened(assertNotNull(sent.pixel_token)))
    assertFalse(repo.markOpened("0".repeat(32)))
    assertEquals(opened, repo.findByAddress("info@restaurant.ch"))
  }

  @Test
  fun adminApprovalsStopAtTheReserveWhileVisitorConfirmsStillQueue() = runBlocking<Unit> {
    val repo = repo(queueCap = 3, adminReserve = 1)
    val business = Business("node/1", "C", null, null)
    assertEquals(QueueResult.Queued, repo.seed.enqueue("a@restaurant.ch", "de"))
    assertEquals(QueueResult.Queued, repo.seed.enqueue("b@restaurant.ch", "de"))
    assertEquals(QueueResult.QueueCapReached, repo.seed.enqueue("c@restaurant.ch", "de"))
    assertEquals(QueueResult.AlreadyContacted, repo.seed.enqueue("a@restaurant.ch", "de"))
    assertEquals(QueueResult.Queued, repo.seed.enqueue("c@restaurant.ch", "de", business = business))
    assertEquals(QueueResult.QueueCapReached, repo.seed.enqueue("d@restaurant.ch", "de", business = business))
  }

  @Test
  fun twoInstances() = runBlocking<Unit> {
    val repos = listOf(repo(openDb()), repo(openDb()))
    val start = CountDownLatch(1)
    val results = (0 until 50).map { i ->
      async(Dispatchers.IO) {
        start.await()
        repos[i % 2].seed.enqueue("info@restaurant.ch", "de")
      }
    }.also { start.countDown() }.awaitAll()

    assertEquals(1, results.count { it == QueueResult.Queued })
    assertEquals(49, results.count { it == QueueResult.AlreadyContacted })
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
        repos[i % 2].seed.enqueue("r$i@restaurant.ch", "de")
      }
    }.also { start.countDown() }.awaitAll()

    assertEquals(cap, results.count { it == QueueResult.Queued })
    assertEquals(40 - cap, results.count { it == QueueResult.QueueCapReached })
    assertEquals(cap.toLong(), openDb().queries.healthCheck().executeAsOne())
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
    val db = Database(driver).also { toClose += it }
    return RecipientRepository(db, clock).also { dbs[it] = db }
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
      // A recipient write (its statements retry through this repository's hook).
      assertFalse(repo.delist(1))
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
      assertFailsWith<DatabaseBusyException> { repo.delist(2) }
      assertFailsWith<DatabaseBusyException> { repo.delist(1) }
      lock.createStatement().use { it.execute("ROLLBACK") }
    }
    assertEquals(listOf(1, 2, 3, 4, 1, 2, 3, 4), retries)
    assertEquals(QueueResult.Queued, repo.seed.enqueue("info@restaurant.ch", "de"))
  }

  @Test
  fun reopenKeepsRows() = runBlocking<Unit> {
    val first = openDb()
    repo(first).seed.enqueue("info@restaurant.ch", "en")
    first.close()

    val reopened = repo(openDb())
    val row = assertNotNull(reopened.findByAddress("info@restaurant.ch"))
    assertEquals("queued", reopened.seed.mail("info@restaurant.ch").status)
    assertEquals("en", row.language)
    assertEquals(QueueResult.AlreadyContacted, reopened.seed.enqueue("info@restaurant.ch", "de"))
    assertEquals(7L, userVersion())
  }

  @Test
  fun schemaRerunCreatesMissingIndexes() = runBlocking<Unit> {
    val first = openDb()
    repo(first).seed.enqueue("info@restaurant.ch", "de")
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
      "recipient_osm_ref",
      "osm_listing_country",
      "import_job_status", "request_basket_hash",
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
    assertEquals(7L, userVersion())
    assertNotNull(reopened.findByAddress("info@restaurant.ch"))
    // The re-run adopted nothing twice: still one request and one restaurant mail.
    assertEquals(1, reopened.outbox.restaurantMails(reopened.idOf("info@restaurant.ch")).size)
    assertEquals(1L, count("SELECT count(*) FROM request"))
  }

  @Test
  fun callsAfterCloseThrowDatabaseClosedException() = runBlocking<Unit> {
    val db = openDb()
    val repo = repo(db)
    repo.seed.enqueue("info@restaurant.ch", "de")
    assertTrue(repo.isHealthy())
    db.close()

    assertFailsWith<DatabaseClosedException> { repo.seed.enqueue("other@restaurant.ch", "de") }
    assertFailsWith<DatabaseClosedException> { repo.countSent() }
    assertFailsWith<DatabaseClosedException> { repo.delist(1) }
    assertFalse(repo.isHealthy())
  }

  /** Queues [address] as a visitor confirm of business [name] and marks it sent now. */
  private suspend fun RecipientRepository.sent(address: String, name: String?, city: String? = "Zürich"): Long {
    val business = name?.let { Business("node/${address.length}", it, city, "https://$it.ch/".lowercase().replace(" ", "")) }
    return seed.sent(address, business = business).id
  }

  private suspend fun RecipientRepository.tokenOf(address: String): String = assertNotNull(findByAddress(address)).upload_token

  @Test
  fun submitWithoutBusinessLeavesTheBusinessColumnsNull() = runBlocking<Unit> {
    val repo = repo()
    repo.seed.enqueue("admin@restaurant.ch", "de")
    val row = assertNotNull(repo.findByAddress("admin@restaurant.ch"))
    assertEquals(listOf(null, null, null, null, null), listOf(row.osm_ref, row.business_name, row.business_city, row.business_website, row.delisted_at))
  }

  /**
   * The bar segments split the sent rows: replied (approved, named, not delisted), no reaction (the
   * no-reaction list: no pending or approved submission, not opted out; a rejected one counts) and open
   * (every other sent row). An approved `failed post_data` row is in the catalogue but in no segment; a
   * queued row counts nowhere.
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
    repo.sent("rejected@e.ch", "Rejected") // no reaction after 30 days
    repo.sent("pending@f.ch", "Pending") // open
    repo.seed.failed("failed@g.ch", TerminalFailure.PostData, business = Business("node/7", "Failed", null, null)) // approved: catalogue only
    repo.seed.queued("queued@h.ch", business = Business("node/8", "Queued", null, null)) // nowhere
    for (address in listOf("listed@b.ch", "rejected@e.ch", "pending@f.ch", "delisted@d.ch", "failed@g.ch")) {
      assertTrue(submissions.submit(repo.tokenOf(address), "https://menu.ch/", null), address)
    }
    val pending = submissions.listPending(50).associateBy { it.name }
    assertTrue(submissions.approve(assertNotNull(pending["Listed"])))
    assertTrue(submissions.approve(assertNotNull(pending["Delisted"])))
    assertTrue(submissions.approve(assertNotNull(pending["Failed"])))
    assertTrue(submissions.reject(assertNotNull(pending["Rejected"])))
    assertTrue(repo.delist(repo.idOf("delisted@d.ch")))
    // A delisted non-responder, so delisting is checked on both lists.
    repo.sent("silentdelisted@i.ch", "Silent Delisted")
    assertTrue(repo.delist(repo.idOf("silentdelisted@i.ch")))
    // Opted out: open at any age, never on the no-reaction list.
    repo.sent("optout@k.ch", "Opted Out")
    assertTrue(repo.optOut(repo.tokenOf("optout@k.ch")))

    val fresh = repo.landingCounts()
    assertEquals(LandingCounts(sent = 8, catalogue = 2, noReaction = 0, replied = 1), fresh)
    assertEquals(7L, fresh.open)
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
    assertEquals(LandingCounts(sent = 9, catalogue = 2, noReaction = 2, replied = 1), counts)
    // Young, nameless, delisted, pending, silent delisted, opted out.
    assertEquals(6L, counts.open)
    assertEquals(counts.sent, counts.replied + counts.open + counts.noReaction)
    assertEquals(
      listOf(Listing("Rejected", "Zürich", "https://rejected.ch/", requests = 1), Listing("Silent", "Zürich", "https://silent.ch/", requests = 1)),
      repo.noReaction(0),
    )
    assertEquals(2L, repo.countNoReaction())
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
    repo.seed.queued("queued@tibits.ch", business = Business("node/1", "Tibits", null, null))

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
    val sendCap = repo.outbox.countSendCapSince(clock.millis(), setOf(MailKind.Restaurant))
    clock.advance(Duration.ofHours(1))
    assertTrue(repo.delist(id))
    assertFalse(repo.delist(id))
    assertFalse(repo.delist(9999))
    val after = assertNotNull(repo.findByAddress("info@hiltl.ch"))
    assertEquals(clock.millis(), after.delisted_at)
    assertEquals(before.updated_at, after.updated_at)
    assertEquals(sendCap, repo.outbox.countSendCapSince(before.updated_at, setOf(MailKind.Restaurant)))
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

  private fun count(sql: String): Long = jdbc().use { c ->
    c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
  }

  private fun userVersion(): Long = jdbc().use { c ->
    c.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } }
  }
}
