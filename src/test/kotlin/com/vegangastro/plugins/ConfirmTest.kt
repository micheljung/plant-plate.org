package com.vegangastro.plugins

import com.vegangastro.discovery.OsmPlace
import com.vegangastro.outreach.TerminalFailure
import com.vegangastro.support.ALREADY_CONTACTED_TEXT
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.confirm
import com.vegangastro.support.install
import com.vegangastro.support.lookup
import com.vegangastro.support.lookupIdIn
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The queueing result pages behind `POST /confirm` (plan AC 3, 6, 11): what a confirmed address looks
 * like to the visitor and to the repository. Routes, spent ids and the byte-identical honeypot are in
 * [LookupTest]; input validation of the search is in [LookupValidationTest].
 */
class ConfirmTest {
  private val t = TestModule(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  @AfterTest
  fun tearDown() = t.close()

  /** One lookup that finds [address] on an OSM tag; returns the lookup id. */
  private suspend fun ApplicationTestBuilder.found(address: String, language: String = "de"): String {
    t.placeSource.places = listOf(OsmPlace("node/1", "Hiltl", null, address, place = "Zürich"))
    val response = lookup(language = language)
    assertEquals(HttpStatusCode.OK, response.status)
    return assertNotNull(lookupIdIn(response.bodyAsText()))
  }

  @Test
  fun queued() = testApplication {
    install(t)
    val response = confirm(found("info@restaurant.ch", "en"))
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(QUEUED_TEXT in body)
    assertTrue("Thank you!" in body)
    assertTrue("info@restaurant.ch" !in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    val row = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    assertEquals("queued", row.status)
    assertEquals(0, row.attempts)
    assertEquals("en", row.language)
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun honeypotIsCheckedBeforeOrigin() = testApplication {
    install(t)
    val real = confirm(found("real@restaurant.ch")).bodyAsBytes()
    val id = found("bot@restaurant.ch")
    val response = confirm(id, website = "x", headers = mapOf("Origin" to "https://evil.ch"))
    assertEquals(HttpStatusCode.OK, response.status)
    assertContentEquals(real, response.bodyAsBytes())
    assertEquals(1, t.rowCount())
    assertEquals(HttpStatusCode.OK, confirm(id).status, "the honeypot did not spend the lookup")
    assertEquals(2, t.rowCount())
  }

  @Test
  fun foundAddressesAreNormalisedAndDuplicateVariantsAreAlreadyContacted() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in confirm(found(" Info@Restaurant.CH ")).bodyAsText())
    val id = assertNotNull(t.repo.findByAddress("info@restaurant.ch")).id

    suspend fun assertAlreadyContacted() {
      for (variant in listOf("info@restaurant.ch", "INFO@RESTAURANT.CH", " Info@Restaurant.CH ")) {
        val response = confirm(found(variant, "en"))
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(ALREADY_CONTACTED_TEXT in body, variant)
        assertTrue("estaurant" !in body, variant)
      }
      assertEquals(1, t.rowCount())
    }

    assertAlreadyContacted() // queued
    t.repo.claim(id)
    assertAlreadyContacted() // sending
    t.repo.markSent(id)
    assertAlreadyContacted() // sent
    assertEquals("de", assertNotNull(t.repo.findByAddress("info@restaurant.ch")).language)

    assertTrue(QUEUED_TEXT in confirm(found("failed@restaurant.ch")).bodyAsText())
    t.repo.markFailed(assertNotNull(t.repo.findByAddress("failed@restaurant.ch")).id, TerminalFailure.PostData)
    assertTrue(ALREADY_CONTACTED_TEXT in confirm(found(" Failed@Restaurant.ch")).bodyAsText())
    assertEquals(2, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun origin() = testApplication {
    install(t)
    val forbidden = listOf(
      mapOf("Origin" to "https://evil.ch"),
      mapOf("Origin" to "null"),
      mapOf("Origin" to "not a url"),
      mapOf("Referer" to "https://evil.ch/page"),
      mapOf("Referer" to "https://vegan-gastro.test.evil.ch/"),
      // Origin decides when present, even if Referer would pass.
      mapOf("Origin" to "https://evil.ch", "Referer" to "https://vegan-gastro.test/"),
    )
    val id = found("blocked@restaurant.ch")
    for (headers in forbidden) {
      val response = confirm(id, headers = headers)
      assertEquals(HttpStatusCode.Forbidden, response.status, headers.toString())
      val body = response.bodyAsText()
      assertTrue("Forbidden" in body && "href=\"/impressum\"" in body)
      assertTrue("blocked" !in body)
    }
    assertEquals(0, t.rowCount())

    val allowed = listOf(
      emptyMap(),
      mapOf("Origin" to "https://vegan-gastro.test"),
      mapOf("Origin" to "https://VEGAN-GASTRO.test:443"),
      mapOf("Referer" to "https://vegan-gastro.test/"),
    )
    for ((i, headers) in allowed.withIndex()) {
      val response = confirm(found("ok$i@restaurant.ch"), headers = headers)
      assertEquals(HttpStatusCode.OK, response.status, headers.toString())
      assertTrue(QUEUED_TEXT in response.bodyAsText())
    }
    assertEquals(allowed.size.toLong(), t.rowCount())
  }
}
