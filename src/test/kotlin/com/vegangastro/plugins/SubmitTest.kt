package com.vegangastro.plugins

import com.vegangastro.outreach.TerminalFailure
import com.vegangastro.support.ALREADY_CONTACTED_TEXT
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC 3, 6, 11 and X2. */
class SubmitTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun queued() = testApplication {
    install(t)
    val response = submit("info@restaurant.ch", "en")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(QUEUED_TEXT in body)
    assertTrue("Thank you! The request is queued and will be sent once." in body)
    assertTrue("info@restaurant.ch" !in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    val row = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    assertEquals("queued", row.status)
    assertEquals(0, row.attempts)
    assertEquals("en", row.language)
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun honeypotGetsTheQueuedPageByteForByteAndNothingHappens() = testApplication {
    install(t)
    val real = submit("real@restaurant.ch", "de").bodyAsBytes()
    for ((address, language) in listOf("bot@restaurant.ch" to "de", "not an address" to "xx", null to null)) {
      val response = submit(address, language, website = "https://spam.example")
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(real, response.bodyAsBytes())
    }
    assertEquals(1, t.rowCount())
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun honeypotIsCheckedBeforeOrigin() = testApplication {
    install(t)
    val real = submit("real@restaurant.ch", "de").bodyAsBytes()
    val response = submit("bot@restaurant.ch", website = "x", headers = mapOf("Origin" to "https://evil.ch"))
    assertEquals(HttpStatusCode.OK, response.status)
    assertContentEquals(real, response.bodyAsBytes())
    assertEquals(1, t.rowCount())
  }

  @Test
  fun duplicateVariants() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in submit("info@restaurant.ch").bodyAsText())

    suspend fun assertAlreadyContacted() {
      for (variant in listOf(" Info@Restaurant.CH ", "INFO@RESTAURANT.CH", "info@restaurant.ch")) {
        val response = submit(variant, "en")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(ALREADY_CONTACTED_TEXT in body, variant)
        assertTrue("This address has already been submitted." in body)
        assertTrue("estaurant" !in body, variant)
      }
      assertEquals(1, t.rowCount())
    }

    val id = assertNotNull(t.repo.findByAddress("info@restaurant.ch")).id
    assertAlreadyContacted() // queued
    t.repo.claim(id)
    assertAlreadyContacted() // sending
    t.repo.markSent(id)
    assertAlreadyContacted() // sent
    assertEquals("de", assertNotNull(t.repo.findByAddress("info@restaurant.ch")).language)

    assertTrue(QUEUED_TEXT in submit("failed@restaurant.ch").bodyAsText())
    t.repo.markFailed(assertNotNull(t.repo.findByAddress("failed@restaurant.ch")).id, TerminalFailure.PostData)
    assertTrue(ALREADY_CONTACTED_TEXT in submit(" Failed@Restaurant.ch").bodyAsText())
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
    for ((i, headers) in forbidden.withIndex()) {
      val response = submit("blocked$i@restaurant.ch", headers = headers)
      assertEquals(HttpStatusCode.Forbidden, response.status, headers.toString())
      val body = response.bodyAsText()
      assertTrue("Forbidden" in body && "href=\"/impressum\"" in body)
      assertTrue("blocked$i" !in body)
    }
    assertEquals(0, t.rowCount())

    val allowed = listOf(
      emptyMap(),
      mapOf("Origin" to "https://vegan-gastro.test"),
      mapOf("Origin" to "https://VEGAN-GASTRO.test:443"),
      mapOf("Referer" to "https://vegan-gastro.test/"),
    )
    for ((i, headers) in allowed.withIndex()) {
      val response = submit("ok$i@restaurant.ch", headers = headers)
      assertEquals(HttpStatusCode.OK, response.status, headers.toString())
      assertTrue(QUEUED_TEXT in response.bodyAsText())
    }
    assertEquals(allowed.size.toLong(), t.rowCount())
  }
}
