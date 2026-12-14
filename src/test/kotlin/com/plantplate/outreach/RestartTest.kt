package com.plantplate.outreach

import com.plantplate.db.Database
import com.plantplate.module
import com.plantplate.support.FailingDriver
import com.plantplate.support.FakeMailer
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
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
  private class Repos(db: Database, clock: MutableClock) {
    val repo = RecipientRepository(db, clock, 100)
    val outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
    val requests = RequestRepository(db, clock)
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
}
