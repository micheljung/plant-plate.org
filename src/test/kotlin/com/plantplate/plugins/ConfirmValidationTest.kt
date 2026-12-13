package com.plantplate.plugins

import com.plantplate.support.TestModule
import com.plantplate.support.confirm
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AC 2 for the confirm step: a bad or spent confirm gets a 400 page, no row, no mail, and nothing
 * the visitor sent is echoed. A lookup without a usable pick is in [LookupValidationTest].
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

  @Test
  fun badConfirmsGet400AndNothingIsEchoed() = testApplication {
    install(t)
    val id = found("info@restaurant.ch")
    val cases: List<Pair<String?, String?>> = listOf(
      null to "0",
      "" to "0",
      "   " to "0",
      "<script>x" to "0",
      "info@restaurant.ch" to "0",
      id to null,
      id to "",
      id to "x",
    )
    for ((lookupId, match) in cases) {
      val response = confirm(lookupId, match)
      val label = "$lookupId / $match"
      assertEquals(HttpStatusCode.BadRequest, response.status, label)
      val body = response.bodyAsText()
      assertTrue("Search expired" in body, label)
      assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body, label)
      if (!lookupId.isNullOrBlank()) assertTrue(lookupId !in body, label)
      assertTrue("null" !in body, label)
      assertTrue("estaurant" !in body, label)
    }
    assertEquals(0, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun aMissingOrInvalidLanguageGets400WithoutSpendingTheLookup() = testApplication {
    install(t)
    val id = found("info@restaurant.ch")
    for (language in listOf(null, "", "fr", "DE", "de ")) {
      val response = confirm(id, language = language)
      assertEquals(HttpStatusCode.BadRequest, response.status, "$language")
      val body = response.bodyAsText()
      assertTrue("Language missing" in body && "Please choose the language of the e-mail and send the request again." in body, "$language")
      assertTrue("Search expired" !in body, "$language")
      assertTrue(id !in body && "estaurant" !in body && "null" !in body, "$language")
    }
    val german = confirm(id, language = null, path = "/confirm?lang=de")
    assertEquals(HttpStatusCode.BadRequest, german.status)
    val germanBody = german.bodyAsText()
    assertTrue("Sprache fehlt" in germanBody && "Bitte wähle die Sprache der E-Mail und sende die Einladung erneut." in germanBody, germanBody)
    assertEquals(0, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
    // The same lookup id still works with a valid language, with no second search.
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(HttpStatusCode.OK, confirm(id, language = "en").status)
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
    val response = confirm(found("info@Café-Zürich.CH"))
    assertEquals(HttpStatusCode.OK, response.status)
    assertNotNull(t.repo.findByAddress("info@xn--caf-zrich-d4a5s.ch"))
    assertEquals(1, t.rowCount())
  }
}
