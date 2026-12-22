package com.plantplate.plugins

import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.support.TestModule
import com.plantplate.support.details
import com.plantplate.support.install
import com.plantplate.support.pickForLanguage
import com.plantplate.support.requestAndConfirm
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `POST /details`: the picked place's public facts without any address lookup, and the imported-place guards. */
class DetailsTest {
  private val modules = mutableListOf<TestModule>()

  private val roomy = arrayOf(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
    "DETAILS_RATE_LIMIT_PER_HOUR" to "100",
    "DETAILS_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  private fun module(vararg overrides: Pair<String, String>): TestModule = TestModule(*roomy, *overrides).also { modules += it }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private val n1 = OsmRef.parse("N1")!!
  private val n5 = OsmRef.parse("N5")!!
  private val fragment = mapOf("X-VG-Fragment" to "1")

  private fun TestModule.seedDetails(
    ref: OsmRef = n1,
    name: String? = "Zq7Veggie",
    website: String? = "https://veggie.example.ch/",
    email: String? = null,
    lat: Double? = 47.37691,
    lon: Double? = 8.54169,
  ) {
    placeSource.details[ref] = OsmPlace("node/${ref.id}", name, website, email, street = "Sihlstrasse 28", place = "Zürich", lat = lat, lon = lon)
  }

  private suspend fun ApplicationTestBuilder.metrics(): String = client.get("/metrics-micrometer").bodyAsText()

  @Test
  fun aFoundPlaceShowsItsFactsWithoutScrapingOrStoringAnything() = testApplication {
    val t = module()
    t.seedDetails()
    install(t)
    val response = details(osm = "N1", headers = fragment)
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("1", response.headers["X-VG-Fragment"])
    assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
    val body = response.bodyAsText()
    assertTrue(body.startsWith("<div class=\"vg-pick-step\">") && "<div class=\"vg-details\" data-vg-lat=\"47.37691\" data-vg-lon=\"8.54169\">" in body, body)
    assertTrue("Zq7Veggie" in body && "Sihlstrasse 28, Zürich" in body && ">veggie.example.ch<" in body, body)
    assertTrue("No requests yet" in body && "data-vg-lookup" in body && "Make a request" in body, body)
    assertTrue("https://www.openstreetmap.org/node/1" in body, body)
    assertFalse("<html" in body || "<script" in body || "data-vg-retry" in body || "name=\"lookup\"" in body, body)
    assertEquals(1, t.placeSource.findDetailsCalls.get())
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue(t.scraper.calls.isEmpty())
    assertEquals(0, t.rowCount())
    assertEquals(0, t.requestCount())
    assertTrue("details_total{outcome=\"found\"} 1.0" in metrics())
  }

  @Test
  fun aFullPageRequestAnswersAPageWithoutTheFragmentHeader() = testApplication {
    val t = module()
    t.seedDetails()
    install(t)
    val response = details(osm = "N1")
    assertEquals(HttpStatusCode.OK, response.status)
    assertNull(response.headers["X-VG-Fragment"])
    assertTrue("X-VG-Fragment" in response.headers.getAll(HttpHeaders.Vary).orEmpty().joinToString(), "Vary")
    val body = response.bodyAsText()
    assertTrue("<html" in body && "Zq7Veggie" in body && "vg-details" in body, body)
  }

  @Test
  fun aPostedNameIsNeverEchoed() = testApplication {
    val t = module()
    t.seedDetails()
    install(t)
    for (h in listOf(fragment, emptyMap())) {
      assertFalse("Zq9Typed" in details(osm = "N1", name = "Zq9Typed", headers = h).bodyAsText())
      assertFalse("Zq9Typed" in details(osm = "N999", name = "Zq9Typed", headers = h).bodyAsText())
      assertFalse("Zq9Typed" in details(osm = "bad", name = "Zq9Typed", headers = h).bodyAsText())
    }
  }

  @Test
  fun aTaglessPlaceHasNoLookupButtonButANeutralNote() = testApplication {
    val t = module()
    t.seedDetails(website = null, email = null)
    install(t)
    val body = details(osm = "N1", headers = fragment).bodyAsText()
    assertTrue("Zq7Veggie" in body && "OpenStreetMap has no contact details" in body, body)
    assertFalse("data-vg-lookup" in body, body)
  }

  @Test
  fun anEmailTagAloneOffersTheLookupButNeverShowsTheAddress() = testApplication {
    val t = module()
    t.seedDetails(website = null, email = "zq7tag@veggie.example.ch")
    install(t)
    val body = details(osm = "N1", headers = fragment).bodyAsText()
    assertTrue("data-vg-lookup" in body, body)
    assertFalse("zq7tag" in body || "@" in body, body)
  }

  @Test
  fun aPlaceWithoutCoordinatesOmitsThePointAttributes() = testApplication {
    val t = module()
    t.seedDetails(lat = null, lon = null)
    install(t)
    val body = details(osm = "N1", headers = fragment).bodyAsText()
    assertTrue("<div class=\"vg-details\">" in body, body)
  }

  @Test
  fun anUnknownOrNamelessPlaceIsNotFound() = testApplication {
    val t = module()
    t.seedDetails(ref = n5, name = null)
    install(t)
    for (osm in listOf("N999", "N5")) {
      val response = details(osm = osm, headers = fragment)
      assertEquals(HttpStatusCode.NotFound, response.status, osm)
      assertTrue("Nothing found" in response.bodyAsText())
    }
    assertTrue("details_total{outcome=\"not_found\"} 2.0" in metrics())
  }

  @Test
  fun noPickOrABadRefAnswers400AndFetchesNothing() = testApplication {
    val t = module()
    install(t)
    for (osm in listOf(null, "", "x1", "N0")) {
      val response = details(osm = osm, headers = fragment)
      assertEquals(HttpStatusCode.BadRequest, response.status, osm)
      assertTrue("Please pick a suggestion" in response.bodyAsText())
    }
    assertEquals(0, t.placeSource.findDetailsCalls.get())
    assertTrue("details_total{outcome=\"invalid\"} 4.0" in metrics())
  }

  @Test
  fun theHoneypotAnswersNotFoundAndFetchesNothing() = testApplication {
    val t = module()
    t.seedDetails()
    install(t)
    val response = details(osm = "N1", website = "http://spam.example", headers = fragment)
    assertTrue("Zq7Veggie" !in response.bodyAsText())
    assertEquals(0, t.placeSource.findDetailsCalls.get())
  }

  @Test
  fun aCrossSiteFragmentFetchIsForbiddenAndFetchesNothing() = testApplication {
    val t = module()
    t.seedDetails()
    install(t)
    val response = details(osm = "N1", headers = fragment + ("Sec-Fetch-Site" to "cross-site"))
    assertEquals(HttpStatusCode.Forbidden, response.status)
    val foreign = details(osm = "N1", headers = mapOf("Origin" to "https://evil.example"))
    assertEquals(HttpStatusCode.Forbidden, foreign.status)
    assertEquals(0, t.placeSource.findDetailsCalls.get())
  }

  @Test
  fun aPausedLookupAnswers503AndFetchesNothing() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "0")
    t.seedDetails()
    install(t)
    val response = details(osm = "N1", headers = fragment)
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Temporarily unavailable" in response.bodyAsText())
    assertEquals(0, t.placeSource.findDetailsCalls.get())
    assertTrue("details_total{outcome=\"paused\"} 1.0" in metrics())
  }

  @Test
  fun theGlobalBudgetIsChargedOncePerFetchAndASpentBudgetAnswers503() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    t.seedDetails()
    t.seedDetails(ref = n5)
    install(t)
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = fragment).status)
    val second = details(osm = "N5", headers = fragment)
    assertEquals(HttpStatusCode.ServiceUnavailable, second.status)
    assertTrue("details_total{outcome=\"global_limited\"} 1.0" in metrics())
  }

  @Test
  fun aBusyOverpassLockAnswers503WithoutChargingTheBudget() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    t.seedDetails()
    t.placeSource.lockHeld = true
    install(t)
    assertEquals(HttpStatusCode.ServiceUnavailable, details(osm = "N1", headers = fragment).status)
    assertTrue("details_total{outcome=\"lock_busy\"} 1.0" in metrics())
    // The one budget token is still there.
    t.placeSource.lockHeld = false
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = fragment).status)
  }

  @Test
  fun thePerClientAndPerNetworkLimitsAnswer429() = testApplication {
    val client = module("DETAILS_RATE_LIMIT_PER_HOUR" to "2")
    client.seedDetails()
    install(client)
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = fragment).status)
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = fragment).status)
    val limited = details(osm = "N1", headers = fragment)
    assertEquals(HttpStatusCode.TooManyRequests, limited.status)
    assertEquals("1", limited.headers["X-VG-Fragment"])
  }

  @Test
  fun thePerNetworkLimitAnswers429() = testApplication {
    val t = module("DETAILS_NET_RATE_LIMIT_PER_HOUR" to "1")
    t.seedDetails()
    install(t)
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = fragment).status)
    assertEquals(HttpStatusCode.TooManyRequests, details(osm = "N1", headers = fragment).status)
  }

  @Test
  fun theCountComesFromTheConfirmedRequestsOfTheRef() = testApplication {
    val t = module()
    t.seedPick("N1")
    install(t)
    requestAndConfirm(t, pickForLanguage("N1"))
    t.seedDetails()
    val body = details(osm = "N1", headers = fragment).bodyAsText()
    assertTrue("1 person has asked." in body, body)
  }

  @Test
  fun anImportedPlaceShowsItsLabelNoLookupButtonAndNeverTheWordVegan() = testApplication {
    val t = module()
    runBlocking {
      t.osmListings.upsert("node/1", "CH", "Zq7Veggie", "Zürich", null, "only", 1)
      t.osmListings.upsert("node/5", "CH", "Zq7Veggie", "Zürich", null, "yes", 1)
    }
    t.seedDetails(email = "zq7tag@veggie.example.ch")
    t.seedDetails(ref = n5, email = "zq7tag@veggie.example.ch")
    install(t)
    for ((osm, text) in listOf("N1" to "purely plant-based", "N5" to "offers plant-based options")) {
      for (h in listOf(fragment, emptyMap())) {
        val body = details(osm = osm, headers = h).bodyAsText()
        assertTrue(text in body, body)
        assertFalse("data-vg-lookup" in body || "Make a request" in body, body)
        assertFalse("vegan" in body.lowercase(), body)
      }
    }
    val de = details(osm = "N1", path = "/details?lang=de", headers = fragment).bodyAsText()
    assertTrue("rein pflanzlich" in de && "vegan" !in de.lowercase(), de)
    assertTrue("details_total{outcome=\"listed\"} 5.0" in metrics())
  }

  @Test
  fun aDelistedImportedPlaceHasNoLabelAndTheButtonReturns() = testApplication {
    val t = module()
    runBlocking {
      t.osmListings.upsert("node/1", "CH", "Zq7Veggie", "Zürich", null, "only", 1)
      t.osmListings.delist("node/1")
    }
    t.seedDetails()
    install(t)
    val body = details(osm = "N1", headers = fragment).bodyAsText()
    assertTrue("data-vg-lookup" in body && "purely plant-based" !in body, body)
  }

  /** AC9c: a chain's requested ref shows the summed count on `/details` as on the pin; an unrequested location shows 0. */
  @Test
  fun anUnrequestedLocationOfAChainShows0WhileARequestedOneShowsTheSum() = testApplication {
    val t = module("TILES_BASE_URL" to "https://tiles.example.org/plant-plate")
    val web = "https://kette.example.ch/"
    runBlocking {
      t.seed.sent("zq7@kette.ch", business = com.plantplate.outreach.Business("node/1", "Kette", "Bern", web))
      t.seed.enqueue("zq7@kette.ch", business = com.plantplate.outreach.Business("node/2", "Kette", "Zürich", web))
    }
    t.seedDetails(ref = OsmRef.parse("N2")!!)
    t.seedDetails(ref = OsmRef.parse("N3")!!)
    install(t)
    val two = details(osm = "N2", headers = fragment).bodyAsText()
    assertTrue("2 people have asked." in two, two)
    val pin = Json.parseToJsonElement(client.get("/map/counts.json").bodyAsText()).jsonObject.getValue("node/2").jsonObject
    assertEquals(2L, pin.getValue("n").jsonPrimitive.long)
    assertTrue("2 people have asked." !in details(osm = "N3", headers = fragment).bodyAsText(), "unrequested location shows 0")
  }
}
