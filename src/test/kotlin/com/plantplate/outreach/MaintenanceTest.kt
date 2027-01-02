package com.plantplate.outreach

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.support.testRequests
import app.cash.sqldelight.db.QueryResult
import com.plantplate.config.Secret
import com.plantplate.db.Database
import com.plantplate.support.FailingDriver
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.TEST_VISITOR_DATA_KEY
import com.plantplate.support.TEST_VISITOR_HASH_KEY
import com.plantplate.support.anotherRequest
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import com.plantplate.support.visitor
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

  private fun seed(db: Database) = Seed(RecipientRepository(db, clock), outbox(db), testRequests(db, clock, 100))

  private fun requests(db: Database) =
    RequestRepository(db, clock, VisitorCrypto(Secret(TEST_VISITOR_DATA_KEY), Secret(TEST_VISITOR_HASH_KEY)))

  private fun maintenance(db: Database) = Maintenance(requests(db), outbox(db), registry, SubmissionRepository(db, clock))

  private fun count(db: Database, sql: String): Long =
    db.driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value

  private fun rows(action: String): Double = registry.find("maintenance.rows").tag("action", action).counter()?.count() ?: 0.0

  /**
   * An admin approval stopped before its restaurant mail (the 4th driver call: insert, upsert, link,
   * enqueue): a recipient and its linked request, no restaurant mail.
   */
  private fun requestWithoutMail(address: String) = runBlocking {
    val failing = FailingDriver(Database.open(path).driver, failAt = 4)
    val db = Database(failing)
    try {
      failing.arm()
      assertFailsWith<SQLException> { seed(db).enqueue(address, "de") }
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
  fun queuedMailsOfAStoppedRestaurantAreSkippedAndNotReEnqueued() = runBlocking<Unit> {
    val db = open()
    val seed = seed(db)
    val row = seed.sent("info@a.ch", business = Business("node/1", "A", null, null))
    clock.advance(Duration.ofMinutes(1))
    anotherRequest(db, clock, "info@a.ch")
    val submissions = SubmissionRepository(db, clock)
    assertTrue(submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))

    // A pending proof stops nothing.
    maintenance(db).runOnce(startup = true)
    assertEquals(listOf("sent", "queued"), outbox(db).restaurantMails(row.id).map { it.status })
    assertEquals(0.0, rows("skip_stopped"))

    assertTrue(submissions.approve(submissions.listPending(1).single()))
    maintenance(db).runOnce(startup = true)
    assertEquals(listOf("sent", "skipped"), outbox(db).restaurantMails(row.id).map { it.status })
    assertEquals(1.0, rows("skip_stopped"))
    maintenance(db).runOnce(startup = true)
    assertEquals(2, outbox(db).restaurantMails(row.id).size)
    assertEquals(0.0, rows("adopt"))
  }

  @Test
  fun photosOfSubmissionsPendingPastTheRetentionAreDeleted() = runBlocking<Unit> {
    val db = open()
    val seed = seed(db)
    val row = seed.sent("info@a.ch", business = Business("node/1", "A", null, null))
    val submissions = SubmissionRepository(db, clock)
    assertTrue(submissions.submit(row.upload_token, null, null, photo = byteArrayOf(1, 2, 3)))
    clock.advance(Duration.ofDays(30))
    maintenance(db).runOnce(startup = false)
    assertEquals(0.0, rows("expire_photos"), "not older than the retention yet")
    assertTrue(submissions.listPending(1).single().hasPhoto)
    clock.advance(Duration.ofMillis(1))
    maintenance(db).runOnce(startup = false)
    assertEquals(1.0, rows("expire_photos"))
    val pending = submissions.listPending(1).single()
    assertEquals(false, pending.hasPhoto)
    assertNull(submissions.pendingPhoto(pending.id))
  }

  /** A crash right after the confirm UPDATE: no recipient yet. The request is still linked, counted and mailed. */
  @Test
  fun aConfirmWithoutItsFollowUpsIsLinkedCountedAndMailedOnceEvenAfterLongDowntime() = runBlocking<Unit> {
    val db = open()
    val requests = requests(db)
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    assertEquals(ConfirmResult.Confirmed, requests.confirm(token).result)
    assertNull(RecipientRepository(db, clock).findByAddress("info@a.ch"))
    clock.advance(Duration.ofDays(10))

    // The unlinked case is unbounded: even a periodic run repairs it.
    maintenance(db).runOnce(startup = false)
    val recipient = assertNotNull(RecipientRepository(db, clock).findByAddress("info@a.ch"))
    assertEquals(listOf("queued"), outbox(db).restaurantMails(recipient.id).map { it.status })
    assertEquals(1, requests.countRequests(recipient.id))
    maintenance(db).runOnce(startup = true)
    assertEquals(1, outbox(db).restaurantMails(recipient.id).size)
    assertEquals(0.0, rows("adopt"))
  }

  /** Maintenance between upsertRecipient and linkRecipient: no legacy adoption, one restaurant mail, count 1. */
  @Test
  fun maintenanceBetweenUpsertAndLinkGivesOneMailAndCountOne() = runBlocking<Unit> {
    val db = open()
    val requests = requests(db)
    // Another restaurant's finished flow, so the counts below are not trivially 1.
    requests.confirmAndComplete(assertNotNull(requests.intake("w@mailbox.ch", "info@b.ch")))
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    val requestId = assertNotNull(requests.confirm(token).requestId)
    assertTrue(requests.upsertRecipient(requestId))

    maintenance(db).runOnce(startup = false)
    // The rest of the interrupted flow finds nothing left to do.
    requests.linkRecipient(requestId)
    requests.enqueueRestaurantMail(requestId)
    maintenance(db).runOnce(startup = true)

    val recipient = assertNotNull(RecipientRepository(db, clock).findByAddress("info@a.ch"))
    assertEquals(1, outbox(db).restaurantMails(recipient.id).size)
    assertEquals(1, requests.countRequests(recipient.id))
    assertEquals(2L, count(db, "SELECT count(*) FROM request WHERE confirmed_at IS NOT NULL"))
    assertEquals(0L, count(db, "SELECT count(*) FROM request WHERE origin = 'legacy'"))
    assertEquals(0.0, rows("adopt"))
  }

  @Test
  fun maintenancePurgesExpiredRequestsAddsMissingConfirmMailsAndWipesWhatIsDone() = runBlocking<Unit> {
    val db = open()
    val requests = requests(db)
    val outbox = outbox(db)
    // An intake stopped after its insert: no confirm mail yet.
    val created = requests.createUnconfirmed(
      visitor("v@mailbox.ch"), "info@a.ch", "de", "en", null, false, false,
    ) as IntakeResult.Created
    maintenance(db).runOnce(startup = false)
    val confirm = outbox.mailsOfRequest(created.requestId).single()
    assertEquals("confirm", confirm.kind)
    assertEquals(1.0, rows("reconcile_unconfirmed"))

    assertTrue(outbox.claim(confirm.id) && outbox.markSent(confirm.id))
    maintenance(db).runOnce(startup = false)
    val row = assertNotNull(requests.find(created.requestId))
    assertNull(row.emailEnc)
    assertNull(row.confirmTokenEnc)
    assertEquals(1.0, rows("wipe_done"))
    assertEquals(1.0, rows("wipe_confirm_tokens"))

    clock.advance(Duration.ofHours(24))
    maintenance(db).runOnce(startup = false)
    assertNull(requests.find(created.requestId))
    assertEquals(1.0, rows("purge_expired"))
    assertEquals(0L, count(db, "SELECT count(*) FROM outbox"))
  }
}
