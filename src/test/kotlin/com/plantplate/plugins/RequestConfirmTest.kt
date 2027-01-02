package com.plantplate.plugins

import com.plantplate.config.SmtpConfig
import com.plantplate.config.SmtpSecurity
import com.plantplate.mail.JakartaMailer
import com.plantplate.mail.Mailer
import com.plantplate.mail.OutgoingMail
import com.plantplate.module
import com.plantplate.outreach.OutreachWorker
import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.ScriptedSmtpStub
import com.plantplate.support.TestModule
import com.plantplate.support.anotherRequest
import com.plantplate.support.confirmRequest
import com.plantplate.support.install
import com.plantplate.support.intake
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import com.plantplate.support.request
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The confirmation link `/request/confirm/{token}` (plan Step 4, AC1, AC5, AC8, AC10): the GET page never
 * writes, only the POST confirms, a repeat POST finishes the flow idempotently, unknown and expired
 * tokens get one neutral page, the intake switched off answers 503 and changes nothing; and the whole
 * visitor flow end to end, through the worker and the real SMTP client against [ScriptedSmtpStub].
 */
class RequestConfirmTest {
  private val modules = mutableListOf<TestModule>()

  private fun module(vararg overrides: Pair<String, String>): TestModule =
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", *overrides).also { modules += it }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private val visitor = "zq5visitor+tag@mailbox.ch"

  /** A pick of a place tagged with [address] and a request by [email]; returns the confirm token. */
  private suspend fun ApplicationTestBuilder.requested(t: TestModule, address: String = "info@restaurant.ch", email: String = visitor, reply: Boolean = false): String {
    t.seedPick(address = address, name = "Zq5Gasthaus")
    assertTrue(CHECK_INBOX_TEXT in request(pickForLanguage(), email = email, reply = reply).bodyAsText())
    return assertNotNull(t.lastConfirmToken())
  }

  /** Sends every message through the real [JakartaMailer] to a fresh [ScriptedSmtpStub]; keeps each message and its DATA lines. */
  private class StubMailer : Mailer {
    val sent: MutableList<Pair<OutgoingMail, List<String>>> = Collections.synchronizedList(mutableListOf())

    override suspend fun send(message: OutgoingMail) {
      ScriptedSmtpStub().use { stub ->
        JakartaMailer(SmtpConfig("127.0.0.1", stub.port, null, null, "sender@plant-plate.test", SmtpSecurity.NONE), "Sender").send(message)
        sent += message to stub.data.toList()
      }
    }
  }

  private fun headers(data: List<String>, name: String): List<String> =
    data.takeWhile { it.isNotEmpty() }.filter { it.startsWith("$name:", ignoreCase = true) }

  @Test
  fun theWholeFlowThroughTheWorkerAndTheSmtpWire() {
    val t = module()
    val mailer = StubMailer()
    testApplication {
      application {
        module(
          t.config, mailer, t.db, t.clock, startWorker = false, safeHttp = null, placeSource = t.placeSource,
          scraper = t.scraper, lookupScraper = t.lookupScraper, oidcClient = t.oidc, suggestionSource = t.suggestions,
        )
      }
      val worker = OutreachWorker(t.outbox, mailer, t.config, t.clock, SimpleMeterRegistry())
      requested(t, reply = true)
      assertEquals(0L, t.rowCount(), "nothing for the restaurant before the confirm")

      // The confirm mail: to the visitor (lowercased, tag kept), with the link, without the restaurant.
      worker.processDue()
      val (confirmMail, confirmWire) = mailer.sent.single()
      assertEquals(visitor, confirmMail.to)
      assertEquals(listOf("To: $visitor"), headers(confirmWire, "To"))
      assertTrue(headers(confirmWire, "Reply-To").isEmpty())
      assertFalse("Zq5Gasthaus" in confirmMail.textBody)
      val token = assertNotNull(Regex("https://plant-plate.test/request/confirm/([A-Za-z0-9_-]{22})").find(confirmMail.textBody)).groupValues[1]

      // GET shows the place and the button and writes nothing (a link scanner may fetch it).
      repeat(2) {
        val page = client.get("/request/confirm/$token")
        assertEquals(HttpStatusCode.OK, page.status)
        val body = page.bodyAsText()
        assertTrue("Zq5Gasthaus" in body && "No requests yet" in body && "Confirm now" in body, body)
        assertTrue(token !in body, "the token is never echoed")
      }
      assertEquals(0L, t.rowCount())
      assertEquals(0L, t.requests.countRequestsByAddress("info@restaurant.ch"))

      // POST confirms: one restaurant mail, count 1; a repeat changes nothing and shows the same page.
      val confirmed = confirmRequest(token)
      assertEquals(HttpStatusCode.OK, confirmed.status)
      assertTrue(CONFIRMED_TEXT in confirmed.bodyAsText() && "1 person has asked." in confirmed.bodyAsText())
      assertEquals(confirmed.bodyAsText(), confirmRequest(token).bodyAsText())
      val recipient = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
      assertEquals(1, t.outbox.restaurantMails(recipient.id).size)

      // The restaurant mail: from us, the count, the visitor only as Reply-To.
      worker.processDue()
      val (restaurantMail, restaurantWire) = mailer.sent.last()
      assertEquals("info@restaurant.ch", restaurantMail.to)
      assertEquals(listOf("Reply-To: $visitor"), headers(restaurantWire, "Reply-To"))
      assertEquals(listOf("From: Sender <sender@plant-plate.test>"), headers(restaurantWire, "From"))
      val text = restaurantMail.textBody.replace("\n", " ")
      // The guest text; one request: no count line. The visitor answers through the Reply-To header only.
      assertEquals("Ein pflanzliches Gericht für meinen Besuch?", restaurantMail.subject)
      assertTrue("ich würde gern bei Ihnen essen" in text && "nicht allein" !in text, text)
      assertFalse("zq5visitor" in restaurantMail.textBody + restaurantMail.htmlBody + restaurantMail.subject)
      assertEquals(listOf("sent"), t.outbox.restaurantMails(recipient.id).map { it.status })
      assertEquals(2, mailer.sent.size)
    }
  }

  @Test
  fun unknownMalformedAndExpiredLinksGetOneNeutralPage() = testApplication {
    val t = module()
    install(t)
    val token = requested(t)
    for (bad in listOf("A".repeat(22), "bogus", token.dropLast(1))) {
      for (response in listOf(client.get("/request/confirm/$bad"), confirmRequest(bad))) {
        assertEquals(HttpStatusCode.NotFound, response.status, bad)
        assertTrue("Link not valid" in response.bodyAsText(), bad)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals("same-origin", response.headers["Referrer-Policy"])
      }
    }
    t.clock.advance(Duration.ofHours(24))
    assertEquals(HttpStatusCode.NotFound, client.get("/request/confirm/$token").status)
    assertEquals(HttpStatusCode.NotFound, confirmRequest(token).status)
    assertEquals(0L, t.rowCount())
  }

  @Test
  fun aForeignOriginCannotConfirm() = testApplication {
    val t = module()
    install(t)
    val token = requested(t)
    assertEquals(HttpStatusCode.Forbidden, confirmRequest(token, headers = mapOf("Origin" to "https://evil.ch")).status)
    assertEquals(0L, t.rowCount())
    assertEquals(HttpStatusCode.OK, confirmRequest(token).status)
    assertEquals(1L, t.rowCount())
  }

  @Test
  fun theSameVisitorConfirmingTwiceCountsOnce() = testApplication {
    val t = module()
    install(t)
    val first = requested(t)
    val second = requested(t, email = "ZQ5Visitor+other@Mailbox.ch")
    assertTrue(CONFIRMED_TEXT in confirmRequest(first).bodyAsText())
    val again = confirmRequest(second)
    assertEquals(HttpStatusCode.OK, again.status)
    assertTrue("Already confirmed" in again.bodyAsText())
    assertEquals(1L, t.requests.countRequestsByAddress("info@restaurant.ch"))
    assertEquals(1, t.outbox.restaurantMails(t.seed.recipient("info@restaurant.ch").id).size)
  }

  @Test
  fun withTheIntakeOffTheLinkAnswers503AndChangesNothing() = testApplication {
    val t = module("VISITOR_MAIL_ENABLED" to "false")
    install(t)
    val token = assertNotNull(t.requests.intake(visitor, "info@restaurant.ch"))
    for (response in listOf(client.get("/request/confirm/$token"), confirmRequest(token))) {
      assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
      assertTrue("Requests paused" in response.bodyAsText())
    }
    assertNull(t.requests.find(1)?.confirmedAt)
    assertEquals(0L, t.rowCount())
  }

  @Test
  fun withTheIntakeOnAndSendingOffConfirmMailsFlowCountsGrowAndRestaurantMailsWait() = testApplication {
    val t = module("SENDING_ENABLED" to "false")
    install(t)
    requested(t)
    t.worker().processDue()
    val token = assertNotNull(Regex("/request/confirm/([A-Za-z0-9_-]{22})").find(t.mailer.sent.single().textBody)).groupValues[1]
    assertTrue(CONFIRMED_TEXT in confirmRequest(token).bodyAsText())
    t.worker().processDue()
    assertEquals(1, t.mailer.sent.size, "no restaurant mail")
    assertEquals(listOf("queued"), t.outbox.restaurantMails(t.seed.recipient("info@restaurant.ch").id).map { it.status })
    assertEquals(1L, t.requests.countRequestsByAddress("info@restaurant.ch"))
  }

  @Test
  fun theCounterShowsOnNoReactionRowsAndNowhereElseInPublic() = testApplication {
    val t = module()
    install(t)
    t.sentBusiness("owner@silent.ch", "Silent")
    anotherRequest(t.db, t.clock, "owner@silent.ch")
    t.sentBusiness("owner@single.ch", "Single")
    t.clock.advance(Duration.ofDays(31))
    val en = client.get("/no-reaction").bodyAsText()
    assertTrue("2 people have asked." in en && "1 person has asked." in en, en)
    val de = client.get("/no-reaction?lang=de").bodyAsText()
    assertTrue("2 Personen haben schon gefragt." in de && "1 Person hat schon gefragt." in de, de)
    for (path in listOf("/", "/catalogue", "/?lang=de", "/catalogue?lang=de")) {
      // The landing page's mail preview shows a fixed sample count line ("3 Gäste haben schon gefragt"), no real count.
      val body = client.get(path).bodyAsText().replace(Regex("""<section class="mail-preview card card-body">.*?</section>""", RegexOption.DOT_MATCHES_ALL), "")
      for (phrase in listOf("have asked", "has asked", "be the first", "schon gefragt", "sei die erste")) assertFalse(phrase in body, "$path: $phrase")
    }
    // The pick shows it too: an unconfirmed request does not count.
    t.seedPick(address = "owner@silent.ch", name = "Silent")
    request(assertNotNull(lookupIdIn(lookup(osm = "N1").bodyAsText())))
    assertTrue("2 people have asked." in lookup(osm = "N1").bodyAsText())
  }
}
