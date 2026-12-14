package com.plantplate.plugins

import com.plantplate.db.Recipient
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.TestModule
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The request and confirm result pages behind `POST /request` and `POST /request/confirm/{token}`: what
 * a confirmed request looks like to the visitor and to the repository. Routes and spent ids are in
 * [LookupTest], the link pages in [RequestConfirmTest]; a lookup without a usable pick is in
 * [LookupValidationTest].
 */
class ConfirmTest {
  private val t = TestModule(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  @AfterTest
  fun tearDown() = t.close()

  /** One pick that finds [address] on an OSM tag and asks for the language; returns the lookup id. */
  private suspend fun ApplicationTestBuilder.found(address: String): String {
    t.seedPick(address = address)
    return pickForLanguage()
  }

  @Test
  fun queued() = testApplication {
    install(t)
    val response = requestAndConfirm(t, found("info@restaurant.ch"), language = "en")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(CONFIRMED_TEXT in body)
    assertTrue("1 person has asked." in body)
    assertTrue("info@restaurant.ch" !in body && "estaurant" !in body && "@" !in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
    assertEquals("en", assertNotNull(t.repo.findByAddress("info@restaurant.ch")).language)
    val mail = t.seed.mail("info@restaurant.ch")
    assertEquals("queued", mail.status)
    assertEquals(0, mail.attempts)
    assertTrue(t.mailer.attempts.isEmpty())
  }

  @Test
  fun aRequestStoresOneUnconfirmedRequestAndItsConfirmMailOnly() = testApplication {
    install(t)
    val response = request(found("info@restaurant.ch"), email = "zq1visitor+tag@mailbox.ch")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(CHECK_INBOX_TEXT in body)
    assertTrue("zq1visitor" !in body && "mailbox" !in body && "@" !in body && "estaurant" !in body)
    assertEquals(1L, t.requestCount())
    assertEquals(0L, t.rowCount(), "no recipient before the confirm")
    assertEquals(0L, t.requests.countRequestsByAddress("info@restaurant.ch"))
  }

  @Test
  fun honeypotIsCheckedBeforeOrigin() = testApplication {
    install(t)
    val real = request(found("real@restaurant.ch")).bodyAsBytes()
    val id = found("bot@restaurant.ch")
    val response = request(id, website = "x", headers = mapOf("Origin" to "https://evil.ch"))
    assertEquals(HttpStatusCode.OK, response.status)
    assertContentEquals(real, response.bodyAsBytes())
    assertEquals(1L, t.requestCount())
    assertEquals(HttpStatusCode.OK, request(id).status, "the honeypot did not spend the lookup")
    assertEquals(2L, t.requestCount())
  }

  @Test
  fun everyVisitorCountsOnceAndAddressVariantsAreOneRestaurant() = testApplication {
    install(t)
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, found(" Info@Restaurant.CH "), email = "a@mailbox.ch").bodyAsText())
    // The same visitor again (another spelling of the address): the same neutral page, nothing counted.
    val again = request(found("INFO@RESTAURANT.CH"), email = "A@Mailbox.ch")
    assertEquals(HttpStatusCode.OK, again.status)
    assertTrue(CHECK_INBOX_TEXT in again.bodyAsText())
    assertEquals(1L, t.requestCount())

    // Two more visitors: one restaurant, three requests, three restaurant mails.
    for ((i, variant) in listOf("info@restaurant.ch", " Info@Restaurant.CH ").withIndex()) {
      val body = requestAndConfirm(t, found(variant), language = "en", email = "b$i@mailbox.ch").bodyAsText()
      assertTrue("${i + 2} people have asked." in body, variant)
      assertTrue("estaurant" !in body, variant)
    }
    assertEquals(1L, t.rowCount())
    assertEquals(3L, t.requests.countRequestsByAddress("info@restaurant.ch"))
    val recipient = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    assertEquals("de", recipient.language, "the first confirm's language")
    assertEquals(3, t.outbox.restaurantMails(recipient.id).size)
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
      val response = request(id, headers = headers)
      assertEquals(HttpStatusCode.Forbidden, response.status, headers.toString())
      val body = response.bodyAsText()
      assertTrue("Not allowed" in body && "href=\"/impressum\"" in body)
      assertTrue("blocked" !in body)
    }
    assertEquals(0L, t.requestCount())

    val allowed = listOf(
      emptyMap(),
      mapOf("Origin" to "https://plant-plate.test"),
      mapOf("Origin" to "https://PLANT-PLATE.test:443"),
      mapOf("Referer" to "https://plant-plate.test/"),
    )
    for ((i, headers) in allowed.withIndex()) {
      val response = request(found("ok$i@restaurant.ch"), headers = headers)
      assertEquals(HttpStatusCode.OK, response.status, headers.toString())
      assertTrue(CHECK_INBOX_TEXT in response.bodyAsText())
    }
    assertEquals(allowed.size.toLong(), t.requestCount())
  }

  /** The four business columns of [row]: osm_ref, business_name, business_city, business_website. */
  private fun business(row: Recipient?): List<String?> =
    assertNotNull(row).let { listOf(it.osm_ref, it.business_name, it.business_city, it.business_website) }

  /** A pick of [place] (no language signal), a request and its confirm; returns the confirm page. */
  private suspend fun ApplicationTestBuilder.confirmPlace(place: OsmPlace): String {
    t.placeSource.byId[OsmRef.parse("N1")!!] = place
    val id = assertNotNull(lookupIdIn(lookup(osm = "N1", name = place.name).bodyAsText()), place.website.toString())
    return requestAndConfirm(t, id).bodyAsText()
  }

  @Test
  fun aPickStoresTheBusiness() = testApplication {
    install(t)
    assertTrue(CONFIRMED_TEXT in confirmPlace(OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch", place = "Zürich")))
    val row = t.repo.findByAddress("info@hiltl.ch")
    assertEquals(listOf("node/1", "Hiltl", "Zürich", "https://hiltl.ch/"), business(row))
    assertNull(assertNotNull(row).delisted_at)
  }

  @Test
  fun withoutAnAddrCityTheBusinessIsStoredWithoutACity() = testApplication {
    install(t)
    t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch")
    val response = lookup(osm = "N1")
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, assertNotNull(lookupIdIn(response.bodyAsText()))).bodyAsText())
    assertEquals(listOf("node/1", "Hiltl", null, "https://hiltl.ch/"), business(t.repo.findByAddress("info@hiltl.ch")))

    t.placeSource.byId[OsmRef.parse("N2")!!] = OsmPlace("node/2", "Tibits", null, "info@tibits.ch", place = "Basel")
    requestAndConfirm(t, assertNotNull(lookupIdIn(lookup(osm = "N2").bodyAsText())))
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
      assertTrue(CONFIRMED_TEXT in confirmPlace(OsmPlace("node/1$i", "Junk", junk, "junk$i@hiltl.ch")), junk)
      assertEquals(listOf("node/1$i", "Junk", null, null), business(t.repo.findByAddress("junk$i@hiltl.ch")), junk)
    }
  }

  @Test
  fun aFurtherRequestKeepsTheFirstBusiness() = testApplication {
    install(t)
    confirmPlace(OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "info@hiltl.ch", place = "Zürich"))
    val first = business(t.repo.findByAddress("info@hiltl.ch"))
    val body = confirmPlace(OsmPlace("node/2", "Hiltl Akademie", "https://hiltl.ch/akademie", "info@hiltl.ch", place = "Bern"))
    assertTrue(CONFIRMED_TEXT in body && "2 people have asked." in body)
    assertEquals(first, business(t.repo.findByAddress("info@hiltl.ch")))
    assertEquals(1, t.rowCount())
  }
}
