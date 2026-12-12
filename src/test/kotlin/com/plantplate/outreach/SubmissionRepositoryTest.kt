package com.plantplate.outreach

import com.plantplate.db.Database
import com.plantplate.support.MutableClock
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Submissions at the SQL level: the uploadable rule, one submission per recipient, decisions from `pending` only. */
class SubmissionRepositoryTest {
  private val dir = Files.createTempDirectory("plant-plate-submission").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val db = Database.open(path)
  private val repo = RecipientRepository(db, clock, 100)
  private val submissions = SubmissionRepository(db, clock)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private suspend fun queue(address: String, named: Boolean = true): Long {
    val business = if (named) Business("node/1", "Hiltl", "Zürich", "https://hiltl.ch/") else null
    assertEquals(SubmitResult.Queued, repo.submit(address, "de", business = business))
    return assertNotNull(repo.findByAddress(address)).id
  }

  private suspend fun tokenOf(address: String): String = assertNotNull(repo.findByAddress(address)).upload_token

  private fun submissionCount(): Long = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
    c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM submission").use { rs -> rs.getLong(1) } }
  }

  @Test
  fun onlyNamedRowsWhoseMailMayHaveBeenDeliveredAreUploadable() = runBlocking<Unit> {
    queue("sent@a.ch").also { repo.claim(it); repo.markSent(it) }
    queue("postdata@a.ch").also { repo.claim(it); repo.markFailed(it, TerminalFailure.PostData) }
    queue("interrupted@a.ch").also { repo.claim(it) }
    repo.failInterrupted()
    queue("queued@a.ch")
    queue("sending@a.ch").also { repo.claim(it) }
    queue("exhausted@a.ch").also { repo.claim(it); repo.markFailed(it, TerminalFailure.RetryExhausted) }
    queue("permanent@a.ch").also { repo.claim(it); repo.markFailed(it, TerminalFailure.PreDataPermanent) }
    queue("internal@a.ch").also { repo.markFailed(it, TerminalFailure.Internal) }
    queue("nameless@a.ch", named = false).also { repo.claim(it); repo.markSent(it) }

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

  @Test
  fun aTokenSubmitsOnce() = runBlocking<Unit> {
    queue("sent@a.ch").also { repo.claim(it); repo.markSent(it) }
    val token = tokenOf("sent@a.ch")
    assertTrue(submissions.submit(token, "https://hiltl.ch/menu", "Zq8note"))
    assertNull(submissions.findUploadable(token), "used")
    clock.advance(Duration.ofMinutes(1))
    assertFalse(submissions.submit(token, "https://other.ch/", "other"))
    assertEquals(1L, submissionCount())
    val pending = submissions.listPending(50).single()
    assertEquals(
      PendingSubmission(pending.id, "Hiltl", "Zürich", "https://hiltl.ch/", "https://hiltl.ch/menu", "Zq8note", clock.millis() - 60_000),
      pending,
    )
  }

  @Test
  fun onlyAPendingSubmissionIsDecided() = runBlocking<Unit> {
    for (address in listOf("a@a.ch", "b@a.ch")) {
      queue(address).also { repo.claim(it); repo.markSent(it) }
      assertTrue(submissions.submit(tokenOf(address), null, null))
    }
    val (first, second) = submissions.listPending(50).map { it.id }
    assertTrue(submissions.approve(first))
    assertFalse(submissions.approve(first))
    assertFalse(submissions.reject(first))
    assertEquals(listOf(second), submissions.listPending(50).map { it.id })
    assertTrue(submissions.reject(second))
    assertFalse(submissions.approve(second))
    assertFalse(submissions.approve(9999))
    assertEquals(emptyList(), submissions.listPending(50))
    // A rejected submission keeps its token used.
    assertNull(submissions.findUploadable(tokenOf("b@a.ch")))
    assertFalse(submissions.submit(tokenOf("b@a.ch"), null, null))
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
