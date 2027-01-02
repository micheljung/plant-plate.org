package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.support.reject
import com.plantplate.outreach.Business
import com.plantplate.outreach.QueueResult
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.TestModule
import com.plantplate.support.confirmAndComplete
import com.plantplate.support.install
import com.plantplate.support.intake
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC7, AC8, AC9, AC12 (public side): `GET /no-reaction`. */
class NoReactionTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  private fun names(body: String): List<String> =
    Regex("<div class=\"fw-semibold\">([^<]*)</div>").findAll(body).map { it.groupValues[1] }.toList()

  private fun landingCount(body: String, id: String): Long =
    assertNotNull(Regex("id=\"$id\">(\\d+)<").find(body), id).groupValues[1].toLong()

  private suspend fun ApplicationTestBuilder.listed(): List<String> {
    val response = client.get("/no-reaction")
    assertEquals(HttpStatusCode.OK, response.status)
    return names(response.bodyAsText())
  }

  /** A sent business with a submission, left pending or decided as [decision]. */
  private suspend fun submitted(address: String, name: String, decision: String?) {
    val row = t.sentBusiness(address, name)
    assertTrue(t.submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))
    val pending = t.submissions.listPending(100).single { it.name == name }
    when (decision) {
      "approved" -> assertTrue(t.submissions.approve(pending))
      "rejected" -> assertTrue(t.submissions.reject(pending))
    }
  }

  /** A named row that failed with [kind] after the claim. */
  private suspend fun failed(address: String, name: String, kind: TerminalFailure) {
    t.seed.failed(address, kind, business = Business("node/7", name, "Bern", null))
  }

  @Test
  fun appearsExactlyThirtyDaysAfterSending() = testApplication {
    install(t)
    t.sentBusiness("zq8@silent.ch", "Silent Place")
    assertEquals(emptyList(), listed())
    t.clock.advance(Duration.ofDays(29))
    assertEquals(emptyList(), listed(), "+29d")
    t.clock.advance(Duration.ofDays(1).minusMillis(1))
    assertEquals(emptyList(), listed(), "+30d-1ms")
    assertEquals(0, landingCount(client.get("/").bodyAsText(), "no-reaction-count"))
    t.clock.advance(Duration.ofMillis(1))
    assertEquals(listOf("Silent Place"), listed(), "+30d")
    assertEquals(1, landingCount(client.get("/").bodyAsText(), "no-reaction-count"))
  }

  @Test
  fun aPendingOrApprovedSubmissionOptOutDelistingFailureOrMissingNameKeepsABusinessOff() = testApplication {
    install(t)
    t.sentBusiness("zq8a@silent.ch", "Silent Place")
    submitted("zq8b@pending.ch", "Pending Place", null)
    submitted("zq8c@approved.ch", "Approved Place", "approved")
    submitted("zq8d@rejected.ch", "Rejected Place", "rejected")
    val delisted = t.sentBusiness("zq8e@delisted.ch", "Delisted Place")
    assertTrue(t.repo.delist(delisted.id))
    t.sentBusiness("zq8f@legacy.ch", name = null)
    failed("zq8g@postdata.ch", "Post Data Place", TerminalFailure.PostData)
    failed("zq8h@exhausted.ch", "Exhausted Place", TerminalFailure.RetryExhausted)
    // Interrupted: a row left `sending` becomes failed/interrupted.
    t.seed.sending("zq8i@interrupted.ch", business = Business("node/8", "Interrupted Place", null, null))
    assertEquals(1, t.outbox.failInterrupted())
    // Queued but never sent.
    t.seed.queued("zq8j@queued.ch", business = Business("node/9", "Queued Place", null, null))
    // Opted out: never mailed again, not listed, and not on the no-reaction list.
    val optedOut = t.sentBusiness("zq8k@optout.ch", "Opted Out Place")
    assertTrue(t.repo.optOut(optedOut.upload_token))

    t.clock.advance(Duration.ofDays(60))
    // A rejected proof is no answer: the business is back on the list.
    assertEquals(listOf("Rejected Place", "Silent Place"), listed())
    val catalogue = names(client.get("/catalogue").bodyAsText())
    assertEquals(listOf("Approved Place"), catalogue, "pending, rejected and opted-out ones are not in the catalogue")
    val landing = client.get("/").bodyAsText()
    assertEquals(2, landingCount(landing, "no-reaction-count"))
    assertEquals(1, landingCount(landing, "catalogue-count"))
    assertEquals(7, landingCount(landing, "sent-count"), "delisted, nameless and opted-out rows still count as sent")
  }

  @Test
  fun neutralWordingNoDatesNoAddresses() = testApplication {
    install(t)
    val row = t.sentBusiness("zq8@silent.ch", "Silent Place")
    t.clock.advance(Duration.ofDays(31))
    val en = client.get("/no-reaction").bodyAsText()
    assertTrue("<h1 class=\"h3 mb-3\">No reply received</h1>" in en, en)
    assertTrue("We wrote to these businesses at least 30 days ago and have not heard back yet." in en)
    val de = client.get("/no-reaction?lang=de").bodyAsText()
    assertTrue("Keine Rückmeldung erhalten" in de && "Diese Betriebe haben wir vor mindestens 30 Tagen angeschrieben und bisher keine Antwort erhalten." in de, de)
    for (body in listOf(en, de)) {
      assertEquals(listOf("Silent Place"), names(body))
      for (secret in listOf("@", "zq8", row.upload_token, assertNotNull(row.pixel_token), "2026-", "2027-", "<time", "sent_at")) {
        assertFalse(secret in body, secret)
      }
      assertTrue("rel=\"nofollow noopener noreferrer\">example.org</a>" in body)
    }
    assertTrue("href=\"/impressum\"" in en.substringAfter("id=\"removal\"").substringBefore("</p>"))
    assertTrue("href=\"/impressum?lang=de\"" in de.substringAfter("id=\"removal\"").substringBefore("</p>"))
  }

  @Test
  fun pagesHoldFiftyRowsOrderedByName() = testApplication {
    install(t)
    for (i in 51 downTo 1) t.sentBusiness("zq8-$i@b$i.ch", "Place %02d".format(i))
    t.clock.advance(Duration.ofDays(30))
    val first = client.get("/no-reaction").bodyAsText()
    assertEquals((1..50).map { "Place %02d".format(it) }, names(first))
    assertTrue("href=\"/no-reaction?page=1\"" in first)
    assertEquals(listOf("Place 51"), names(client.get("/no-reaction?page=1").bodyAsText()))
    assertEquals(51, landingCount(client.get("/").bodyAsText(), "no-reaction-count"))
  }

  /**
   * AC13: an admin-queued restaurant mailed 40 days ago and named by a visitor confirm today is listed
   * only 30 days after the first sent mail of a visitor request, never by the old admin mail.
   */
  @Test
  fun aFormerlyNamelessRestaurantIsDatedByItsFirstVisitorRequestedMail() = testApplication {
    install(t)
    assertEquals(QueueResult.Queued, t.requests.createAdmin("zq8@named-later.ch", "de"))
    t.seed.send("zq8@named-later.ch")
    t.clock.advance(Duration.ofDays(40))
    val token = checkNotNull(t.requests.intake("v@mailbox.ch", "zq8@named-later.ch", business = Business("node/5", "Named Later", "Thun", null)))
    t.requests.confirmAndComplete(token)
    val recipient = checkNotNull(t.repo.findByAddress("zq8@named-later.ch"))
    assertEquals("Named Later", recipient.business_name)
    assertEquals(emptyList(), listed(), "the 40-day-old admin mail does not date it")

    val visitorMail = t.outbox.restaurantMails(recipient.id).last().id
    t.clock.advance(Duration.ofDays(1))
    assertTrue(t.outbox.claim(visitorMail) && t.outbox.markSent(visitorMail))
    t.clock.advance(Duration.ofDays(29))
    assertEquals(emptyList(), listed(), "+29d after the visitor-requested mail")
    assertEquals(0, landingCount(client.get("/").bodyAsText(), "no-reaction-count"))
    t.clock.advance(Duration.ofDays(1))
    assertEquals(listOf("Named Later"), listed())
    assertEquals(1, landingCount(client.get("/").bodyAsText(), "no-reaction-count"))
  }

  /** AC8: a chain row shows no city but the summed count. */
  @Test
  fun aChainRowShowsNoCityAndTheSummedCount() = testApplication {
    install(t)
    t.seed.sent("zq8@kette.ch", business = Business("node/1", "Kette", "Bern", null))
    t.seed.enqueue("zq8@kette.ch", business = Business("node/2", "Kette", "Zürich", null))
    t.seed.sent("zq8@twice.ch", business = Business("node/3", "Twice", "Basel", null))
    t.seed.enqueue("zq8@twice.ch", business = Business("node/3", "Twice", "Basel", null))
    t.clock.advance(Duration.ofDays(30))
    val body = client.get("/no-reaction").bodyAsText()
    assertEquals(listOf("Kette", "Twice"), names(body))
    assertFalse("Bern" in body || "Zürich" in body, body)
    assertTrue("Basel" in body)
    assertEquals(2, Regex("2 people have asked").findAll(body).count(), body)
  }
}
