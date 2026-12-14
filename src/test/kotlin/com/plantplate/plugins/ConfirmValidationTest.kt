package com.plantplate.plugins

import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import com.plantplate.support.request
import com.plantplate.support.requestAndConfirm
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AC 2 for the request step: a bad or spent request gets a 400 page, no row, no mail, and nothing the
 * visitor sent is echoed. A lookup without a usable pick is in [LookupValidationTest].
 */
class ConfirmValidationTest {
  private val t = TestModule(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
    "EXTRA_JUNK_DOMAINS" to "wegwerf.ch",
  )

  @AfterTest
  fun tearDown() = t.close()

  /** A pick of a place tagged with [address], without a language signal; returns the lookup id. */
  private suspend fun ApplicationTestBuilder.found(address: String): String {
    t.seedPick(address = address)
    return pickForLanguage()
  }

  /**
   * No enumeration: a created request and a refused one (the visitor's open-request limit, or this
   * visitor already confirmed this restaurant) answer byte-identically: status, headers (except `Date`
   * and the rate-limit counters, which change per request whatever the outcome) and body.
   */
  @Test
  fun createdAndRefusedRequestsAnswerIdentically() {
    val m = TestModule(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "MAX_UNCONFIRMED_PER_ADDRESS" to "1",
    )
    try {
      testApplication {
        install(m)
        suspend fun pick(): String {
          m.seedPick(address = "info@restaurant.ch")
          return pickForLanguage()
        }
        suspend fun snapshot(response: HttpResponse): Triple<HttpStatusCode, Map<String, List<String>>, ByteArray> = Triple(
          response.status,
          response.headers.entries()
            .filterNot { (name, _) -> name.equals(HttpHeaders.Date, ignoreCase = true) || name.startsWith("X-RateLimit", ignoreCase = true) }
            .associate { (name, values) -> name.lowercase() to values },
          response.readRawBytes(),
        )
        fun assertSame(expected: Triple<HttpStatusCode, Map<String, List<String>>, ByteArray>, actual: Triple<HttpStatusCode, Map<String, List<String>>, ByteArray>, label: String) {
          assertEquals(expected.first, actual.first, label)
          assertEquals(expected.second, actual.second, label)
          assertTrue(expected.third.contentEquals(actual.third), label)
        }

        // Open-request limit: the second unconfirmed request of one address is refused.
        val created = snapshot(request(pick(), email = "zq1@mailbox.ch"))
        assertEquals(1L, m.requestCount())
        val refusedByLimit = snapshot(request(pick(), email = "zq1@mailbox.ch"))
        assertEquals(1L, m.requestCount(), "refused: nothing stored")
        assertSame(created, refusedByLimit, "open-request limit")

        // Already confirmed by this visitor: a new request for the same restaurant is refused.
        val createdAgain = snapshot(request(pick(), email = "zq2@mailbox.ch"))
        assertEquals(2L, m.requestCount())
        assertEquals(HttpStatusCode.OK, confirmRequest(assertNotNull(m.lastConfirmToken())).status)
        val refusedConfirmed = snapshot(request(pick(), email = "zq2@mailbox.ch"))
        assertEquals(2L, m.requestCount(), "refused: nothing stored")
        assertSame(createdAgain, refusedConfirmed, "already confirmed")
        assertSame(created, createdAgain, "two created requests")
      }
    } finally {
      m.close()
    }
  }

  @Test
  fun badRequestsGet400AndNothingIsEchoed() = testApplication {
    install(t)
    found("info@restaurant.ch")
    val cases: List<String?> = listOf(null, "", "   ", "<script>x", "info@restaurant.ch", "A".repeat(22))
    for (lookupId in cases) {
      val response = request(lookupId)
      val label = "$lookupId"
      assertEquals(HttpStatusCode.BadRequest, response.status, label)
      val body = response.bodyAsText()
      assertTrue("Search expired" in body, label)
      assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body, label)
      if (!lookupId.isNullOrBlank()) assertTrue(lookupId !in body, label)
      assertTrue("null" !in body, label)
      assertTrue("estaurant" !in body, label)
    }
    assertEquals(0L, t.requestCount())
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun anInvalidVisitorAddressGets400WithoutSpendingTheLookupAndIsNeverEchoed() = testApplication {
    install(t)
    val id = found("info@restaurant.ch")
    for (email in listOf(null, "", "zq3nobody", "zq3a..b@mailbox.ch", "zq3x@wegwerf.ch", "zq3x@example.com", "+zq3@gmail.com")) {
      val response = request(id, email = email)
      assertEquals(HttpStatusCode.BadRequest, response.status, "$email")
      val body = response.bodyAsText()
      assertTrue("Check the e-mail address" in body, "$email")
      assertTrue("zq3" !in body && id !in body && "estaurant" !in body && "null" !in body, "$email")
    }
    assertEquals(0L, t.requestCount())
    assertEquals(HttpStatusCode.OK, request(id).status)
    assertEquals(1L, t.requestCount())
  }

  @Test
  fun aMissingOrInvalidLanguageGets400WithoutSpendingTheLookup() = testApplication {
    install(t)
    val id = found("info@restaurant.ch")
    for (language in listOf(null, "", "fr", "DE", "de ")) {
      val response = request(id, language = language)
      assertEquals(HttpStatusCode.BadRequest, response.status, "$language")
      val body = response.bodyAsText()
      assertTrue("Language missing" in body && "Please choose the language of the e-mail and send the request again." in body, "$language")
      assertTrue("Search expired" !in body, "$language")
      assertTrue(id !in body && "estaurant" !in body && "null" !in body, "$language")
    }
    val german = request(id, language = null, path = "/request?lang=de")
    assertEquals(HttpStatusCode.BadRequest, german.status)
    val germanBody = german.bodyAsText()
    assertTrue("Sprache fehlt" in germanBody && "Bitte wähle die Sprache der E-Mail und sende die Anfrage erneut." in germanBody, germanBody)
    assertEquals(0L, t.requestCount())
    assertTrue(t.mailer.attempts.isEmpty())
    // The same lookup id still works with a valid language, with no second search.
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(HttpStatusCode.OK, requestAndConfirm(t, id, language = "en").status)
    assertEquals("en", assertNotNull(t.repo.findByAddress("info@restaurant.ch")).language)
    assertEquals(1, t.rowCount())
    assertEquals(1, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun junkAndExampleAddressesFromThePlaceSourceAreNeverOffered() = testApplication {
    install(t)
    for (junk in listOf("info@example.com", "info@wegwerf.ch", "info+promo@restaurant.ch")) {
      t.seedPick(address = junk)
      val response = lookup(osm = "N1")
      assertTrue(lookupIdIn(response.bodyAsText()) == null, junk)
      assertTrue("Nothing found" in response.bodyAsText(), junk)
    }
    assertEquals(0, t.rowCount())
  }

  @Test
  fun idnAddressIsStoredAsPunycode() = testApplication {
    install(t)
    val response = requestAndConfirm(t, found("info@Café-Zürich.CH"))
    assertEquals(HttpStatusCode.OK, response.status)
    assertNotNull(t.repo.findByAddress("info@xn--caf-zrich-d4a5s.ch"))
    assertEquals(1, t.rowCount())
  }
}
