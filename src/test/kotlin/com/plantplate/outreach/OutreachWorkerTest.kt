package com.plantplate.outreach

import com.plantplate.support.anotherRequest
import com.plantplate.support.testRequests
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.plantplate.db.Database
import com.plantplate.db.Outbox
import com.plantplate.db.Recipient
import com.plantplate.config.AppConfig
import com.plantplate.mail.FailureKind
import com.plantplate.mail.MailerException
import com.plantplate.outreach.template.OutreachTemplate
import com.plantplate.outreach.template.Placeholder
import com.plantplate.outreach.template.RenderedMail
import com.plantplate.outreach.template.TemplateRenderer
import com.plantplate.support.FakeMailer
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.testConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutreachWorkerTest {
  private val dir = Files.createTempDirectory("plant-plate-worker").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private var db = Database.open(path)
  private var repo = RecipientRepository(db, clock)
  private var outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
  private val seed get() = Seed(repo, outbox, testRequests(db, clock))
  private val mailer = FakeMailer()
  private val registry = SimpleMeterRegistry()
  private val workerLogger = LoggerFactory.getLogger(OutreachWorker::class.java) as Logger
  private val logs = ListAppender<ILoggingEvent>().also {
    it.start()
    workerLogger.addAppender(it)
  }

  @AfterTest
  fun tearDown() {
    workerLogger.detachAppender(logs)
    db.close()
    dir.deleteRecursively()
  }

  private fun worker(
    config: AppConfig = testConfig(),
    renderer: (OutreachTemplate, Map<String, String>) -> RenderedMail = TemplateRenderer::render,
  ) = OutreachWorker(outbox, mailer, config, clock, registry, renderer = renderer)

  private suspend fun queue(vararg addresses: String, language: String = "de") {
    for (a in addresses) seed.queued(a, language)
  }

  /** The restaurant mail of [address]. */
  private suspend fun row(address: String): Outbox = seed.mail(address)

  private suspend fun recipient(address: String): Recipient = seed.recipient(address)

  private fun reopen() {
    db = Database.open(path)
    repo = RecipientRepository(db, clock)
    outbox = OutboxRepository(db, clock, Duration.ofSeconds(60), 10)
  }

  private fun gauge(reason: String): Double =
    assertNotNull(registry.find("outreach.worker.paused").tag("reason", reason).gauge()).value()

  private fun counter(name: String, vararg tags: String): Double =
    registry.find(name).tags(*tags).counter()?.count() ?: 0.0

  private fun errors(): List<String> = logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

  /** Logging rule: no full address in any worker log line. */
  private fun assertNoAddressLogged(vararg addresses: String) {
    for (event in logs.list) for (a in addresses) assertFalse(a in event.formattedMessage, event.formattedMessage)
  }

  private fun at(instant: String): Long = Instant.parse(instant).toEpochMilli()

  /** Addresses spread round-robin over [domains]. */
  private fun spread(prefix: String, count: Int, vararg domains: String): List<String> =
    (0 until count).map { "$prefix$it@${domains[it % domains.size]}" }

  // --- one case per outcome -------------------------------------------------------------------

  @Test
  fun successSendsRenderedMailInChosenLanguageAndMarksSent() = runBlocking<Unit> {
    // A guest's request (a named recipient) and an admin request (nameless), each in its language.
    seed.queued("info@a.ch", business = Business("node/1", "A", "Bern", null))
    queue("info@b.ch", language = "en")
    worker().processDue()

    assertEquals(2, mailer.sent.size)
    val de = mailer.sent.single { it.to == "info@a.ch" }
    val en = mailer.sent.single { it.to == "info@b.ch" }
    assertEquals("Ein pflanzliches Gericht für meinen Besuch?", de.subject)
    assertEquals("A plant-based dish on your menu?", en.subject)
    for (mail in listOf(de, en)) {
      for (part in listOf(mail.subject, mail.textBody, mail.htmlBody)) assertFalse("{{" in part)
    }
    assertTrue("https://plant-plate.test/upload/${recipient("info@a.ch").upload_token}" in de.textBody)
    assertTrue("https://plant-plate.test/optout/${recipient("info@a.ch").upload_token}" in de.textBody)
    assertFalse("/upload/" in en.textBody, "a nameless recipient gets no upload link")
    assertTrue("https://plant-plate.test/optout/${recipient("info@b.ch").upload_token}" in en.textBody)
    for (a in listOf("info@a.ch", "info@b.ch")) {
      val r = row(a)
      assertEquals("sent", r.status)
      assertEquals(clock.millis(), r.sent_at)
      assertEquals(0L, r.attempts)
    }
    assertEquals(2.0, counter("outreach.sent", "mail", "restaurant"))
    // One tag-key set per metric name: every registration of outreach.sent carries exactly `mail`.
    assertTrue(registry.find("outreach.sent").counters().all { c -> c.id.tags.map { it.key } == listOf("mail") })
    assertTrue(errors().isEmpty())
    assertNoAddressLogged("info@a.ch", "info@b.ch")
  }

  /** The count line appears from the second guest on: one mail per confirmed request, each with the count at send time. */
  @Test
  fun theSecondGuestsMailSaysTwoGuestsHaveAsked() = runBlocking<Unit> {
    seed.queued("info@a.ch", business = Business("node/1", "A", "Bern", null))
    worker().processDue()
    clock.advance(Duration.ofMinutes(2))
    checkNotNull(anotherRequest(db, clock, "info@a.ch"))
    worker().processDue()
    val (first, second) = mailer.sent.filter { it.to == "info@a.ch" }
    assertFalse("nicht allein" in first.textBody + first.htmlBody)
    assertTrue("Ich bin nicht allein: 2 Gäste haben schon gefragt." in second.textBody, second.textBody)
    assertTrue("Ich bin nicht allein: 2 Gäste haben schon gefragt." in second.htmlBody)
  }

  @Test
  fun websiteUrlDefaultsToTheTipsPageInTheMailLanguage() = runBlocking<Unit> {
    queue("info@a.ch")
    queue("info@b.ch", language = "en")
    worker().processDue()

    val de = mailer.sent.single { it.to == "info@a.ch" }
    val en = mailer.sent.single { it.to == "info@b.ch" }
    for (part in listOf(de.textBody, de.htmlBody)) {
      assertTrue("https://plant-plate.test/tips/de" in part)
      assertFalse("/tips/en" in part)
    }
    for (part in listOf(en.textBody, en.htmlBody)) {
      assertTrue("https://plant-plate.test/tips/en" in part)
      assertFalse("/tips/de" in part)
    }
  }

  @Test
  fun websiteUrlIsUsedVerbatimWhenSet() = runBlocking<Unit> {
    queue("info@a.ch")
    queue("info@b.ch", language = "en")
    worker(testConfig("WEBSITE_URL" to "https://ideas.example.org/vegan")).processDue()

    assertEquals(2, mailer.sent.size)
    for (mail in mailer.sent) {
      assertTrue("""href="https://ideas.example.org/vegan"""" in mail.htmlBody)
      assertTrue("https://ideas.example.org/vegan" in mail.textBody)
      assertFalse("/tips/" in mail.textBody + mail.htmlBody)
    }
  }

  @Test
  fun readReceiptOnGivesEachHtmlPartItsOwnPixelAndTheTextPartNone() = runBlocking<Unit> {
    queue("info@a.ch")
    queue("info@b.ch", language = "en")
    worker(testConfig("READ_RECEIPT_ENABLED" to "true")).processDue()

    assertEquals(2, mailer.sent.size)
    val pixels = mailer.sent.map { mail ->
      assertFalse("/o/" in mail.textBody)
      val url = assertNotNull(Regex("<img[^>]* src=\"([^\"]+)\"").find(mail.htmlBody)).groupValues[1]
      assertEquals("https://plant-plate.test/o/${recipient(mail.to).pixel_token}.gif", url)
      assertTrue(Regex("https://plant-plate\\.test/o/[0-9a-f]{32}\\.gif").matches(url), url)
      url
    }
    assertEquals(2, pixels.toSet().size)
  }

  @Test
  fun readReceiptOffByDefaultAddsNoPixel() = runBlocking<Unit> {
    queue("info@a.ch")
    worker().processDue()

    val mail = mailer.sent.single()
    assertFalse("/o/" in mail.htmlBody || "<img" in mail.htmlBody)
    assertFalse("/o/" in mail.textBody)
  }

  @Test
  fun internalFailureMarksFailedInternalWithoutConsumingAnAttempt() = runBlocking<Unit> {
    queue("info@a.ch", "info@b.ch")
    mailer.thenFail(FailureKind.Internal)
    worker().processDue()

    val r = row("info@a.ch")
    assertEquals("failed", r.status)
    assertEquals("internal", r.failure_kind)
    assertEquals(0L, r.attempts)
    assertEquals("sent", row("info@b.ch").status)
    assertEquals(1.0, counter("outreach.failed", "kind", "internal", "mail", "restaurant"))
    assertTrue(registry.find("outreach.failed").counters().all { c -> c.id.tags.map { it.key }.toSet() == setOf("kind", "mail") })
  }

  @Test
  fun transportUnavailablePausesWithDoublingAndKeepsAttemptsUnchanged() = runBlocking<Unit> {
    queue("info@a.ch", "info@b.ch")
    val worker = worker()
    val expectedPauses = listOf(60L, 120L, 240L, 480L, 960L, 1800L, 1800L)
    repeat(expectedPauses.size) { mailer.thenFail(FailureKind.TransportUnavailable, "MAIL FROM", 451, "4.3.0") }

    for ((i, pause) in expectedPauses.withIndex()) {
      worker.processDue()
      assertEquals(i + 1, mailer.attempts.size, "the batch ends at the first transport failure")
      val r = row("info@a.ch")
      assertEquals("queued", r.status)
      assertEquals(0L, r.attempts)
      assertNull(r.failure_kind)
      assertEquals(1.0, gauge("transport"))
      assertEquals(i + 1.0, counter("outreach.transport.unavailable"))

      clock.advance(Duration.ofSeconds(pause).minusMillis(1))
      worker.processDue()
      assertEquals(i + 1, mailer.attempts.size, "paused for $pause s")
      clock.advance(Duration.ofMillis(1))
      assertEquals(0.0, gauge("transport"))
    }

    // A success resets the pause to TRANSPORT_PAUSE_SECONDS.
    worker.processDue()
    assertEquals("sent", row("info@a.ch").status)
    assertEquals("sent", row("info@b.ch").status)
    queue("info@c.ch")
    mailer.thenFail(FailureKind.TransportUnavailable)
    worker.processDue()
    clock.advance(Duration.ofSeconds(59))
    worker.processDue()
    assertEquals(10, mailer.attempts.size)
    clock.advance(Duration.ofSeconds(1))
    worker.processDue()
    assertEquals("sent", row("info@c.ch").status)
    assertEquals(8.0, counter("outreach.transport.unavailable"))
    assertNoAddressLogged("info@a.ch", "info@b.ch", "info@c.ch")
  }

  @Test
  fun transientBeforeDataFollowsTheBackoffTableThenRetryExhausted() = runBlocking<Unit> {
    queue("info@a.ch")
    val worker = worker() // MAX_ATTEMPTS 5, RETRY_BASE_SECONDS 300, RETRY_MAX_SECONDS 21600
    repeat(5) { mailer.thenFail(FailureKind.TransientBeforeData, "RCPT TO", 450, "4.2.0") }
    val expectedNext = listOf(
      "2026-12-08T10:05:00Z", // k=1: +5 min
      "2026-12-08T10:25:00Z", // k=2: +20 min
      "2026-12-08T11:45:00Z", // k=3: +80 min
      "2026-12-08T17:05:00Z", // k=4: +320 min
    )
    for ((i, next) in expectedNext.withIndex()) {
      worker.processDue()
      val r = row("info@a.ch")
      assertEquals("queued", r.status)
      assertEquals(i + 1L, r.attempts)
      assertEquals(at(next), r.next_attempt_at)
      clock.now = Instant.parse(next).minusMillis(1)
      worker.processDue()
      assertEquals(i + 1, mailer.attempts.size, "not due before $next")
      clock.now = Instant.parse(next)
    }
    worker.processDue()
    val r = row("info@a.ch")
    assertEquals("failed", r.status)
    assertEquals("retry_exhausted", r.failure_kind)
    assertEquals(5L, r.attempts)
    assertEquals(1.0, counter("outreach.failed", "kind", "retry_exhausted"))
    assertEquals(0.0, gauge("breaker"))
  }

  @Test
  fun backoffIsCappedAtRetryMaxSeconds() = runBlocking<Unit> {
    queue("info@a.ch")
    val worker = worker(testConfig("RETRY_BASE_SECONDS" to "300", "RETRY_MAX_SECONDS" to "1000", "MAX_ATTEMPTS" to "4"))
    repeat(4) { mailer.thenFail(FailureKind.TransientBeforeData, "RCPT TO", 451, null) }
    for (next in listOf("2026-12-08T10:05:00Z", "2026-12-08T10:21:40Z", "2026-12-08T10:38:20Z")) {
      worker.processDue()
      assertEquals(at(next), row("info@a.ch").next_attempt_at)
      clock.now = Instant.parse(next)
    }
    worker.processDue()
    assertEquals("retry_exhausted", row("info@a.ch").failure_kind)
    assertEquals(4L, row("info@a.ch").attempts)
  }

  @Test
  fun permanentBeforeDataMarksFailedPreDataPermanent() = runBlocking<Unit> {
    queue("info@a.ch")
    mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.1.1")
    worker().processDue()
    val r = row("info@a.ch")
    assertEquals("failed", r.status)
    assertEquals("pre_data_permanent", r.failure_kind)
    assertEquals(1L, r.attempts)
    assertEquals(1.0, counter("outreach.failed", "kind", "pre_data_permanent"))
  }

  @Test
  fun afterDataOrUnknownMarksFailedPostData() = runBlocking<Unit> {
    queue("info@a.ch")
    mailer.thenFail(FailureKind.AfterDataOrUnknown, ".", 451, "4.3.0")
    worker().processDue()
    val r = row("info@a.ch")
    assertEquals("failed", r.status)
    assertEquals("post_data", r.failure_kind)
    assertEquals(1L, r.attempts)
    assertEquals(1.0, counter("outreach.failed", "kind", "post_data"))
  }

  @Test
  fun unexpectedThrowableMarksFailedPostDataAndLogsClassNameOnly() = runBlocking<Unit> {
    queue("info@a.ch")
    mailer.thenThrow(IllegalStateException("boom for info@a.ch", RuntimeException("cause info@a.ch")))
    worker().processDue()
    assertEquals("post_data", row("info@a.ch").failure_kind)
    assertTrue(logs.list.any { "java.lang.IllegalStateException" in it.formattedMessage })
    assertTrue(logs.list.all { it.throwableProxy == null && "boom" !in it.formattedMessage })
    assertNoAddressLogged("info@a.ch")
  }

  @Test
  fun renderFailureMarksFailedInternalAndNeverSends() = runBlocking<Unit> {
    queue("info@a.ch", language = "en")
    queue("info@b.ch")
    val worker = worker(renderer = { template, values ->
      if (template.language == "en") throw IllegalStateException("render") else TemplateRenderer.render(template, values)
    })
    worker.processDue()
    val r = row("info@a.ch")
    assertEquals("failed", r.status)
    assertEquals("internal", r.failure_kind)
    assertEquals(0L, r.attempts)
    assertEquals(listOf("info@b.ch"), mailer.attempts.map { it.to })
    assertEquals(1.0, counter("outreach.failed", "kind", "internal"))
  }

  @Test
  fun anUnresolvedPlaceholderIsARenderFailure() = runBlocking<Unit> {
    queue("info@a.ch")
    worker(renderer = { template, values -> TemplateRenderer.render(template, values - Placeholder.UNSUBSCRIBE_URL) }).processDue()
    assertEquals("internal", row("info@a.ch").failure_kind)
    assertTrue(mailer.attempts.isEmpty())
  }

  @Test
  fun lostClaimSkipsTheRow() = runBlocking<Unit> {
    queue("info@a.ch")
    val id = row("info@a.ch").id
    // Another claimer wins between selectDue and claim (render runs in between).
    val worker = worker(renderer = { template, values ->
      db.outboxQueries.claim(now = clock.millis(), id = id, throttleSince = 0, dailyCap = 0, dayStart = 0)
      TemplateRenderer.render(template, values)
    })
    worker.processDue()
    assertTrue(mailer.attempts.isEmpty())
    assertEquals("sending", row("info@a.ch").status)
    assertTrue(logs.list.any { "claim lost" in it.formattedMessage })
  }

  @Test
  fun revertToQueuedChangingNoRowIsLoggedAtError() = runBlocking<Unit> {
    queue("info@a.ch")
    val id = row("info@a.ch").id
    mailer.then {
      db.outboxQueries.revertToQueued(now = clock.millis(), id = id) // someone else already moved the row
      throw MailerException(FailureKind.TransportUnavailable, null, null, null)
    }
    worker().processDue()
    assertTrue(errors().any { "revertToQueued changed no row" in it }, errors().toString())
    assertEquals(1.0, gauge("transport"))
  }

  @Test
  fun revertToQueuedThrowingIsLoggedAtErrorAndRowBecomesInterruptedAtNextStart() = runBlocking<Unit> {
    queue("info@a.ch")
    mailer.then {
      db.close()
      throw MailerException(FailureKind.TransportUnavailable, null, null, null)
    }
    worker().processDue()
    assertTrue(
      errors().any { "revertToQueued failed (com.plantplate.db.DatabaseClosedException)" in it },
      errors().toString(),
    )
    assertEquals(1.0, gauge("transport"))

    reopen()
    assertEquals("sending", row("info@a.ch").status)
    assertEquals(1L, outbox.failInterrupted())
    assertEquals("interrupted", row("info@a.ch").failure_kind)
  }

  @Test
  fun markSentFailureIsLoggedAtErrorAndRowStaysSending() = runBlocking<Unit> {
    queue("info@a.ch")
    mailer.then { db.close() }
    worker().processDue()
    assertEquals(1, mailer.sent.size)
    assertTrue(errors().any { "markSent failed (com.plantplate.db.DatabaseClosedException)" in it }, errors().toString())
    reopen()
    assertEquals("sending", row("info@a.ch").status)
  }

  // --- policy breaker -------------------------------------------------------------------------

  @Test
  fun recipientSpecificRejectionsAcrossDomainsDoNotTripTheBreaker() = runBlocking<Unit> {
    val addresses = spread("nobody", 5, "a.ch", "b.ch", "c.ch")
    queue(*addresses.toTypedArray())
    queue("info@d.ch")
    repeat(5) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.1.1") }
    worker().processDue()
    assertEquals(6, mailer.attempts.size)
    assertEquals("sent", row("info@d.ch").status)
    assertEquals(0.0, gauge("breaker"))
  }

  @Test
  fun policyRejectionsAcrossThreeDomainsTripTheBreakerWhichDoublesAndAutoResumes() = runBlocking<Unit> {
    val first = spread("p", 5, "a.ch", "b.ch", "c.ch")
    val second = spread("q", 5, "a.ch", "b.ch", "c.ch")
    val third = spread("r", 5, "a.ch", "b.ch", "c.ch")
    queue(*first.toTypedArray())
    queue(*second.toTypedArray())
    queue("ok1@d.ch")
    queue(*third.toTypedArray())
    queue("ok2@d.ch")
    repeat(10) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    mailer.thenSucceed()
    repeat(5) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    val worker = worker()

    // Trip 1: pause 1 h.
    worker.processDue()
    assertEquals(5, mailer.attempts.size, "the batch ends at the trip")
    assertEquals(1.0, gauge("breaker"))
    assertTrue(errors().any { "policy rejections across domains" in it })
    clock.advance(Duration.ofHours(1).minusMillis(1))
    worker.processDue()
    assertEquals(5, mailer.attempts.size)
    clock.advance(Duration.ofMillis(1))
    assertEquals(0.0, gauge("breaker"))

    // Auto-resume; trip 2: pause 2 h.
    worker.processDue()
    assertEquals(10, mailer.attempts.size)
    assertEquals(1.0, gauge("breaker"))
    assertEquals("queued", row("ok1@d.ch").status)
    clock.advance(Duration.ofHours(2).minusMillis(1))
    worker.processDue()
    assertEquals(10, mailer.attempts.size)
    clock.advance(Duration.ofMillis(1))

    // Auto-resume; a success resets the level, so trip 3 pauses 1 h again.
    worker.processDue()
    assertEquals("sent", row("ok1@d.ch").status)
    assertEquals(16, mailer.attempts.size)
    assertEquals(1.0, gauge("breaker"))
    assertEquals("queued", row("ok2@d.ch").status)
    clock.advance(Duration.ofHours(1))
    worker.processDue()
    assertEquals("sent", row("ok2@d.ch").status)
    for (a in first + second + third) assertEquals("pre_data_permanent", row(a).failure_kind)
    assertNoAddressLogged(*(first + second + third).toTypedArray())
  }

  @Test
  fun policyRejectionsInOneDomainDoNotTripTheBreaker() = runBlocking<Unit> {
    val addresses = spread("p", 5, "a.ch")
    queue(*addresses.toTypedArray())
    queue("ok@b.ch")
    repeat(5) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    worker().processDue()
    assertEquals(6, mailer.attempts.size)
    assertEquals("sent", row("ok@b.ch").status)
    assertEquals(0.0, gauge("breaker"))
  }

  @Test
  fun internalFailuresDoNotCountTowardTheBreaker() = runBlocking<Unit> {
    val internal = spread("i", 5, "a.ch", "b.ch", "c.ch")
    val policy = spread("p", 4, "a.ch", "b.ch", "c.ch")
    queue(*internal.toTypedArray())
    queue(*policy.toTypedArray())
    queue("ok@d.ch")
    repeat(5) { mailer.thenFail(FailureKind.Internal) }
    repeat(4) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    worker().processDue()
    assertEquals(10, mailer.attempts.size)
    assertEquals("sent", row("ok@d.ch").status)
    assertEquals(0.0, gauge("breaker"))
  }

  @Test
  fun excludedOutcomesNeitherCountNorResetTheStreak() = runBlocking<Unit> {
    queue(*spread("p", 4, "a.ch", "b.ch", "c.ch").toTypedArray())
    queue(*spread("x", 5, "e.ch", "f.ch").toTypedArray())
    queue("last@a.ch")
    repeat(4) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.1.1")
    mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 554, null)
    mailer.thenFail(FailureKind.TransientBeforeData, "RCPT TO", 450, "4.7.1")
    mailer.thenFail(FailureKind.Internal)
    mailer.thenFail(FailureKind.AfterDataOrUnknown, ".", 552, "5.2.2")
    mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1")
    worker().processDue()
    assertEquals(10, mailer.attempts.size)
    assertEquals(1.0, gauge("breaker"))
  }

  @Test
  fun onlyASuccessResetsTheStreak() = runBlocking<Unit> {
    queue(*spread("p", 4, "a.ch", "b.ch", "c.ch").toTypedArray())
    queue("ok@d.ch")
    queue(*spread("q", 4, "a.ch", "b.ch", "c.ch").toTypedArray())
    queue("last@b.ch")
    repeat(4) { mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") }
    mailer.thenSucceed()
    repeat(4) { mailer.thenFail(FailureKind.AfterDataOrUnknown, ".", 554, null) }
    mailer.thenSucceed()
    worker().processDue()
    assertEquals(10, mailer.attempts.size)
    assertEquals("sent", row("last@b.ch").status)
    assertEquals(0.0, gauge("breaker"))
  }

  @Test
  fun afterDataWithoutRecipientCodeCountsTowardTheBreaker() = runBlocking<Unit> {
    queue(*spread("p", 5, "a.ch", "b.ch", "c.ch").toTypedArray())
    queue("ok@d.ch")
    repeat(5) { mailer.thenFail(FailureKind.AfterDataOrUnknown, ".", 554, null) }
    worker().processDue()
    assertEquals(5, mailer.attempts.size)
    assertEquals(1.0, gauge("breaker"))
    assertEquals("queued", row("ok@d.ch").status)
  }

  // --- disabled mode and daily send cap -------------------------------------------------------

  @Test
  fun disabledModeLeavesRowsQueuedAndLogsSendingDisabled() = runBlocking<Unit> {
    queue("info@a.ch")
    val worker = worker(testConfig("SENDING_ENABLED" to "false"))
    worker.processDue()
    worker.processDue()
    assertTrue(mailer.attempts.isEmpty())
    val r = row("info@a.ch")
    assertEquals("queued", r.status)
    assertEquals(0L, r.attempts)
    assertEquals(1, logs.list.count { "sending disabled" in it.formattedMessage })
  }

  @Test
  fun sendCapDrainsABacklogPerUtcDayCountingPostDataButNotPreDataFailures() = runBlocking<Unit> {
    val addresses = (1..6).map { "info@r$it.ch" }
    queue(*addresses.toTypedArray())
    mailer.thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.1.1") // does not count
    mailer.thenFail(FailureKind.AfterDataOrUnknown, ".", 451, null) // counts
    val worker = worker(testConfig("DAILY_SEND_CAP" to "3"))

    worker.processDue()
    assertEquals(4, mailer.attempts.size)
    assertEquals(listOf("failed", "failed", "sent", "sent", "queued", "queued"), addresses.map { row(it).status })
    clock.now = Instant.parse("2026-12-08T23:59:59.999Z")
    worker.processDue()
    assertEquals(4, mailer.attempts.size, "cap holds for the rest of the UTC day")

    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    worker.processDue()
    assertEquals(6, mailer.attempts.size)
    assertEquals(listOf("sent", "sent"), addresses.drop(4).map { row(it).status })
    assertEquals(1, logs.list.count { "daily send cap" in it.formattedMessage })
  }

  // --- cancellation ---------------------------------------------------------------------------

  @Test
  fun cancellationDuringAnInFlightSendCompletesSendAndMarkSent() = runBlocking<Unit> {
    queue("info@a.ch")
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    mailer.then {
      entered.complete(Unit)
      release.await()
    }
    val job = CoroutineScope(Dispatchers.Default).launch { worker().run() }
    entered.await()
    job.cancel()
    assertTrue(job.isCancelled)
    assertEquals("sending", row("info@a.ch").status)
    release.complete(Unit)
    job.join()
    assertEquals("sent", row("info@a.ch").status)
    assertEquals(1, mailer.sent.size)
  }
}
