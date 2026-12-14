package com.plantplate.outreach

import com.plantplate.db.Database
import com.plantplate.support.FailingDriver
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.anotherRequest
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The reconciles of [Maintenance]: what a periodic and a startup run repair, and what they leave alone. */
class MaintenanceTest {
  private val dir = Files.createTempDirectory("plant-plate-maintenance").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val registry = SimpleMeterRegistry()
  private val toClose = mutableListOf<Database>()

  @AfterTest
  fun tearDown() {
    toClose.forEach { it.close() }
    dir.deleteRecursively()
  }

  private fun open(): Database = Database.open(path).also { toClose += it }

  private fun outbox(db: Database) = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)

  private fun seed(db: Database) = Seed(RecipientRepository(db, clock, 100), outbox(db))

  private fun maintenance(db: Database) = Maintenance(RequestRepository(db, clock), outbox(db), registry)

  private fun rows(action: String): Double = registry.find("maintenance.rows").tag("action", action).counter()?.count() ?: 0.0

  /** `submit` stopped after its request insert: a recipient and its request, no restaurant mail. */
  private fun requestWithoutMail(address: String) = runBlocking {
    val failing = FailingDriver(Database.open(path).driver, failAt = 3)
    val db = Database(failing)
    try {
      failing.arm()
      assertFailsWith<SQLException> { seed(db).submit(address, "de") }
    } finally {
      db.close()
    }
  }

  @Test
  fun aPeriodicRunLooksBackSevenDaysTheStartupRunWithoutBound() = runBlocking<Unit> {
    requestWithoutMail("info@a.ch")
    clock.advance(Duration.ofDays(10))
    val db = open()
    val seed = seed(db)
    val id = seed.recipient("info@a.ch").id

    maintenance(db).runOnce(startup = false)
    assertTrue(outbox(db).restaurantMails(id).isEmpty(), "older than the periodic window")
    maintenance(db).runOnce(startup = true)
    assertEquals(listOf("queued"), outbox(db).restaurantMails(id).map { it.status })
    assertEquals(1.0, rows("reconcile_confirmed"))

    // Idempotent: a second run adds nothing.
    maintenance(db).runOnce(startup = true)
    assertEquals(1, outbox(db).restaurantMails(id).size)
  }

  @Test
  fun aRecentRequestWithoutMailIsEnqueuedByAPeriodicRun() = runBlocking<Unit> {
    requestWithoutMail("info@a.ch")
    clock.advance(Duration.ofDays(6))
    val db = open()
    maintenance(db).runOnce(startup = false)
    assertEquals(listOf("queued"), outbox(db).restaurantMails(seed(db).recipient("info@a.ch").id).map { it.status })
  }

  @Test
  fun queuedMailsOfAnAnsweredRestaurantAreSkippedAndNotReEnqueued() = runBlocking<Unit> {
    val db = open()
    val seed = seed(db)
    val row = seed.sent("info@a.ch", business = Business("node/1", "A", null, null))
    clock.advance(Duration.ofMinutes(1))
    anotherRequest(db, clock, "info@a.ch")
    assertTrue(SubmissionRepository(db, clock).submit(row.upload_token, null, null))

    maintenance(db).runOnce(startup = true)
    assertEquals(listOf("sent", "skipped"), outbox(db).restaurantMails(row.id).map { it.status })
    assertEquals(1.0, rows("skip_answered"))
    maintenance(db).runOnce(startup = true)
    assertEquals(2, outbox(db).restaurantMails(row.id).size)
    assertEquals(0.0, rows("adopt"))
  }
}
