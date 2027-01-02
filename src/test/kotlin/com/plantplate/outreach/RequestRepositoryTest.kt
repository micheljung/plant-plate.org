package com.plantplate.outreach

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.support.testRequests
import com.plantplate.config.Secret
import com.plantplate.db.Database
import com.plantplate.db.Outbox
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.TEST_VISITOR_DATA_KEY
import com.plantplate.support.TEST_VISITOR_HASH_KEY
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import com.plantplate.support.visitor
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Step 3 of the per-visitor plan: the visitor request backend, its caps, dedupe, wipes and notifications. */
class RequestRepositoryTest {
  private val dir = Files.createTempDirectory("plant-plate-requests").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val db = Database.open(path)
  private val crypto = VisitorCrypto(Secret(TEST_VISITOR_DATA_KEY), Secret(TEST_VISITOR_HASH_KEY))
  private val outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
  private val repo = RecipientRepository(db, clock)
  private val seed = Seed(repo, outbox, testRequests(db, clock))
  private val submissions = SubmissionRepository(db, clock)

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  private fun requests(
    dailyQueueCap: Int = 100,
    adminQueueReserve: Int = 0,
    visitorMailDailyCap: Int = 200,
    maxUnconfirmed: Int = 3,
  ) = RequestRepository(
    db, clock, crypto, dailyQueueCap = dailyQueueCap, adminQueueReserve = adminQueueReserve,
    visitorMailDailyCap = visitorMailDailyCap, maxUnconfirmedPerAddress = maxUnconfirmed,
  )

  private fun count(sql: String): Long = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
    c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
  }

  private fun execute(sql: String) {
    DriverManager.getConnection("jdbc:sqlite:$path").use { c -> c.createStatement().use { it.execute(sql) } }
  }

  private fun requestId(token: String): Long =
    count("SELECT id FROM request WHERE confirm_hash = '${RequestRepository.confirmHash(token)}'")

  private suspend fun mail(requestId: Long, kind: MailKind): Outbox? =
    outbox.mailsOfRequest(requestId).singleOrNull { it.kind == kind.dbValue }

  private suspend fun send(id: Long) = assertTrue(outbox.claim(id) && outbox.markSent(id))

  private suspend fun sendConfirm(requestId: Long) = send(assertNotNull(mail(requestId, MailKind.Confirm)).id)

  private suspend fun RequestRepository.emailEnc(requestId: Long): String? = assertNotNull(find(requestId)).emailEnc

  @Test
  fun intakeStoresOneUnconfirmedRequestAndOneConfirmMailThenAConfirmQueuesExactlyOneRestaurantMail() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("Zq9.Visitor+tag@Mailbox.ch", "info@a.ch", reply = true, notify = true))
    val id = requestId(token)
    val row = assertNotNull(requests.find(id))
    assertNull(row.confirmedAt)
    assertNull(row.recipientId)
    assertNotNull(row.visitorHash)
    assertNotNull(row.rateHash)
    assertEquals("zq9.visitor+tag@mailbox.ch", crypto.decrypt(assertNotNull(row.emailEnc), RequestRepository.emailAad(row.visitorHash)))
    assertEquals(token, crypto.decrypt(assertNotNull(row.confirmTokenEnc), RequestRepository.confirmAad(RequestRepository.confirmHash(token))))
    assertEquals(listOf("confirm"), outbox.mailsOfRequest(id).map { it.kind })
    assertNull(repo.findByAddress("info@a.ch"), "no recipient before the confirm")
    assertFalse(requests.enqueueConfirmMail(id), "the confirm mail is enqueued once")

    val first = requests.confirmAndComplete(token)
    assertEquals(ConfirmResult.Confirmed, first.result)
    val confirmed = assertNotNull(requests.find(id))
    assertNotNull(confirmed.confirmedAt)
    assertNull(confirmed.rateHash, "rate_hash is nulled at confirm")
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    assertEquals(recipient.id, confirmed.recipientId)
    assertEquals("A", recipient.business_name)
    assertEquals(listOf("confirm", "restaurant"), outbox.mailsOfRequest(id).map { it.kind })

    // A repeat POST re-runs the idempotent follow-ups and inserts nothing.
    val second = requests.confirmAndComplete(token)
    assertEquals(ConfirmResult.AlreadyConfirmed, second.result)
    assertEquals(id, second.requestId)
    assertEquals(1, outbox.restaurantMails(recipient.id).size)
    assertEquals(1, requests.countRequests(recipient.id))
    assertEquals(1, requests.countRequestsByAddress("info@a.ch"))
  }

  @Test
  fun intakeIsCappedByVisitorMailDailyCapAndConfirmedRowsStillCount() = runBlocking<Unit> {
    val requests = requests(visitorMailDailyCap = 2)
    val token = assertNotNull(requests.intake("one@mailbox.ch", "info@a.ch"))
    requests.confirmAndComplete(token)
    assertNotNull(requests.intake("two@mailbox.ch", "info@a.ch"))
    assertIs<IntakeResult.CapReached>(
      requests.createUnconfirmed(visitor("three@mailbox.ch"), "info@a.ch", "de", "en", null, false, false),
    )
    // Admin and legacy requests never count toward the visitor cap.
    assertEquals(QueueResult.Queued, requests.createAdmin("info@b.ch", "de"))
    clock.advance(Duration.ofDays(1))
    assertNotNull(requests.intake("three@mailbox.ch", "info@a.ch"))
  }

  @Test
  fun thePerAddressLimitCountsCanonicalVariantsTogetherAndAnswersNeutrally() = runBlocking<Unit> {
    val requests = requests(maxUnconfirmed = 3)
    assertNotNull(requests.intake("a.b.c@gmail.com", "info@a.ch"))
    assertNotNull(requests.intake("abc+x@googlemail.com", "info@b.ch"))
    assertNotNull(requests.intake("ABC@GoogleMail.com", "info@c.ch"))
    assertEquals(IntakeResult.Refused, requests.createUnconfirmed(visitor("a.bc+y@gmail.com"), "info@d.ch", "de", "en", null, false, false))
    assertNotNull(requests.intake("other@mailbox.ch", "info@d.ch"), "another address is not limited")
    // Expired requests no longer count.
    clock.advance(Duration.ofHours(24))
    assertNotNull(requests.intake("abc@gmail.com", "info@d.ch"))
  }

  @Test
  fun theSameVisitorConfirmingTheSameRestaurantTwiceGivesOneRestaurantMail() = runBlocking<Unit> {
    val requests = requests()
    val first = assertNotNull(requests.intake("a.b.c@gmail.com", "info@a.ch"))
    val second = assertNotNull(requests.intake("ABC+x@GoogleMail.com", "info@a.ch"))
    assertEquals(requests.find(requestId(first))!!.visitorHash, requests.find(requestId(second))!!.visitorHash)

    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(first).result)
    assertEquals(ConfirmResult.Duplicate, requests.confirmAndComplete(second).result)
    assertNull(requests.find(requestId(second))!!.confirmedAt, "a duplicate stays unconfirmed")
    // A later intake of the same visitor for the same restaurant is refused like every other outcome.
    assertEquals(IntakeResult.Refused, requests.createUnconfirmed(visitor("abc@gmail.com"), "info@a.ch", "de", "en", null, false, false))
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    assertEquals(1, outbox.restaurantMails(recipient.id).size)
    assertEquals(1, requests.countRequests(recipient.id))
    // Another restaurant is another request.
    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(assertNotNull(requests.intake("abc@gmail.com", "info@b.ch"))).result)
  }

  @Test
  fun aConcurrentConfirmOfTheSameVisitorLosingOnTheUniqueIndexIsADuplicate() = runBlocking<Unit> {
    val requests = requests()
    val first = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    val second = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    val a = requestId(first)
    val b = requestId(second)
    // The race made deterministic: while the confirm of b runs (its NOT EXISTS already evaluated), a
    // racing confirm of a commits first.
    execute(
      "CREATE TRIGGER race BEFORE UPDATE OF confirmed_at ON request WHEN NEW.id = $b " +
        "BEGIN UPDATE request SET confirmed_at = 1 WHERE id = $a; END",
    )
    val outcome = requests.confirm(second)
    assertEquals(ConfirmResult.Duplicate, outcome.result)
    assertNull(outcome.requestId)
    execute("DROP TRIGGER race")
    // The failed statement is rolled back as a whole (the simulated racing confirm with it).
    assertNull(requests.find(b)!!.confirmedAt)
    assertEquals(ConfirmResult.Confirmed, requests.confirm(first).result)
    assertEquals(ConfirmResult.Duplicate, requests.confirm(second).result)
  }

  @Test
  fun confirmAndCreateAdminCountOnlyConfirmedRequestsAgainstTheDailyQueueCap() = runBlocking<Unit> {
    val requests = requests(dailyQueueCap = 3, adminQueueReserve = 1)
    // Unconfirmed requests never consume the queue cap.
    val tokens = (1..5).map { assertNotNull(requests.intake("v$it@mailbox.ch", "info@v$it.ch")) }
    assertEquals(QueueResult.Queued, requests.createAdmin("info@a.ch", "de"))
    assertEquals(QueueResult.Queued, requests.createAdmin("info@b.ch", "de"))
    assertEquals(QueueResult.QueueCapReached, requests.createAdmin("info@c.ch", "de"), "admin stops at cap - reserve")
    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(tokens[0]).result, "the reserve is the visitors'")
    val full = requests.confirmAndComplete(tokens[1])
    assertEquals(ConfirmResult.CapReached, full.result)
    assertNull(requests.find(requestId(tokens[1]))!!.confirmedAt)
    assertEquals(3, requests.countConfirmedSince(RecipientRepository.utcDayStart(clock.millis())))
    // The token stays valid until its TTL: the next UTC day it confirms.
    clock.advance(Duration.ofHours(14))
    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(tokens[1]).result)
  }

  @Test
  fun createAdminIsBlockedByAKnownRestaurantButNotByAnUnconfirmedRequest() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    assertEquals(QueueResult.Queued, requests.createAdmin("info@a.ch", "de"), "an unconfirmed request may expire")
    assertEquals(QueueResult.AlreadyContacted, requests.createAdmin("info@a.ch", "en"))
    // A confirmed request without its recipient yet (a crash after the confirm) also blocks.
    val other = assertNotNull(requests.intake("v@mailbox.ch", "info@b.ch"))
    assertEquals(ConfirmResult.Confirmed, requests.confirm(other).result)
    assertEquals(QueueResult.AlreadyContacted, requests.createAdmin("info@b.ch", "de"))
    // The admin row counts 0; the visitor confirm racing it adds its own mail and count (OQ 19).
    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(token).result)
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    assertEquals(2, outbox.restaurantMails(recipient.id).size)
    assertEquals(1, requests.countRequests(recipient.id))
  }

  @Test
  fun aVisitorConfirmNamesANamelessAdminRecipientAndTheUploadFormOpens() = runBlocking<Unit> {
    val requests = requests()
    assertEquals(QueueResult.Queued, requests.createAdmin("info@a.ch", "de"))
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    assertNull(recipient.business_name)
    send(outbox.restaurantMails(recipient.id).single().id)
    assertNull(submissions.findUploadable(recipient.upload_token), "nameless: no form")

    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", business = Business("node/9", "Nine", "Thun", "https://nine.ch/")))
    assertEquals(ConfirmResult.Confirmed, requests.confirmAndComplete(token).result)
    val named = assertNotNull(repo.findByAddress("info@a.ch"))
    assertEquals(listOf("node/9", "Nine", "Thun", "https://nine.ch/"), listOf(named.osm_ref, named.business_name, named.business_city, named.business_website))
    assertEquals(recipient.upload_token, named.upload_token, "same restaurant, same token")
    assertNotNull(submissions.findUploadable(named.upload_token))

    // A later visitor's business never overwrites it.
    val later = assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch", business = Business("node/10", "Ten", null, null)))
    requests.confirmAndComplete(later)
    assertEquals("Nine", repo.findByAddress("info@a.ch")!!.business_name)
    // The count reads the request rows: the admin request counts 0 although the recipient is named now.
    assertEquals(2, requests.countRequests(named.id))
  }

  @Test
  fun expiredUnconfirmedRequestsArePurgedWithTheirMails() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    clock.advance(Duration.ofHours(23))
    assertEquals(0, requests.purgeExpired())
    clock.advance(Duration.ofHours(1))
    assertEquals(ConfirmResult.Expired, requests.confirm(token).result, "expired before the purge")
    assertEquals(1, requests.purgeExpired())
    assertEquals(0L, count("SELECT count(*) FROM request"))
    assertEquals(0L, count("SELECT count(*) FROM outbox"))
    assertEquals(ConfirmResult.Expired, requests.confirm(token).result)
    assertEquals(ConfirmResult.Expired, requests.confirm("unknown").result)
  }

  @Test
  fun reconcileUnconfirmedAddsAMissingConfirmMailOnce() = runBlocking<Unit> {
    val requests = requests()
    val created = requests.createUnconfirmed(visitor("v@mailbox.ch"), "info@a.ch", "de", "en", null, false, false)
    val id = (created as IntakeResult.Created).requestId
    assertEquals(1, requests.reconcileUnconfirmed())
    assertEquals(0, requests.reconcileUnconfirmed())
    assertEquals(listOf("confirm"), outbox.mailsOfRequest(id).map { it.kind })
  }

  @Test
  fun withoutConsentsTheAddressIsWipedOnceTheConfirmMailIsDone() = runBlocking<Unit> {
    val requests = requests()
    val id = requestId(assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch")))
    assertEquals(0, requests.wipeDone())
    assertEquals(0, requests.wipeConfirmTokens())
    sendConfirm(id)
    assertEquals(1, requests.wipeConfirmTokens())
    assertNull(requests.find(id)!!.confirmTokenEnc)
    assertEquals(1, requests.wipeDone())
    assertNull(requests.emailEnc(id))
    assertNotNull(requests.find(id)!!.visitorHash, "the hash stays for dedupe and the count")
  }

  @Test
  fun replyConsentKeepsTheAddressUntilTheRestaurantMailIsTerminal() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", reply = true))
    val id = requestId(token)
    sendConfirm(id)
    assertEquals(0, requests.wipeDone(), "unconfirmed: a Reply-To may still be needed")
    requests.confirmAndComplete(token)
    assertEquals(0, requests.wipeDone(), "restaurant mail queued")
    send(assertNotNull(mail(id, MailKind.Restaurant)).id)
    assertEquals(1, requests.wipeDone())
    assertNull(requests.emailEnc(id))
  }

  @Test
  fun aPreDataPermanentFailureWipesTheReplyToAddressOfARequestThatGetsNoMail() = runBlocking<Unit> {
    val requests = requests()
    val firstToken = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    requests.confirmAndComplete(firstToken)
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    val first = outbox.restaurantMails(recipient.id).single().id
    assertTrue(outbox.claim(first))
    assertTrue(outbox.markFailed(first, TerminalFailure.PreDataPermanent))

    val token = assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch", reply = true))
    val id = requestId(token)
    sendConfirm(id)
    requests.confirmAndComplete(token)
    assertNull(mail(id, MailKind.Restaurant), "no restaurant mail after pre_data_permanent")
    requests.wipeDone()
    assertNull(requests.emailEnc(id))
    assertEquals(2, requests.countRequests(recipient.id), "counting continues")
  }

  @Test
  fun anApprovalWipesTheReplyToAddressOfARequestThatGetsNoMail() = runBlocking<Unit> {
    val requests = requests()
    requests.confirmAndComplete(assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch")))
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    send(outbox.restaurantMails(recipient.id).single().id)
    assertTrue(submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(submissions.approve(submissions.listPending(1).single()))

    val token = assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch", reply = true))
    val id = requestId(token)
    sendConfirm(id)
    requests.confirmAndComplete(token)
    assertNull(mail(id, MailKind.Restaurant))
    requests.wipeDone()
    assertNull(requests.emailEnc(id))
  }

  /** A pending proof stops no mail, so a Reply-To address waits for its restaurant mail. */
  @Test
  fun aPendingSubmissionKeepsTheReplyToAddressForItsMail() = runBlocking<Unit> {
    val requests = requests()
    requests.confirmAndComplete(assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch")))
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    send(outbox.restaurantMails(recipient.id).single().id)
    assertTrue(submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))

    val token = assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch", reply = true))
    val id = requestId(token)
    sendConfirm(id)
    requests.confirmAndComplete(token)
    assertNotNull(mail(id, MailKind.Restaurant))
    requests.wipeDone()
    assertNotNull(requests.emailEnc(id))
  }

  @Test
  fun notifyConsentKeepsTheAddressUntilTheNotifyMailIsTerminalOrTheRestaurantIsDelisted() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", notify = true))
    val id = requestId(token)
    sendConfirm(id)
    requests.confirmAndComplete(token)
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    send(outbox.restaurantMails(recipient.id).single().id)
    assertEquals(0, requests.wipeDone())

    assertTrue(submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(submissions.approve(submissions.listPending(10).single()))
    assertEquals(1, requests.enqueueNotifications())
    assertEquals(0, requests.enqueueNotifications(), "idempotent")
    assertEquals(0, requests.wipeDone(), "notify mail queued")
    send(assertNotNull(mail(id, MailKind.Notify)).id)
    assertEquals(1, requests.wipeDone())
    assertNull(requests.emailEnc(id))
    assertEquals(0, requests.enqueueNotifications(), "one notify mail per request")

    // A second consenting visitor of a restaurant that is delisted before any notify mail.
    val other = assertNotNull(requests.intake("w@mailbox.ch", "info@b.ch", notify = true))
    val otherId = requestId(other)
    sendConfirm(otherId)
    requests.confirmAndComplete(other)
    assertEquals(0, requests.wipeDone())
    assertTrue(repo.delist(assertNotNull(repo.findByAddress("info@b.ch")).id))
    assertEquals(1, requests.wipeDone())
    assertNull(requests.emailEnc(otherId))
  }

  @Test
  fun enqueueNotificationsNeedsASentRestaurantMailAConfirmedRequestAndAName() = runBlocking<Unit> {
    val requests = requests()
    // An approved upload after a failed post_data mail: listed in the catalogue, but never `sent`.
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", notify = true))
    requests.confirmAndComplete(token)
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    val first = outbox.restaurantMails(recipient.id).single().id
    assertTrue(outbox.claim(first))
    assertTrue(outbox.markFailed(first, TerminalFailure.PostData))
    assertTrue(submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(submissions.approve(submissions.listPending(10).single()))
    // An unconfirmed consenting request of the same restaurant.
    assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch", notify = true))
    assertEquals(0, requests.enqueueNotifications())

    // Once a restaurant mail of the restaurant is sent, the confirmed request is notified; the unconfirmed one is not.
    execute("UPDATE outbox SET status = 'sent', sent_at = 1 WHERE id = $first")
    assertEquals(1, requests.enqueueNotifications())
    assertEquals(1L, count("SELECT count(*) FROM outbox WHERE kind = 'notify'"))
  }

  @Test
  fun skipNotifyDelistedSkipsOnlyQueuedNotifyMailsOfDelistedRestaurants() = runBlocking<Unit> {
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", notify = true))
    requests.confirmAndComplete(token)
    val recipient = assertNotNull(repo.findByAddress("info@a.ch"))
    send(outbox.restaurantMails(recipient.id).single().id)
    assertTrue(submissions.submit(recipient.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(submissions.approve(submissions.listPending(10).single()))
    assertEquals(1, requests.enqueueNotifications())
    assertEquals(0, requests.skipNotifyDelisted())
    assertTrue(repo.delist(recipient.id))
    assertEquals(1, requests.skipNotifyDelisted())
    assertEquals("skipped", mail(requestId(token), MailKind.Notify)!!.status)
    assertEquals(0, requests.enqueueNotifications(), "a delisted restaurant gets no new notify mail")
  }

  @Test
  fun addressesOlderThanTheRetentionAreWiped() = runBlocking<Unit> {
    val requests = RequestRepository(db, clock, crypto, notifyRetention = Duration.ofDays(30))
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch", notify = true))
    val id = requestId(token)
    requests.confirmAndComplete(token)
    clock.advance(Duration.ofDays(29))
    assertEquals(0, requests.wipeExpiredConsent())
    clock.advance(Duration.ofDays(1))
    assertEquals(1, requests.wipeExpiredConsent())
    assertNull(requests.emailEnc(id))
  }

  @Test
  fun rowTypesPrintNoVisitorData() = runBlocking<Unit> {
    val requests = requests()
    val created = requests.createUnconfirmed(visitor("zq9@mailbox.ch"), "info@a.ch", "de", "en", null, true, true)
    val id = (created as IntakeResult.Created).requestId
    requests.enqueueConfirmMail(id)
    val row = assertNotNull(requests.find(id))
    val visitorRow = outbox.selectDueVisitor(10).single()
    val texts = listOf(created.toString(), row.toString(), visitorRow.toString(), requests.confirm(created.token).toString())
    for (text in texts) {
      for (secret in listOf("zq9", "mailbox.ch", created.token, row.visitorHash!!, row.rateHash!!, row.emailEnc!!, row.confirmTokenEnc!!)) {
        assertFalse(secret in text, text)
      }
    }
  }
}
