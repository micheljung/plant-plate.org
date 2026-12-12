package com.plantplate.plugins

import com.plantplate.discovery.OsmPlace
import com.plantplate.support.TestModule
import com.plantplate.support.confirm
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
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
 * the visitor sent is echoed. Search input validation is in [LookupValidationTest].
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

  private suspend fun ApplicationTestBuilder.found(vararg addresses: String): String {
    t.placeSource.places = addresses.mapIndexed { i, a -> OsmPlace("node/$i", "Hiltl", null, a, place = "Zürich") }
    return assertNotNull(lookupIdIn(lookup().bodyAsText()))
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
    assertTrue("Sprache fehlt" in germanBody && "Bitte wählen Sie die Sprache der E-Mail und senden Sie die Anfrage erneut." in germanBody, germanBody)
    assertEquals(0, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
    // The same lookup id still works with a valid language, with no second search.
    assertEquals(1, t.placeSource.findByNameCalls.get())
    assertEquals(HttpStatusCode.OK, confirm(id, language = "en").status)
    assertEquals("en", assertNotNull(t.repo.findByAddress("info@restaurant.ch")).language)
    assertEquals(1, t.rowCount())
    assertEquals(1, t.placeSource.findByNameCalls.get())
  }

  @Test
  fun junkAndExampleAddressesFromThePlaceSourceAreNeverOffered() = testApplication {
    install(t)
    t.placeSource.places = listOf(
      OsmPlace("node/1", "Hiltl", null, "info@example.com", place = "Zürich"),
      OsmPlace("node/2", "Hiltl", null, "info@wegwerf.ch", place = "Zürich"),
      OsmPlace("node/3", "Hiltl", null, "info+promo@restaurant.ch", place = "Zürich"),
    )
    val response = lookup()
    assertTrue(lookupIdIn(response.bodyAsText()) == null, "no match carries a confirm form")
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
