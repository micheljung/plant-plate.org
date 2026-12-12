package com.plantplate.plugins

import com.plantplate.db.Recipient
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.ALREADY_CONTACTED_TEXT
import com.plantplate.support.QUEUED_TEXT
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
      mapOf("Referer" to "https://plant-plate.test.evil.ch/"),
      // Origin decides when present, even if Referer would pass.
      mapOf("Origin" to "https://evil.ch", "Referer" to "https://plant-plate.test/"),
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
      mapOf("Origin" to "https://plant-plate.test"),
      mapOf("Origin" to "https://PLANT-PLATE.test:443"),
      mapOf("Referer" to "https://plant-plate.test/"),
    )
    for ((i, headers) in allowed.withIndex()) {
      val response = confirm(found("ok$i@restaurant.ch"), headers = headers)
      assertEquals(HttpStatusCode.OK, response.status, headers.toString())
      assertTrue(QUEUED_TEXT in response.bodyAsText())
    }
    assertEquals(allowed.size.toLong(), t.rowCount())
  }

  /** The four business columns of [row]: osm_ref, business_name, business_city, business_website. */
  private fun business(row: Recipient?): List<String?> =
    assertNotNull(row).let { listOf(it.osm_ref, it.business_name, it.business_city, it.business_website) }

  /** A name-path lookup of [place] (typed city [city]) and the confirm of its one match. */
  private suspend fun ApplicationTestBuilder.confirmPlace(place: OsmPlace, city: String = "Zürich"): String {
    t.placeSource.places = listOf(place)
    val id = assertNotNull(lookupIdIn(lookup(name = place.name, city = city).bodyAsText()), place.website.toString())
    return confirm(id).bodyAsText()
  }

  @Test
  fun theNamePathStoresTheBusiness() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in confirmPlace(OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch", place = "Zürich")))
    val row = t.repo.findByAddress("info@hiltl.ch")
    assertEquals(listOf("node/1", "Hiltl", "Zürich", "https://hiltl.ch/"), business(row))
    assertNull(assertNotNull(row).delisted_at)
  }

  @Test
  fun theTypedCityIsTheFallbackForAMissingAddrCity() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in confirmPlace(OsmPlace("way/2", "Tibits", null, "info@tibits.ch"), city = " Bern "))
    assertEquals(listOf("way/2", "Tibits", "Bern", null), business(t.repo.findByAddress("info@tibits.ch")))
  }

  @Test
  fun theResolvePathStoresTheBusinessWithoutATypedCity() = testApplication {
    install(t)
    t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch")
    val response = lookup(city = null, country = null, osm = "N1")
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(QUEUED_TEXT in confirm(assertNotNull(lookupIdIn(response.bodyAsText()))).bodyAsText())
    assertEquals(listOf("node/1", "Hiltl", null, "https://hiltl.ch/"), business(t.repo.findByAddress("info@hiltl.ch")))

    t.placeSource.byId[OsmRef.parse("N2")!!] = OsmPlace("node/2", "Tibits", null, "info@tibits.ch", place = "Basel")
    confirm(assertNotNull(lookupIdIn(lookup(city = null, country = null, osm = "N2").bodyAsText())))
    assertEquals(listOf("node/2", "Tibits", "Basel", null), business(t.repo.findByAddress("info@tibits.ch")))
  }

  @Test
  fun theWebsiteIsStoredOnlyByRuleW() = testApplication {
    install(t)
    val base = "https://hiltl.ch/"
    val max = base + "a".repeat(500 - base.length)
    val tooLong = max + "a"
    confirmPlace(OsmPlace("node/1", "Max", max, "max@hiltl.ch"))
    assertEquals(max, business(t.repo.findByAddress("max@hiltl.ch"))[3])
    confirmPlace(OsmPlace("node/3", "Http", "http://hiltl.ch/menu", "http@hiltl.ch"))
    assertEquals("http://hiltl.ch/menu", business(t.repo.findByAddress("http@hiltl.ch"))[3])

    // Not http(s), too long or unparsable: the business is stored without a website.
    for ((i, junk) in listOf("javascript:alert(1)", "ftp://hiltl.ch/", tooLong, "not a url").withIndex()) {
      assertTrue(QUEUED_TEXT in confirmPlace(OsmPlace("node/1$i", "Junk", junk, "junk$i@hiltl.ch")), junk)
      assertEquals(listOf("node/1$i", "Junk", "Zürich", null), business(t.repo.findByAddress("junk$i@hiltl.ch")), junk)
    }
  }

  @Test
  fun alreadyContactedKeepsTheFirstBusiness() = testApplication {
    install(t)
    confirmPlace(OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch", place = "Zürich"))
    val first = business(t.repo.findByAddress("info@hiltl.ch"))
    val body = confirmPlace(OsmPlace("node/2", "Hiltl Akademie", "https://hiltl.ch/akademie", "info@hiltl.ch", place = "Bern"))
    assertTrue(ALREADY_CONTACTED_TEXT in body)
    assertEquals(first, business(t.repo.findByAddress("info@hiltl.ch")))
    assertEquals(1, t.rowCount())
  }
}
