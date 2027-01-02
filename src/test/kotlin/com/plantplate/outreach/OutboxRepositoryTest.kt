package com.plantplate.outreach

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.support.reject
import com.plantplate.support.testRequests
import com.plantplate.db.Database
import com.plantplate.db.DatabaseClosedException
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.anotherRequest
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxRepositoryTest {
  private val dir = Files.createTempDirectory("plant-plate-outbox").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val db = Database.open(path)
  private val repo = RecipientRepository(db, clock)
  private val submissions = SubmissionRepository(db, clock)
  private var outbox = outbox()
  private val seed get() = Seed(repo, outbox, testRequests(db, clock))
  private val restaurant = setOf(MailKind.Restaurant)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun outbox(dailyCap: Int = 10) = OutboxRepository(db, clock, Duration.ofSeconds(60), dailyCap)

  private suspend fun anotherRequest(address: String): Long? = anotherRequest(db, clock, address)

  private suspend fun due(): List<Long> = outbox.selectDueRestaurant(50).map { it.id }

  // --- the state machine (moved from RecipientRepositoryTest) -------------------------------

  @Test
  fun claimSucceedsOnceThenFails() = runBlocking<Unit> {
    seed.queued("info@restaurant.ch")
    val id = seed.mail("info@restaurant.ch").id
    assertTrue(outbox.claim(id))
    assertFalse(outbox.claim(id))
    Database.open(path).let { other ->
      try {
        assertFalse(OutboxRepository(other, clock, Duration.ofSeconds(60), 10).claim(id), "a second instance")
      } finally {
        other.close()
      }
    }
    val mail = seed.mail("info@restaurant.ch")
    assertEquals("sending", mail.status)
    assertEquals(clock.millis(), mail.last_attempt_at)
  }

  @Test
  fun markFailedFromQueued() = runBlocking<Unit> {
    seed.queued("info@restaurant.ch")
    val id = seed.mail("info@restaurant.ch").id
    assertTrue(outbox.markFailed(id, TerminalFailure.Internal))
    val mail = seed.mail("info@restaurant.ch")
    assertEquals("failed", mail.status)
    assertEquals("internal", mail.failure_kind)
    assertEquals(0L, mail.attempts)
    assertFalse(outbox.claim(id))
    assertFalse(outbox.markFailed(id, TerminalFailure.PostData))
  }

  @Test
  fun markFailedFromSending() = runBlocking<Unit> {
    seed.sending("info@restaurant.ch")
    val id = seed.mail("info@restaurant.ch").id
    assertTrue(outbox.markFailed(id, TerminalFailure.PostData))
    val mail = seed.mail("info@restaurant.ch")
    assertEquals("failed", mail.status)
    assertEquals("post_data", mail.failure_kind)
    assertEquals(1L, mail.attempts)
    assertFalse(outbox.markSent(id))
  }

  @Test
  fun retryRevertAndSendLifecycle() = runBlocking<Unit> {
    seed.queued("info@restaurant.ch")
    val id = seed.mail("info@restaurant.ch").id
    assertEquals(listOf(id), due())

    // A transport pause returns the row to the queue without consuming an attempt, a cap slot or the throttle.
    assertTrue(outbox.claim(id))
    assertTrue(outbox.revertToQueued(id))
    assertFalse(outbox.revertToQueued(id))
    seed.mail("info@restaurant.ch").let {
      assertEquals(0L, it.attempts)
      assertNull(it.last_attempt_at)
    }
    assertEquals(listOf(id), due())

    // A retry consumes an attempt and the row is not due before nextAttemptAt.
    assertTrue(outbox.claim(id))
    val nextAttemptAt = clock.millis() + Duration.ofMinutes(5).toMillis()
    assertTrue(outbox.markRetry(id, nextAttemptAt))
    val retried = seed.mail("info@restaurant.ch")
    assertEquals("queued", retried.status)
    assertEquals(1L, retried.attempts)
    assertEquals(nextAttemptAt, retried.next_attempt_at)
    assertTrue(due().isEmpty())
    clock.advance(Duration.ofMinutes(5))
    assertEquals(listOf(id), due())

    assertTrue(outbox.claim(id))
    assertTrue(outbox.markSent(id))
    assertFalse(outbox.markSent(id))
    val sent = seed.mail("info@restaurant.ch")
    assertEquals("sent", sent.status)
    assertEquals(clock.millis(), sent.sent_at)
    assertEquals(1L, repo.countSent())
    assertTrue(due().isEmpty())
  }

  @Test
  fun countSendCapSinceCountsOnlyAttemptsThatMayHaveReachedData() = runBlocking<Unit> {
    val ids = (1..7).map { i ->
      seed.sending("r$i@restaurant.ch")
      seed.mail("r$i@restaurant.ch").id
    }
    // Counted: sent, sending, failed/post_data, failed/interrupted.
    assertTrue(outbox.markSent(ids[0]))
    // ids[1] stays sending.
    assertTrue(outbox.markFailed(ids[2], TerminalFailure.PostData))
    // Not counted: pre-DATA failures, internal failures, rows back in the queue.
    assertTrue(outbox.markFailed(ids[3], TerminalFailure.PreDataPermanent))
    assertTrue(outbox.markFailed(ids[4], TerminalFailure.RetryExhausted))
    assertTrue(outbox.markFailed(ids[5], TerminalFailure.Internal))
    assertTrue(outbox.revertToQueued(ids[6]))

    val dayStart = RecipientRepository.utcDayStart(clock.millis())
    assertEquals(3L, outbox.countSendCapSince(dayStart, restaurant))
    assertEquals(1L, outbox.failInterrupted())
    assertEquals(3L, outbox.countSendCapSince(dayStart, restaurant))
    assertEquals("interrupted", seed.mail("r2@restaurant.ch").failure_kind)
    // An attempt before `since` is not counted, nor is another kind.
    assertEquals(0L, outbox.countSendCapSince(clock.millis() + 1, restaurant))
    assertEquals(0L, outbox.countSendCapSince(dayStart, setOf(MailKind.Confirm, MailKind.Notify)))
  }

  @Test
  fun failInterruptedFailsOnlySendingRows() = runBlocking<Unit> {
    seed.sending("a@restaurant.ch")
    seed.queued("b@restaurant.ch")
    assertEquals(1L, outbox.failInterrupted())
    val a = seed.mail("a@restaurant.ch")
    assertEquals("failed", a.status)
    assertEquals("interrupted", a.failure_kind)
    assertEquals("queued", seed.mail("b@restaurant.ch").status)
    assertEquals(0L, outbox.failInterrupted())
  }

  @Test
  fun callsAfterCloseThrowDatabaseClosedException() = runBlocking<Unit> {
    db.close()
    assertFailsWith<DatabaseClosedException> { outbox.claim(1) }
    assertFailsWith<DatabaseClosedException> { outbox.failInterrupted() }
    assertFailsWith<DatabaseClosedException> { outbox.selectDueRestaurant(10) }
  }

  // --- throttle, per-restaurant cap, fairness ------------------------------------------------

  @Test
  fun oneRestaurantGetsOneMailPerMinuteOldestFirst() = runBlocking<Unit> {
    seed.queued("info@a.ch")
    val first = seed.mail("info@a.ch").id
    val second = checkNotNull(anotherRequest("info@a.ch"))
    // At most one row per restaurant, its oldest.
    assertEquals(listOf(first), due())
    assertTrue(outbox.claim(first))
    // A mail sending: the restaurant is left out, and a claim of its other row is refused.
    assertTrue(due().isEmpty())
    assertFalse(outbox.claim(second))
    assertTrue(outbox.markSent(first))

    clock.advance(Duration.ofSeconds(59))
    assertTrue(due().isEmpty())
    assertFalse(outbox.claim(second))
    clock.advance(Duration.ofSeconds(1))
    assertEquals(listOf(second), due())
    assertTrue(outbox.claim(second))
  }

  @Test
  fun aBusyRestaurantDoesNotDelayAnother() = runBlocking<Unit> {
    seed.queued("info@a.ch")
    repeat(9) { anotherRequest("info@a.ch") }
    seed.queued("info@b.ch")
    val dueRows = outbox.selectDueRestaurant(2)
    assertEquals(listOf("info@a.ch", "info@b.ch"), dueRows.map { it.address })
  }

  @Test
  fun perRestaurantDailyCapCountsAttemptsSinceUtcMidnight() = runBlocking<Unit> {
    outbox = outbox(dailyCap = 2)
    seed.queued("info@a.ch")
    repeat(3) { anotherRequest("info@a.ch") }
    repeat(2) {
      val id = due().single()
      assertTrue(outbox.claim(id) && outbox.markSent(id))
      clock.advance(Duration.ofMinutes(1))
    }
    assertTrue(due().isEmpty(), "cap of 2 reached")
    val third = outbox.restaurantMails(seed.recipient("info@a.ch").id)[2].id
    assertFalse(outbox.claim(third))

    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    assertEquals(listOf(third), due())
  }

  @Test
  fun dailyCapZeroMeansNoCap() = runBlocking<Unit> {
    outbox = outbox(dailyCap = 0)
    seed.queued("info@a.ch")
    repeat(11) { anotherRequest("info@a.ch") }
    repeat(12) {
      val id = due().single()
      assertTrue(outbox.claim(id) && outbox.markSent(id))
      clock.advance(Duration.ofMinutes(1))
    }
    assertTrue(due().isEmpty())
    assertEquals(12, outbox.restaurantMails(seed.recipient("info@a.ch").id).count { it.status == "sent" })
  }

  // --- stop on answer and on pre_data_permanent ----------------------------------------------

  /** A sent restaurant mail plus one more queued for a further request; returns the recipient and the queued mail id. */
  private suspend fun sentAndQueued(address: String): Pair<com.plantplate.db.Recipient, Long> {
    val row = seed.sent(address, business = Business("node/1", "A", null, null))
    clock.advance(Duration.ofMinutes(1))
    return row to checkNotNull(anotherRequest(address))
  }

  private fun execute(sql: String) = db.driver.execute(null, sql, 0)

  @Test
  fun aPendingOrRejectedSubmissionStopsNoMail() = runBlocking<Unit> {
    val (row, queued) = sentAndQueued("info@a.ch")
    assertTrue(submissions.submit(row.upload_token, "https://a.ch/menu", null))
    assertEquals(listOf(queued), due())
    assertEquals(0L, outbox.skipStopped())
    assertTrue(submissions.reject(submissions.listPending(1).single()))
    assertEquals(0L, outbox.skipStopped())
    assertTrue(outbox.claim(queued) && outbox.markSent(queued))
    clock.advance(Duration.ofMinutes(1))
    assertTrue(anotherRequest("info@a.ch") != null, "a further request is still mailed")
  }

  @Test
  fun anApprovedSubmissionStopsQueuedAndFutureMails() = runBlocking<Unit> {
    val (row, queued) = sentAndQueued("info@a.ch")
    assertTrue(submissions.submit(row.upload_token, "https://a.ch/menu", null))
    assertTrue(submissions.approve(submissions.listPending(1).single()))

    // Neither selected nor claimable; skipStopped then skips the row, and no new mail is enqueued.
    assertTrue(due().isEmpty())
    assertFalse(outbox.claim(queued))
    assertEquals(1L, outbox.skipStopped())
    assertEquals("skipped", outbox.restaurantMails(row.id).last().status)
    assertEquals(0L, outbox.skipStopped())
    assertNull(anotherRequest("info@a.ch"))
  }

  @Test
  fun anOptOutStopsQueuedAndFutureMailsWithoutASubmission() = runBlocking<Unit> {
    val (row, queued) = sentAndQueued("info@a.ch")
    assertTrue(repo.optOut(row.upload_token))
    assertFalse(repo.optOut(row.upload_token), "a repeat changes nothing")
    assertTrue(due().isEmpty())
    assertFalse(outbox.claim(queued))
    assertEquals(1L, outbox.skipStopped())
    assertNull(anotherRequest("info@a.ch"))
  }

  /** A restaurant mailed under the old text (old_promise_at, migration B7) is stopped by any submission. */
  @Test
  fun anOldPromiseRecipientIsStoppedByAnySubmissionAlsoAfterTheUpgrade() = runBlocking<Unit> {
    val (row, queued) = sentAndQueued("info@a.ch")
    execute("UPDATE recipient SET old_promise_at = 1 WHERE id = ${row.id}")
    assertEquals(listOf(queued), due(), "no submission yet: still mailed")
    assertTrue(submissions.submit(row.upload_token, null, "a note", photo = PROOF_PHOTO))
    assertTrue(due().isEmpty())
    assertFalse(outbox.claim(queued))
    assertEquals(1L, outbox.skipStopped())
    assertTrue(submissions.reject(submissions.listPending(1).single()))
    assertNull(anotherRequest("info@a.ch"), "a rejected submission still stops it")
  }

  @Test
  fun aPreDataPermanentRestaurantMailStopsTheRestaurant() = runBlocking<Unit> {
    seed.failed("info@a.ch", TerminalFailure.PreDataPermanent)
    clock.advance(Duration.ofMinutes(1))
    assertNull(anotherRequest("info@a.ch"), "no new restaurant mail")
    assertTrue(due().isEmpty())
  }

  @Test
  fun outboxRowToStringHoldsNoAddressOrToken() = runBlocking<Unit> {
    seed.queued("zq8@restaurant.ch")
    val row = outbox.selectDueRestaurant(1).single()
    val text = row.toString()
    for (secret in listOf("zq8", "restaurant.ch", checkNotNull(row.uploadToken), checkNotNull(row.pixelToken))) assertFalse(secret in text, text)
  }
}
