package com.plantplate.outreach

import com.plantplate.support.testRequests
import com.plantplate.db.Database
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Submissions at the SQL level: the uploadable rule, one row per recipient (replaced until approved), decisions from `pending` in the named revision, photo expiry. */
class SubmissionRepositoryTest {
  private val dir = Files.createTempDirectory("plant-plate-submission").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val db = Database.open(path)
  private val repo = RecipientRepository(db, clock)
  private val outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
  private val seed = Seed(repo, outbox, testRequests(db, clock))
  private val submissions = SubmissionRepository(db, clock)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun business(named: Boolean) = if (named) Business("node/1", "Hiltl", "Zürich", "https://hiltl.ch/") else null

  private suspend fun queue(address: String, named: Boolean = true) = seed.queued(address, business = business(named))

  private suspend fun sent(address: String, named: Boolean = true) = seed.sent(address, business = business(named))

  private suspend fun failed(address: String, kind: TerminalFailure) = seed.failed(address, kind, business = business(true))

  private suspend fun tokenOf(address: String): String = assertNotNull(repo.findByAddress(address)).upload_token

  private fun submissionCount(): Long = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
    c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM submission").use { rs -> rs.getLong(1) } }
  }

  @Test
  fun onlyNamedRowsWhoseMailMayHaveBeenDeliveredAreUploadable() = runBlocking<Unit> {
    sent("sent@a.ch")
    failed("postdata@a.ch", TerminalFailure.PostData)
    seed.sending("interrupted@a.ch", business = business(true))
    outbox.failInterrupted()
    queue("queued@a.ch")
    seed.sending("sending@a.ch", business = business(true))
    failed("exhausted@a.ch", TerminalFailure.RetryExhausted)
    failed("permanent@a.ch", TerminalFailure.PreDataPermanent)
    failed("internal@a.ch", TerminalFailure.Internal)
    sent("nameless@a.ch", named = false)

    val accepted = listOf("sent@a.ch", "postdata@a.ch", "interrupted@a.ch")
    val refused = listOf("queued@a.ch", "sending@a.ch", "exhausted@a.ch", "permanent@a.ch", "internal@a.ch", "nameless@a.ch")
    for (address in accepted) {
      val found = assertNotNull(submissions.findUploadable(tokenOf(address)), address)
      assertEquals(Uploadable(assertNotNull(repo.findByAddress(address)).id, "Hiltl"), found)
    }
    for (address in refused) assertNull(submissions.findUploadable(tokenOf(address)), address)
    assertNull(submissions.findUploadable("AAAAAAAAAAAAAAAAAAAAAA"))
    assertEquals(0L, submissionCount(), "findUploadable never writes")

    for (address in refused) assertFalse(submissions.submit(tokenOf(address), null, null), address)
    assertFalse(submissions.submit("AAAAAAAAAAAAAAAAAAAAAA", null, null))
    assertEquals(0L, submissionCount())
    for (address in accepted) assertTrue(submissions.submit(tokenOf(address), null, null), address)
    assertEquals(3L, submissionCount())
  }

  /** A pending answer is replaced by the next upload (revision + 1), and so is a rejected one; an approved one is final. */
  @Test
  fun aPendingOrRejectedAnswerIsReplacedAndAnApprovedOneIsFinal() = runBlocking<Unit> {
    sent("sent@a.ch")
    val token = tokenOf("sent@a.ch")
    val id = assertNotNull(repo.findByAddress("sent@a.ch")).id
    assertTrue(submissions.submit(token, "https://hiltl.ch/menu", "Zq8note", photo = byteArrayOf(9)))
    assertEquals(Uploadable(id, "Hiltl", "pending", 0), submissions.findUploadable(token))
    var pending = submissions.listPending(50).single()
    assertEquals(
      PendingSubmission(pending.id, "Hiltl", "Zürich", "https://hiltl.ch/", "https://hiltl.ch/menu", "Zq8note", clock.millis(), true, 0),
      pending,
    )
    assertContentEquals(byteArrayOf(9), submissions.pendingPhoto(pending.id))

    clock.advance(Duration.ofMinutes(1))
    assertTrue(submissions.submit(token, null, null, photo = byteArrayOf(7)))
    assertEquals(1L, submissionCount(), "one row per recipient")
    pending = submissions.listPending(50).single()
    assertEquals(listOf<Any?>(null, null, true, 1L), listOf(pending.menuUrl, pending.note, pending.hasPhoto, pending.revision))
    assertContentEquals(byteArrayOf(7), submissions.pendingPhoto(pending.id, revision = 1))
    assertNull(submissions.pendingPhoto(pending.id, revision = 0), "the replaced revision's photo is gone")
    // A decision naming the old revision changes nothing.
    assertFalse(submissions.reject(pending.id, revision = 0))
    assertTrue(submissions.reject(pending.id, revision = 1))
    assertNull(submissions.pendingPhoto(pending.id), "the decision deletes the photo")
    assertEquals(Uploadable(id, "Hiltl", "rejected", 1), submissions.findUploadable(token))

    clock.advance(Duration.ofMinutes(1))
    assertTrue(submissions.submit(token, "https://hiltl.ch/menu2", null))
    pending = submissions.listPending(50).single()
    assertEquals(listOf<Any?>("https://hiltl.ch/menu2", false, 2L), listOf(pending.menuUrl, pending.hasPhoto, pending.revision))
    assertTrue(submissions.approve(pending.id, revision = 2))
    assertNull(submissions.findUploadable(token), "approved: final")
    assertFalse(submissions.submit(token, "https://other.ch/", "other"))
    assertEquals(1L, submissionCount())
  }

  @Test
  fun onlyAPendingSubmissionIsDecided() = runBlocking<Unit> {
    for (address in listOf("a@a.ch", "b@a.ch")) {
      sent(address)
      assertTrue(submissions.submit(tokenOf(address), "https://hiltl.ch/menu", null))
    }
    val (first, second) = submissions.listPending(50).map { it.id }
    assertTrue(submissions.approve(first, 0))
    assertFalse(submissions.approve(first, 0))
    assertFalse(submissions.reject(first, 0))
    assertEquals(listOf(second), submissions.listPending(50).map { it.id })
    assertTrue(submissions.reject(second, 0))
    assertFalse(submissions.approve(second, 0))
    assertFalse(submissions.approve(9999, 0))
    assertEquals(emptyList(), submissions.listPending(50))
    // An approved submission closes its token; a rejected one may submit again.
    assertNull(submissions.findUploadable(tokenOf("a@a.ch")))
    assertFalse(submissions.submit(tokenOf("a@a.ch"), null, null))
    assertEquals("rejected", assertNotNull(submissions.findUploadable(tokenOf("b@a.ch"))).status)
  }

  /** An approval needs a proof still there: not a note alone, not a photo that expired. */
  @Test
  fun aSubmissionWithoutAProofLeftCannotBeApproved() = runBlocking<Unit> {
    val retained = SubmissionRepository(db, clock, Duration.ofDays(2))
    for (address in listOf("note@a.ch", "photo@a.ch")) sent(address)
    assertTrue(retained.submit(tokenOf("note@a.ch"), null, "only a note"))
    assertTrue(retained.submit(tokenOf("photo@a.ch"), null, null, photo = byteArrayOf(1)))
    clock.advance(Duration.ofDays(2).plusMillis(1))
    assertEquals(1L, retained.expirePhotos())
    for (pending in retained.listPending(50)) {
      assertFalse(pending.hasProof)
      assertFalse(retained.approve(pending.id, pending.revision), "no proof left")
      assertTrue(retained.reject(pending.id, pending.revision), "a rejection stays possible")
    }
  }

  @Test
  fun onlyPhotosPendingPastTheRetentionExpire() = runBlocking<Unit> {
    val retained = SubmissionRepository(db, clock, Duration.ofDays(2))
    for (address in listOf("old@a.ch", "new@a.ch", "decided@a.ch")) sent(address)
    assertTrue(retained.submit(tokenOf("old@a.ch"), null, null, photo = byteArrayOf(1)))
    assertTrue(retained.submit(tokenOf("decided@a.ch"), null, null, photo = byteArrayOf(2)))
    assertTrue(retained.reject(retained.listPending(50)[1].id, 0), "decided: the decision already deleted its photo")
    clock.advance(Duration.ofDays(2).plusMillis(1))
    assertTrue(retained.submit(tokenOf("new@a.ch"), null, null, photo = byteArrayOf(3)))
    assertEquals(1L, retained.expirePhotos())
    assertEquals(0L, retained.expirePhotos())
    assertEquals(listOf(false, true), retained.listPending(50).map { it.hasPhoto }, "old expired, new kept")
  }

  @Test
  fun toStringsHoldNoField() {
    val texts = listOf(
      Uploadable(1, "Zq8Name").toString(),
      PendingSubmission(1, "Zq8Name", "Zq8stadt", "https://zq8.ch/", "https://zq8.ch/menu", "Zq8note", 1).toString(),
    )
    for (text in texts) for (field in listOf("Zq8", "zq8")) assertFalse(field in text, text)
  }
}
