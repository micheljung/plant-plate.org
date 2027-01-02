package com.plantplate.outreach

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.plantplate.mail.FailureKind
import com.plantplate.outreach.template.RestaurantPhrases
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.intake
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.sql.DriverManager
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Step 3: the worker's visitor group (confirm and notify mails), its gates and caps, and the Reply-To. */
class VisitorMailWorkerTest {
  private var t = TestModule("VISITOR_MAIL_ENABLED" to "true")
  private val registry = SimpleMeterRegistry()

  @AfterTest
  fun tearDown() = t.close()

  private fun module(vararg overrides: Pair<String, String>) {
    t.close()
    t = TestModule(*overrides)
  }

  private fun worker() = OutreachWorker(t.outbox, t.mailer, t.config, t.clock, registry)

  /** Requests with the generous default caps, whatever the worker's config says. */
  private fun requests() = RequestRepository(t.db, t.clock, t.config.visitorCrypto())

  private fun execute(sql: String) {
    DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c -> c.createStatement().use { it.execute(sql) } }
  }

  private fun id(token: String): Long = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
    c.createStatement().use { s ->
      s.executeQuery("SELECT id FROM request WHERE confirm_hash = '${RequestRepository.confirmHash(token)}'").use { it.next(); it.getLong(1) }
    }
  }

  private fun counter(name: String, vararg tags: String): Double = registry.find(name).tags(*tags).counter()?.count() ?: 0.0

  @Test
  fun aConfirmMailGoesToTheVisitorInTheUiLanguageWithTheLinkAndNoRestaurantName() = runBlocking<Unit> {
    val token = assertNotNull(requests().intake("Zq9.Visitor+tag@Mailbox.ch", "info@a.ch", uiLanguage = "en"))
    worker().processDue()
    val mail = t.mailer.sent.single()
    assertEquals("zq9.visitor+tag@mailbox.ch", mail.to)
    assertNull(mail.replyTo)
    assertEquals("Please confirm your request", mail.subject)
    assertTrue("https://plant-plate.test/request/confirm/$token" in mail.textBody, mail.textBody)
    assertTrue("valid for 24 hours" in mail.textBody)
    assertFalse("info@a.ch" in mail.textBody || "info@a.ch" in mail.htmlBody)
    assertEquals("sent", t.outbox.mailsOfRequest(id(token)).single().status)
    assertEquals(1.0, counter("outreach.sent", "mail", "confirm"))
  }

  @Test
  fun anAdminRequestNeverClaimsAGuestAndALaterVisitorRequestDoes() = runBlocking<Unit> {
    val guest = Regex("""\b(ein|einen|der|den|dem|des) Gast\b|\b(a|the) guest\b""", RegexOption.IGNORE_CASE)
    for ((language, ownInitiative, guestAsked) in listOf(
      Triple("de", "Wir schreiben Ihnen aus eigener Initiative.", "weil ein Gast über plant-plate.org nach pflanzlichen Gerichten bei Ihnen gefragt hat – inzwischen 1 Anfrage."),
      Triple("en", "We are writing to you on our own initiative.", "because a guest asked about plant-based dishes at your place through plant-plate.org – 1 request so far."),
    )) {
      val address = "info@$language-admin.ch"
      t.seed.queued(address, language)
      val requests = requests()
      assertEquals(0, requests.countRequests(t.seed.recipient(address).id), "an admin request is no visitor request")
      worker().processDue()
      val admin = t.mailer.sent.last()
      assertEquals(address, admin.to)
      for (body in listOf(admin.textBody, admin.htmlBody)) {
        val text = body.replace("\n", " ")
        assertTrue(ownInitiative in text, text)
        assertFalse(guest.containsMatchIn(text), "$language: $text")
        assertFalse(Regex("""\b\d+ (Anfrage|Anfragen|request|requests)\b""").containsMatchIn(text), "$language: no count: $text")
        assertFalse("Gast" in text.replace("Gastronomien", ""), "$language: $text")
        assertFalse("guest who" in text || "guest did" in text, "$language: $text")
      }
      assertTrue(RestaurantPhrases.replyNote(language, toGuest = false, guestRequested = false) in admin.textBody.replace("\n", " "))

      // A visitor confirms later: that request's restaurant mail says a guest asked.
      val token = assertNotNull(requests.intake("v-$language@mailbox.ch", address, language = language))
      worker().processDue()
      requests.confirmAndComplete(token)
      t.clock.advance(Duration.ofMinutes(1))
      worker().processDue()
      val visitorMail = t.mailer.sent.last()
      assertEquals(address, visitorMail.to)
      val text = visitorMail.textBody.replace("\n", " ")
      assertTrue(guestAsked in text, text)
      assertFalse(ownInitiative in text, text)
    }
  }

  @Test
  fun eachGroupHasItsOwnGate() = runBlocking<Unit> {
    // Visitor mail on, restaurant sending off: confirm mails flow, restaurant mails stay queued, counts grow.
    module("VISITOR_MAIL_ENABLED" to "true", "SENDING_ENABLED" to "false")
    val requests = requests()
    val token = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    worker().processDue()
    assertEquals(listOf("v@mailbox.ch"), t.mailer.sent.map { it.to })
    requests.confirmAndComplete(token)
    worker().processDue()
    assertEquals(1, t.mailer.sent.size)
    val recipient = assertNotNull(t.repo.findByAddress("info@a.ch"))
    assertEquals(listOf("queued"), t.outbox.restaurantMails(recipient.id).map { it.status })
    assertEquals(1, requests.countRequests(recipient.id))

    // Visitor mail off, sending on: the restaurant mail goes, a new confirm mail waits.
    module("VISITOR_MAIL_ENABLED" to "false")
    val other = requests()
    val second = assertNotNull(other.intake("w@mailbox.ch", "info@b.ch"))
    t.seed.queued("info@c.ch")
    worker().processDue()
    assertEquals(listOf("info@c.ch"), t.mailer.sent.map { it.to })
    assertEquals("queued", t.outbox.mailsOfRequest(id(second)).single().status)
  }

  @Test
  fun bothDailyCapsTogetherBlockOnlyTheirOwnGroup() = runBlocking<Unit> {
    module("VISITOR_MAIL_ENABLED" to "true", "VISITOR_MAIL_DAILY_CAP" to "1", "DAILY_SEND_CAP" to "1")
    val requests = requests()
    assertNotNull(requests.intake("v@mailbox.ch", "info@x.ch"))
    assertNotNull(requests.intake("w@mailbox.ch", "info@y.ch"))
    t.seed.queued("info@a.ch")
    t.seed.queued("info@b.ch")
    worker().processDue()
    assertEquals(listOf("v@mailbox.ch", "info@a.ch"), t.mailer.sent.map { it.to }, "one of each: neither cap blocks the other group")
    worker().processDue()
    assertEquals(2, t.mailer.sent.size)
    // The next UTC day, while w's link is still valid.
    t.clock.now = java.time.Instant.parse("2026-12-09T00:00:01Z")
    worker().processDue()
    assertEquals(listOf("v@mailbox.ch", "info@a.ch", "w@mailbox.ch", "info@b.ch"), t.mailer.sent.map { it.to })
  }

  @Test
  fun theConfirmMailOfAnExpiredRequestIsNeverSentAndIsPurged() = runBlocking<Unit> {
    module("VISITOR_MAIL_ENABLED" to "true")
    val requests = requests()
    assertNotNull(requests.intake("v@mailbox.ch", "info@x.ch"))
    t.clock.advance(Duration.ofHours(24))
    assertNotNull(requests.intake("w@mailbox.ch", "info@y.ch"))
    worker().processDue()
    assertEquals(listOf("w@mailbox.ch"), t.mailer.sent.map { it.to }, "v's link expired: its mail is left out")
    assertEquals(1L, requests.purgeExpired())
  }

  @Test
  fun visitorMailFailuresNeverTripTheBreaker() = runBlocking<Unit> {
    val requests = requests()
    repeat(6) { assertNotNull(requests.intake("v$it@domain$it.ch", "info@a.ch")) }
    repeat(6) { t.mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT", 550, "5.7.1") }
    t.seed.queued("info@r.ch")
    worker().processDue()
    assertEquals(listOf("info@r.ch"), t.mailer.sent.map { it.to }, "the restaurant group still sends")
    assertEquals(6.0, counter("outreach.failed", "kind", "pre_data_permanent", "mail", "confirm"))
    assertEquals(0.0, registry.find("outreach.worker.paused").tag("reason", "breaker").gauge()!!.value())
  }

  @Test
  fun aTransportPauseOfTheVisitorGroupRevertsTheRowAndSendsItLater() = runBlocking<Unit> {
    val token = assertNotNull(requests().intake("v@mailbox.ch", "info@a.ch"))
    t.mailer.thenFail(FailureKind.TransportUnavailable)
    val worker = worker()
    worker.processDue()
    val row = t.outbox.mailsOfRequest(id(token)).single()
    assertEquals("queued", row.status)
    assertNull(row.last_attempt_at)
    t.clock.advance(Duration.ofSeconds(61))
    worker.processDue()
    assertEquals("sent", t.outbox.mailsOfRequest(id(token)).single().status)
  }

  @Test
  fun replyToIsTheVisitorOnlyWithConsentAndAnUnreadableAddressDropsOnlyTheReplyTo() = runBlocking<Unit> {
    module("VISITOR_MAIL_ENABLED" to "false")
    val requests = requests()
    val sentinel = "zq9visitor+tag@zq9sentinel.ch"
    val withConsent = assertNotNull(requests.intake(sentinel, "info@a.ch", reply = true))
    val without = assertNotNull(requests.intake(sentinel, "info@b.ch", reply = false))
    val broken = assertNotNull(requests.intake(sentinel, "info@c.ch", reply = true))
    for (token in listOf(withConsent, without, broken)) requests.confirmAndComplete(token)
    // A ciphertext bound to another request (wrong AAD): decrypting it fails.
    execute("UPDATE request SET email_enc = (SELECT email_enc FROM request WHERE id = ${id(withConsent)}) WHERE id = ${id(broken)}")

    worker().processDue()
    val byTo = t.mailer.sent.associateBy { it.to }
    assertEquals(setOf("info@a.ch", "info@b.ch", "info@c.ch"), byTo.keys, "every restaurant mail is sent")
    assertEquals(sentinel, byTo.getValue("info@a.ch").replyTo)
    assertNull(byTo.getValue("info@b.ch").replyTo)
    assertNull(byTo.getValue("info@c.ch").replyTo)
    assertEquals(1.0, counter("outreach.reply_to.dropped"))
    for (mail in t.mailer.sent) {
      for (part in listOf(mail.subject, mail.textBody, mail.htmlBody)) {
        assertFalse("zq9visitor" in part || "zq9sentinel" in part, "the visitor address is never in the body")
      }
    }
    // Once the ciphertext is gone, a restaurant mail has no Reply-To.
    execute("UPDATE request SET email_enc = NULL")
    val later = assertNotNull(requests.intake("later@mailbox.ch", "info@d.ch", reply = true))
    requests.confirmAndComplete(later)
    execute("UPDATE request SET email_enc = NULL WHERE id = ${id(later)}")
    worker().processDue()
    assertNull(t.mailer.sent.single { it.to == "info@d.ch" }.replyTo)
    assertEquals(1.0, counter("outreach.reply_to.dropped"))
  }

  @Test
  fun aWipedOrUnreadableAddressWithConsentNeverSaysTheGuestDidNotShareAndWithoutConsentItDoes() = runBlocking<Unit> {
    module("VISITOR_MAIL_ENABLED" to "false")
    val requests = requests()
    val notShared = Regex("nicht freigegeben|did not share")
    for ((language, restaurant) in listOf("de" to "info@de-wipe.ch", "en" to "info@en-wipe.ch")) {
      val token = assertNotNull(requests.intake("v@mailbox.ch", restaurant, language = language, reply = true))
      requests.confirmAndComplete(token)
      execute("UPDATE request SET email_enc = NULL WHERE id = ${id(token)}")
      val noConsent = assertNotNull(requests.intake("w@mailbox.ch", "info@$language-no.ch", language = language, reply = false))
      requests.confirmAndComplete(noConsent)
    }
    worker().processDue()
    for (language in listOf("de", "en")) {
      val wiped = t.mailer.sent.single { it.to == "info@$language-wipe.ch" }
      assertNull(wiped.replyTo)
      for (part in listOf(wiped.textBody, wiped.htmlBody)) assertFalse(notShared.containsMatchIn(part), part)
      val neutral = if (language == "de") "Eine Antwort auf diese Mail erreicht nur uns." else "A reply to this e-mail reaches only us."
      assertTrue(neutral in wiped.textBody.replace("\n", " "), wiped.textBody)
      val declined = t.mailer.sent.single { it.to == "info@$language-no.ch" }
      assertNull(declined.replyTo)
      for (part in listOf(declined.textBody, declined.htmlBody)) assertTrue(notShared.containsMatchIn(part), part)
    }
  }

  @Test
  fun anUnreadableConfirmMailFailsAsInternal() = runBlocking<Unit> {
    val requests = requests()
    val good = assertNotNull(requests.intake("v@mailbox.ch", "info@a.ch"))
    val bad = assertNotNull(requests.intake("w@mailbox.ch", "info@a.ch"))
    execute("UPDATE request SET email_enc = (SELECT email_enc FROM request WHERE id = ${id(good)}) WHERE id = ${id(bad)}")
    worker().processDue()
    assertEquals(listOf("v@mailbox.ch"), t.mailer.sent.map { it.to })
    val row = t.outbox.mailsOfRequest(id(bad)).single()
    assertEquals("failed" to "internal", row.status to row.failure_kind)
    assertEquals(1.0, counter("outreach.failed", "kind", "internal", "mail", "confirm"))
  }

  @Test
  fun aNotifyMailNamesTheRestaurantAsPlainTextAndIsRefusedAfterADelist() = runBlocking<Unit> {
    val requests = requests()
    for ((restaurant, name) in listOf("info@a.ch" to "Nine\u0007 {{Upload-URL}} Place", "info@b.ch" to "Gone")) {
      val token = assertNotNull(requests.intake("v@mailbox.ch", restaurant, business = Business("node/1", name, null, null), notify = true))
      requests.confirmAndComplete(token)
      val recipient = assertNotNull(t.repo.findByAddress(restaurant))
      val mail = t.outbox.restaurantMails(recipient.id).single().id
      assertTrue(t.outbox.claim(mail) && t.outbox.markSent(mail))
      assertTrue(t.submissions.submit(recipient.upload_token, null, null))
    }
    for (s in t.submissions.listPending(10)) assertTrue(t.submissions.approve(s.id))
    // Only the confirm mails are due so far; send them first.
    worker().processDue()
    t.mailer.sent.clear()
    assertEquals(2, requests.enqueueNotifications())
    // Delisted after the notify mail was queued, without the inline skip: the claim refuses it.
    val gone = assertNotNull(t.repo.findByAddress("info@b.ch"))
    assertTrue(t.repo.delist(gone.id))
    worker().processDue()
    val mail = t.mailer.sent.single()
    assertEquals("v@mailbox.ch", mail.to)
    assertEquals("Nine Upload-URL Place is now in the directory", mail.subject)
    assertTrue("https://plant-plate.test/catalogue" in mail.textBody)
    val notify = DriverManager.getConnection("jdbc:sqlite:${t.path}").use { c ->
      c.createStatement().use { s ->
        s.executeQuery("SELECT status FROM outbox WHERE kind = 'notify' AND recipient_id = ${gone.id}").use { it.next(); it.getString(1) }
      }
    }
    assertEquals("queued", notify, "refused by the claim, left for skipNotifyDelisted")
    assertEquals(1, requests.skipNotifyDelisted())
  }

  @Test
  fun plainNameStripsControlCharactersAndBracesAndCapsTheLength() {
    assertEquals("A B", OutreachWorker.plainName(" A\u0000\n B{}"))
    assertEquals(80, OutreachWorker.plainName("x".repeat(200)).length)
  }

  @Test
  fun noVisitorAddressDomainTokenOrHashReachesALogOrAMetric() = runBlocking<Unit> {
    val logger = LoggerFactory.getLogger("com.plantplate") as Logger
    val logs = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
    try {
      val requests = requests()
      val sentinel = "zq9visitor+tag@zq9sentinel.ch"
      val token = assertNotNull(requests.intake(sentinel, "info@a.ch", reply = true, notify = true))
      val broken = assertNotNull(requests.intake(sentinel, "info@b.ch", reply = true))
      t.mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT", 550, "5.1.1")
      worker().processDue()
      requests.confirmAndComplete(token)
      requests.confirmAndComplete(broken)
      execute("UPDATE request SET email_enc = 'AQ==' WHERE id = ${id(broken)}")
      val maintenance = Maintenance(requests, t.outbox, registry, t.submissions)
      maintenance.runOnce(startup = true)
      worker().processDue()
      maintenance.runOnce(startup = false)

      val row = assertNotNull(requests.find(id(token)))
      val secrets = listOfNotNull("zq9visitor", "zq9sentinel", token, broken, row.visitorHash, row.emailEnc)
      val text = logs.list.joinToString("\n") { it.formattedMessage } +
        registry.meters.joinToString("\n") { m -> m.id.toString() }
      for (secret in secrets) assertFalse(secret in text, "a visitor value in logs or metrics")
      assertTrue(logs.list.any { "Reply-To dropped" in it.formattedMessage })
    } finally {
      logger.detachAppender(logs)
    }
  }
}
