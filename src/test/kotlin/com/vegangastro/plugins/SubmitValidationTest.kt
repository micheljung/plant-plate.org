package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC 2: invalid submissions get a 400 page, no row, no mail, and the input is never echoed. */
class SubmitValidationTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100", "EXTRA_JUNK_DOMAINS" to "wegwerf.ch")

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun invalidAddressesAndLanguagesGet400() = testApplication {
    install(t)
    val cases: List<Pair<String?, String?>> = listOf(
      null to "de",
      "" to "de",
      "   " to "de",
      "a@" to "de",
      "a b@c.de" to "de",
      "a@@b.ch" to "de",
      ("a".repeat(250) + "@b.ch") to "de",
      "info+promo@restaurant.ch" to "de",
      "jösé@r.ch" to "de",
      "info@example.com" to "de",
      "info@wegwerf.ch" to "de",
      "info@restaurant.ch" to null,
      "info@restaurant.ch" to "",
      "info@restaurant.ch" to "fr",
      "info@restaurant.ch" to "DE",
    )
    for ((address, language) in cases) {
      val response = submit(address, language)
      val label = "$address / $language"
      assertEquals(HttpStatusCode.BadRequest, response.status, label)
      val body = response.bodyAsText()
      assertTrue("Invalid input" in body, label)
      assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body, label)
      if (!address.isNullOrBlank()) assertTrue(address !in body, label)
      assertTrue("null" !in body, label)
    }
    assertEquals(0, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun idnAddressIsAcceptedAndStoredAsPunycode() = testApplication {
    install(t)
    val response = submit("info@Café-Zürich.CH", "en")
    assertEquals(HttpStatusCode.OK, response.status)
    val row = assertNotNull(t.repo.findByAddress("info@xn--caf-zrich-d4a5s.ch"))
    assertEquals("en", row.language)
    assertEquals(1, t.rowCount())
  }
}
