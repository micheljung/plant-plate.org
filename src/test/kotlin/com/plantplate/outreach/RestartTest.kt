package com.plantplate.outreach

import app.cash.sqldelight.db.QueryResult
import com.plantplate.db.Database
import com.plantplate.module
import com.plantplate.support.FailingDriver
import com.plantplate.support.FakeMailer
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import com.plantplate.support.testConfig
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 14 and AC3: the database persists across restarts, the worker resumes queued rows, and no mail is lost or doubled. */
class RestartTest {
  private val dir = Files.createTempDirectory("plant-plate-restart").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val config = testConfig()

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  /** Fresh repositories on [db] (a restart opens a fresh database and fresh repositories). */
  private class Repos(val db: Database, clock: MutableClock) {
    val repo = RecipientRepository(db, clock, 100)
    val outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
    val requests = RequestRepository(db, clock, testConfig())
    val seed = Seed(repo, outbox)
  }

  private fun <T> withRepos(db: Database = Database.open(path), block: suspend (Repos) -> T): T = runBlocking {
    try {
      block(Repos(db, clock))
    } finally {
      db.close()
    }
  }

  /** Starts and stops the module on the file without a worker: failInterrupted and the startup maintenance run. */
  private fun restart(mailer: FakeMailer = FakeMailer()) = testApplication {
    application { module(config, mailer, Database.open(path), clock, startWorker = false, safeHttp = null) }
    startApplication()
  }

  private fun count(sql: String): Long = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
    c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
  }

  @Test
  fun queuedRowSurvivesCloseAndReopenAndANewWorkerSendsIt() {
    withRepos { assertEquals(SubmitResult.Queued, it.seed.submit("info@a.ch", "en")) }

    val mailer = FakeMailer()
    withRepos { r ->
      assertEquals("queued", r.seed.mail("info@a.ch").status)
      OutreachWorker(r.outbox, mailer, config, clock, SimpleMeterRegistry()).processDue()
    }
    assertEquals(listOf("info@a.ch"), mailer.sent.map { it.to })
    withRepos { assertEquals("sent", it.seed.mail("info@a.ch").status) }
  }

  @Test
  fun sendingRowBecomesInterruptedAtModuleStartEvenWithoutWorker() {
    withRepos { it.seed.sending("info@a.ch") }
    val mailer = FakeMailer()
    restart(mailer)
    withRepos { r ->
      val mail = r.seed.mail("info@a.ch")
      assertEquals("failed", mail.status)
      assertEquals("interrupted", mail.failure_kind)
    }
    assertTrue(mailer.attempts.isEmpty())
  }

  @Test
  fun schemaCreationReRunsOnAnExistingFileWithoutLosingRows() {
    withRepos { it.seed.submit("info@a.ch", "de") }
    // Force Database.open to run Schema.create and the v4 backfill again on the populated file.
    DriverManager.getConnection("jdbc:sqlite:$path").use { it.createStatement().execute("PRAGMA user_version = 0") }
    withRepos { r ->
      assertEquals("queued", r.seed.mail("info@a.ch").status)
      assertEquals(SubmitResult.Queued, r.seed.submit("info@b.ch", "de"))
    }
    assertEquals(2L, count("SELECT count(*) FROM request"))
    assertEquals(2L, count("SELECT count(*) FROM outbox"))
    DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
      c.createStatement().executeQuery("PRAGMA user_version").use { assertEquals(4, it.getInt(1)) }
    }
  }

  /**
   * A stop after each statement of `submit` (k = 1.. until a run completes): after a restart (startup
   * maintenance) the restaurant has no row, or exactly one request and one restaurant mail, which the
   * worker sends once.
   */
  @Test
  fun aStopAfterAnyStatementOfSubmitEndsWithAtMostOneMail() {
    var k = 1
    while (true) {
      val run = dir.resolve("k$k").apply { mkdirs() }.resolve("test.db").path
      val failing = FailingDriver(Database.open(run).driver, failAt = k)
      val threw = withRepos(Database(failing)) { r ->
        failing.arm()
        try {
          r.seed.submit("info@a.ch", "de", business = Business("node/1", "A", null, null))
          false
        } catch (e: SQLException) {
          true
        }
      }
      assertEquals(threw, failing.fired, "k=$k")
      val mailer = FakeMailer()
      testApplication {
        application { module(config, mailer, Database.open(run), clock, startWorker = false, safeHttp = null) }
        startApplication()
      }
      withRepos(Database.open(run)) { r ->
        OutreachWorker(r.outbox, mailer, config, clock, SimpleMeterRegistry()).processDue()
        val recipient = r.repo.findByAddress("info@a.ch")
        if (recipient == null) {
          assertEquals(1, k, "only a failed first statement leaves no row")
          assertTrue(mailer.attempts.isEmpty())
        } else {
          assertEquals(listOf("sent"), r.outbox.restaurantMails(recipient.id).map { it.status }, "k=$k")
          assertEquals(listOf("info@a.ch"), mailer.sent.map { it.to }, "k=$k")
        }
      }
      DriverManager.getConnection("jdbc:sqlite:$run").use { c ->
        c.createStatement().executeQuery("SELECT count(*) FROM request").use { assertEquals(if (k == 1) 0 else 1, it.getInt(1), "k=$k") }
      }
      if (!threw) break
      k++
    }
    assertEquals(4, k, "submit is three statements")
  }

  /** Maintenance running between `insertIfAllowed` and `insertForRecipient`: adopt wins, submit adds nothing. */
  @Test
  fun maintenanceBetweenTheRecipientAndItsRequestGivesOneRequestAndOneMail() {
    val failing = FailingDriver(Database.open(path).driver, failAt = 2)
    withRepos(Database(failing)) { r ->
      failing.arm()
      runCatching { r.seed.submit("info@a.ch", "de") }
    }
    withRepos { r ->
      val maintenance = Maintenance(r.requests, r.outbox, SimpleMeterRegistry())
      maintenance.runOnce(startup = false)
      val id = r.seed.recipient("info@a.ch").id
      // The rest of the interrupted submit: its request insert loses to the adopted one.
      assertNull(r.requests.insertForRecipient(id, "admin"))
      maintenance.runOnce(startup = false)
      assertEquals(1, r.outbox.restaurantMails(id).size)
    }
    assertEquals(1L, count("SELECT count(*) FROM request"))
    assertEquals(1L, count("SELECT count(*) FROM request WHERE origin = 'legacy'"))
    assertFalse(count("SELECT count(*) FROM outbox WHERE status <> 'queued'") > 0)
  }

  /**
   * Runs [flow] on a fresh file with the k-th driver call failing, k = 1.. until a run completes; each
   * run is prepared by [setup] (unarmed), followed by a restart (failInterrupted and the startup
   * maintenance run) and then checked by [check] on a reopened file. Returns the number of runs.
   */
  private fun restartLoop(
    setup: suspend (Repos) -> Unit,
    flow: suspend (Repos) -> Unit,
    check: suspend (Repos, Int, FakeMailer) -> Unit,
  ): Int {
    var k = 1
    while (true) {
      val run = dir.resolve("loop$k").apply { mkdirs() }.resolve("test.db").path
      withRepos(Database.open(run)) { setup(it) }
      val failing = FailingDriver(Database.open(run).driver, failAt = k)
      val threw = withRepos(Database(failing)) { r ->
        failing.arm()
        try {
          flow(r)
          false
        } catch (e: SQLException) {
          true
        }
      }
      assertEquals(threw, failing.fired, "k=$k")
      val mailer = FakeMailer()
      testApplication {
        application { module(config, mailer, Database.open(run), clock, startWorker = false, safeHttp = null) }
        startApplication()
      }
      withRepos(Database.open(run)) { check(it, k, mailer) }
      if (!threw) return k
      k++
    }
  }

  private suspend fun Repos.restaurantMailStatuses(address: String): List<String> =
    repo.findByAddress(address)?.let { r -> outbox.restaurantMails(r.id).map { it.status } } ?: emptyList()

  /** A stop after each statement of the intake: after a restart the request has exactly one confirm mail. */
  @Test
  fun aStopAfterAnyStatementOfTheIntakeEndsWithAtMostOneConfirmMail() {
    var created = false
    val runs = restartLoop(
      setup = {},
      flow = { r -> created = r.requests.intake("v@mailbox.ch", "info@a.ch") != null },
      check = { r, k, _ ->
        val requests = count("SELECT count(*) FROM request", r)
        val confirms = count("SELECT count(*) FROM outbox WHERE kind = 'confirm'", r)
        assertEquals(if (k == 1) 0L else 1L, requests, "k=$k")
        assertEquals(requests, confirms, "k=$k: every request has its confirm mail")
      },
    )
    assertTrue(created)
    assertTrue(runs >= 3, "the intake is at least two statements")
  }

  /**
   * A stop after each statement of the confirm (k = 1..): after a restart, and the visitor's repeat
   * POST, the restaurant has exactly one restaurant mail, sent once, and a count of 1. From k = 2 on
   * (the confirm UPDATE committed) the startup maintenance alone finishes the flow.
   */
  @Test
  fun aStopAfterAnyStatementOfTheConfirmEndsWithOneMailAndCountOne() {
    var token = ""
    val runs = restartLoop(
      setup = { r -> token = checkNotNull(r.requests.intake("v@mailbox.ch", "info@a.ch")) },
      flow = { r -> r.requests.confirmAndComplete(token) },
      check = { r, k, mailer ->
        if (k >= 2) assertEquals(listOf("queued"), r.restaurantMailStatuses("info@a.ch"), "k=$k: repaired at startup")
        val again = r.requests.confirmAndComplete(token)
        assertTrue(again.result in setOf(ConfirmResult.Confirmed, ConfirmResult.AlreadyConfirmed), "k=$k")
        OutreachWorker(r.outbox, mailer, config, clock, SimpleMeterRegistry()).processDue()
        assertEquals(listOf("sent"), r.restaurantMailStatuses("info@a.ch"), "k=$k")
        assertEquals(listOf("info@a.ch"), mailer.sent.map { it.to }, "k=$k")
        assertEquals(1, r.requests.countRequestsByAddress("info@a.ch"), "k=$k")
        assertEquals(0L, count("SELECT count(*) FROM request WHERE origin = 'legacy'", r), "k=$k")
      },
    )
    assertTrue(runs >= 5, "confirm is at least four statements")
  }

  /**
   * A stop after each statement of an admin approval: after a restart and the admin's retry, exactly
   * one request and one restaurant mail; the retry of a committed approval is "already contacted".
   */
  @Test
  fun aStopAfterAnyStatementOfAnAdminApprovalEndsWithOneMail() {
    val runs = restartLoop(
      setup = {},
      flow = { r -> r.requests.createAdmin("info@a.ch", "de") },
      check = { r, k, mailer ->
        val retry = r.requests.createAdmin("info@a.ch", "de")
        assertEquals(if (k == 1) QueueResult.Queued else QueueResult.AlreadyContacted, retry, "k=$k")
        OutreachWorker(r.outbox, mailer, config, clock, SimpleMeterRegistry()).processDue()
        assertEquals(listOf("sent"), r.restaurantMailStatuses("info@a.ch"), "k=$k")
        assertEquals(listOf("info@a.ch"), mailer.sent.map { it.to }, "k=$k")
        assertEquals(1L, count("SELECT count(*) FROM request", r), "k=$k")
        assertEquals(0, r.requests.countRequestsByAddress("info@a.ch"), "admin requests count 0")
      },
    )
    assertTrue(runs >= 5, "admin approval is at least four statements")
  }

  /** A count on the file [r] is open on. */
  private fun count(sql: String, r: Repos): Long =
    r.db.driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value
}
