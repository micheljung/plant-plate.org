package com.plantplate.plugins

import com.plantplate.outreach.MailKind
import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.pickForLanguage
import com.plantplate.support.request
import com.plantplate.support.requestBasket
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `POST /request` with several lookup ids and the confirm-all page. */
class BasketRequestTest {
  private val t = TestModule("DAILY_QUEUE_CAP" to "3", "ADMIN_QUEUE_RESERVE" to "0", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  private suspend fun ApplicationTestBuilder.picks(count: Int, from: Int = 1, country: String? = "DE"): List<String> =
    (from until from + count).map { n ->
      t.seedPick("N$n", address = "info@r$n.ch", name = "Place $n", country = country)
      pickForLanguage("N$n")
    }

  @Test
  fun aBasketIsStoredUnderOneConfirmLinkThatListsEveryPlace() = testApplication {
    install(t)
    val response = requestBasket(picks(3), language = null)
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(CHECK_INBOX_TEXT in response.bodyAsText())
    assertEquals(3L, t.requestCount())
    val token = assertNotNull(t.lastConfirmToken())
    val page = client.get("/request/confirm/$token").bodyAsText()
    for (n in 1..3) assertTrue("Place $n" in page, page)
    assertTrue("Confirm all" in page)
    assertTrue(token !in page)
    val thanks = confirmRequest(token)
    assertEquals(HttpStatusCode.OK, thanks.status)
    assertTrue("Requests confirmed: 3." in thanks.bodyAsText())
    for (n in 1..3) assertNotNull(t.repo.findByAddress("info@r$n.ch"))
    assertEquals(3, t.outbox.countQueued(MailKind.Restaurant))
  }

  @Test
  fun moreThanTenIdsAreRefusedAndNothingIsSpent() = testApplication {
    install(t)
    val ids = picks(2)
    val response = requestBasket(ids + (1..9).map { "x$it" })
    assertEquals(HttpStatusCode.BadRequest, response.status)
    assertTrue("at most 10 places" in response.bodyAsText())
    assertEquals(0L, t.requestCount())
    assertEquals(HttpStatusCode.OK, requestBasket(ids).status)
    assertEquals(2L, t.requestCount())
  }

  @Test
  fun aDeadIdAnswersItsPositionAndSpendsNothing() = testApplication {
    install(t)
    val ids = picks(2)
    val response = requestBasket(listOf(ids[0], "A".repeat(22), ids[1]), headers = mapOf("X-VG-Fragment" to "1"))
    assertEquals(HttpStatusCode.BadRequest, response.status)
    assertTrue("data-vg-expired=\"1\"" in response.bodyAsText())
    assertEquals(0L, t.requestCount())
    assertEquals(HttpStatusCode.OK, requestBasket(ids).status)
    assertEquals(2L, t.requestCount())
  }

  @Test
  fun aPlaceWithoutAHintNeedsTheLanguageAndTheOthersKeepTheirs() = testApplication {
    install(t)
    val ids = picks(1) + picks(1, from = 2, country = null)
    assertEquals(HttpStatusCode.BadRequest, requestBasket(ids, language = null).status)
    assertEquals(HttpStatusCode.BadRequest, requestBasket(ids, email = "nope").status)
    assertEquals(0L, t.requestCount())
    assertEquals(HttpStatusCode.OK, requestBasket(ids, language = "en").status)
    confirmRequest(assertNotNull(t.lastConfirmToken()))
    assertEquals("de", t.repo.findByAddress("info@r1.ch")?.language)
    assertEquals("en", t.repo.findByAddress("info@r2.ch")?.language)
  }

  @Test
  fun theDailyCapAnswersPartlyConfirmedAndTheLinkFinishesLater() = testApplication {
    install(t)
    assertEquals(HttpStatusCode.OK, request(picks(1, from = 9).single()).status)
    confirmRequest(assertNotNull(t.lastConfirmToken()))
    requestBasket(picks(3))
    val token = assertNotNull(t.lastConfirmToken())
    val partial = confirmRequest(token)
    assertEquals(HttpStatusCode.OK, partial.status)
    assertTrue("2 of 3 requests are confirmed." in partial.bodyAsText())
    assertEquals(3, t.outbox.countQueued(MailKind.Restaurant))
    assertTrue("Already confirmed" in client.get("/request/confirm/$token").bodyAsText())
    t.clock.advance(Duration.ofHours(15))
    assertTrue("Requests confirmed: 3." in confirmRequest(token).bodyAsText())
    assertEquals(4, t.outbox.countQueued(MailKind.Restaurant))
  }

  private fun tags(body: String, attribute: String) = Regex("<[^>]*\\s$attribute(=|\\s|>)[^>]*>").findAll(body).map { it.value }.toList()

  @Test
  fun theLandingPageCarriesAHiddenBasketWithoutAnEmailOrLanguageField() = testApplication {
    install(t)
    val body = client.get("/").bodyAsText()
    val box = tags(body, "data-vg-max").single()
    assertTrue("id=\"vg-basket\"" in box && "hidden" in box && "data-vg-max=\"10\"" in box, box)
    assertTrue("action=\"/request\"" in body)
    assertTrue("type=\"email\"" !in body && "name=\"language\"" !in body, body)
  }

  @Test
  fun theRequestStepOffersTheHiddenAddButtonAndTheAnswersMarkTheirState() = testApplication {
    install(t)
    t.seedPick("N1", country = "DE")
    val step = lookup(osm = "N1", headers = mapOf("X-VG-Fragment" to "1")).bodyAsText()
    val add = tags(step, "data-vg-add").single()
    assertTrue("hidden" in add && "data-vg-ref=\"N1\"" in add && "data-vg-language=\"de\"" in add, add)
    val id = assertNotNull(Regex("data-vg-lookup-id=\"([^\"]+)\"").find(add)).groupValues[1]
    val sent = requestBasket(listOf(id), headers = mapOf("X-VG-Fragment" to "1")).bodyAsText()
    assertTrue("data-vg-sent" in sent, sent)
  }

  @Test
  fun aPostedLanguageNeverBecomesThePlacesHint() = testApplication {
    install(t)
    val id = picks(1, country = null).single()
    val again = request(id, email = "nope", language = "en", headers = mapOf("X-VG-Fragment" to "1")).bodyAsText()
    val add = tags(again, "data-vg-add").single()
    assertTrue("data-vg-language=\"\"" in add, add)
  }
}
