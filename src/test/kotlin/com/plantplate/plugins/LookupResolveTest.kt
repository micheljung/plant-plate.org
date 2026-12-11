package com.plantplate.plugins

import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.GlobalBudgetExhausted
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.ScrapeResult
import com.plantplate.outreach.SubmitResult
import com.plantplate.support.ALREADY_CONTACTED_TEXT
import com.plantplate.support.QUEUED_TEXT
import com.plantplate.support.SUGGEST_SCRIPT_TAG
import com.plantplate.support.TestModule
import com.plantplate.support.confirm
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `POST /lookup` with `osm` (a picked suggestion): resolve, confirm, not-found and the landing-form fallback. */
class LookupResolveTest {
  private val modules = mutableListOf<TestModule>()

  private val roomy = arrayOf(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  private val n1 = OsmRef.parse("N1")!!

  private fun module(vararg overrides: Pair<String, String>, limits: Array<Pair<String, String>> = roomy): TestModule =
    TestModule(*limits, *overrides).also { t ->
      modules += t
      t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", null, "zq7tag@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich")
    }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private suspend fun ApplicationTestBuilder.metrics(): String = client.get("/metrics-micrometer").bodyAsText()

  /** A resolve as the script posts it: `osm`, the picked name and the mail language; no city or country. */
  private suspend fun ApplicationTestBuilder.resolve(osm: String = "N1", name: String? = "Hiltl", language: String? = "de", path: String = "/lookup") =
    lookup(name = name, city = null, country = null, language = language, osm = osm, path = path)

  private fun inputTag(body: String, name: String): String =
    assertNotNull(Regex("""<input[^>]*name="$name"[^>]*>""").find(body), name).value

  @Test
  fun aPickWithAnOsmTagGivesOneConfirmCardAndConfirmQueuesItOnce() = testApplication {
    val t = module()
    install(t)
    val response = resolve(language = "en")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertNull(response.headers[HttpHeaders.SetCookie])
    val body = response.bodyAsText()
    assertEquals(1, Regex("""action="/confirm"""").findAll(body).count(), body)
    assertTrue("Is this the one?" in body, body)
    assertTrue("Hiltl" in body && "Sihlstrasse 28, Zürich" in body, body)
    for (secret in listOf("zq7tag", "@")) assertFalse(secret in body, secret)
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.placeSource.findByNameCalls.get())
    val id = assertNotNull(lookupIdIn(body))
    assertTrue(QUEUED_TEXT in confirm(id).bodyAsText())
    val row = assertNotNull(t.repo.findByAddress("zq7tag@hiltl.ch"))
    assertEquals("queued" to "en", row.status to row.language)
    assertEquals(HttpStatusCode.BadRequest, confirm(id).status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_resolve_total{outcome=\"found\"}" in metrics())
  }

  @Test
  fun aPickWithAWebsiteIsScrapedOnItsOwnDomain() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "de")
    val body = resolve().bodyAsText()
    assertTrue("foo.ch" in body, "the host as text")
    assertFalse("zq7kontakt" in body)
    assertEquals(listOf("https://foo.ch/"), t.scraper.calls)
    assertTrue(QUEUED_TEXT in confirm(assertNotNull(lookupIdIn(body))).bodyAsText())
    assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
  }

  @Test
  fun aForeignDomainScrapeIsNotFoundWithTheWebsiteLinked() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@elsewhere.ch", "de")
    val response = resolve()
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue("<a href=\"https://foo.ch/\" rel=\"noopener noreferrer\">foo.ch</a>" in body, body)
    assertFalse("zq7kontakt" in body)
    assertNull(lookupIdIn(body))
    assertTrue("lookup_resolve_total{outcome=\"not_found_website\"}" in metrics())
    assertEquals(0, t.rowCount())
  }

  @Test
  fun aPlaceWithoutTagsOrAnUnknownIdIsNotFoundWithoutLinks() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[OsmRef.parse("W2")!!] = OsmPlace("way/2", "Hiltl", null, null)
    for (osm in listOf("W2", "R999")) {
      val response = resolve(osm = osm)
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue("Nothing found" in body, body)
      assertFalse("contact form" in body)
      assertNull(lookupIdIn(body))
    }
    assertTrue("lookup_resolve_total{outcome=\"not_found\"} 2.0" in metrics(), metrics())
    assertEquals(0, t.scraper.calls.size)
  }

  @Test
  fun aMalformedRefOrLanguageIs400WithoutAnOverpassCall() = testApplication {
    val t = module()
    install(t)
    for ((osm, language) in listOf("N0" to "de", "node/1" to "de", "n1" to "de", "N1<b>" to "de", "N1" to "fr", "N1" to null)) {
      val response = resolve(osm = osm, language = language)
      assertEquals(HttpStatusCode.BadRequest, response.status, "$osm/$language")
      assertTrue("Invalid input" in response.bodyAsText())
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue("lookup_resolve_total{outcome=\"invalid\"} 6.0" in metrics(), metrics())
  }

  @Test
  fun anEmptyOsmFieldIsTheNameLookupAndStillNeedsACity() = testApplication {
    val t = module()
    install(t)
    assertEquals(HttpStatusCode.BadRequest, lookup(city = null, osm = "").status)
    assertEquals(HttpStatusCode.OK, lookup(osm = "").status)
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertEquals(1, t.placeSource.findByNameCalls.get())
  }

  @Test
  fun everyResolveFailureFallsBackToTheLandingFormWithTheNameKept() {
    val cases = listOf(
      Triple("lock_busy", emptyArray<Pair<String, String>>()) { t: TestModule -> t.placeSource.lockHeld = true },
      Triple("global_limited", emptyArray()) { t: TestModule -> t.placeSource.byIdBehaviour = { throw GlobalBudgetExhausted() } },
      Triple("unavailable", emptyArray()) { t: TestModule -> t.placeSource.byIdBehaviour = { throw DiscoveryException("Overpass returned HTTP 500") } },
      Triple("paused", arrayOf("LOOKUP_GLOBAL_PER_HOUR" to "0")) { _: TestModule -> },
    )
    for ((label, env, arrange) in cases) {
      val t = module(*env)
      testApplication {
        install(t)
        arrange(t)
        val response = resolve(path = "/lookup?lang=en")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, label)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val body = response.bodyAsText()
        assertTrue("We could not check this place just now. Please add the town and search again." in body, body)
        assertTrue("value=\"Hiltl\"" in inputTag(body, "name"), label)
        val city = inputTag(body, "city")
        assertTrue("required" in city && "value=" !in city, city)
        assertTrue("name=\"country\"" in body && "<option value=\"CH\" selected=\"selected\">" in body, label)
        val placeFields = assertNotNull(Regex("""<div[^>]*id="vg-place-fields"[^>]*>""").find(body), label).value
        assertTrue("data-vg-reveal" in placeFields, placeFields)
        // The form keeps the explicit language and posts to the lookup again.
        assertTrue("action=\"/lookup?lang=en\"" in body, body)
        assertFalse("Temporarily unavailable" in body, "not the dead-end page")
        // A failed pick is never carried over; the suggestion script stays with the landing form,
        // except when LOOKUP_GLOBAL_PER_HOUR=0 (paused) switches suggestions off.
        val osm = inputTag(body, "osm")
        assertTrue("type=\"hidden\"" in osm && "value=" !in osm, osm)
        if (label == "paused") {
          assertFalse("<script" in body, label)
        } else {
          assertEquals(1, body.split(SUGGEST_SCRIPT_TAG).size - 1, label)
          assertEquals(1, Regex("<script\\b").findAll(body).count(), label)
        }
        for (secret in listOf("zq7tag", "@")) assertFalse(secret in body, secret)
        assertTrue("lookup_resolve_total{outcome=\"$label\"}" in metrics(), label)
        assertEquals(0, t.rowCount())
      }
    }
  }

  @Test
  fun theFallbackHasNoScriptWhenSuggestionsAreOff() = testApplication {
    val t = module("SUGGEST_GLOBAL_PER_HOUR" to "0")
    install(t)
    t.placeSource.lockHeld = true
    val response = resolve()
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    val body = response.bodyAsText()
    assertTrue("data-vg-reveal" in body, body)
    assertFalse("<script" in body, body)
  }

  @Test
  fun theFallbackEscapesTheNameAndDropsAnInvalidOne() = testApplication {
    val t = module()
    install(t)
    t.placeSource.lockHeld = true
    val escaped = resolve(name = "Tom & Jerry").bodyAsText()
    assertTrue("value=\"Tom &amp; Jerry\"" in inputTag(escaped, "name"), escaped)
    val invalid = resolve(name = "<b>Hiltl</b>").bodyAsText()
    assertFalse("value=" in inputTag(invalid, "name"), invalid)
    assertFalse("<b>Hiltl" in invalid)
    val missing = resolve(name = null).bodyAsText()
    assertFalse("value=" in inputTag(missing, "name"), missing)
  }

  @Test
  fun theLandingPageItselfHasNoFallbackMarkers() = testApplication {
    install(module())
    val body = client.get("/").bodyAsText()
    assertFalse("data-vg-reveal" in body)
    assertFalse("We could not check this place" in body)
    assertTrue(Regex("""<div[^>]*id="vg-place-fields"""").containsMatchIn(body))
  }

  @Test
  fun aFullQueueAnswersTheResolveWithoutAnOverpassCall() = testApplication {
    val t = module("DAILY_QUEUE_CAP" to "1")
    install(t)
    assertEquals(SubmitResult.Queued, t.repo.submit("other@elsewhere.ch", "de"))
    val response = resolve()
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Daily limit reached" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue("lookup_resolve_total{outcome=\"queue_full\"}" in metrics())
  }

  @Test
  fun anAlreadyContactedAddressGetsTodaysMessage() = testApplication {
    val t = module()
    install(t)
    assertEquals(SubmitResult.Queued, t.repo.submit("zq7tag@hiltl.ch", "de"))
    val response = confirm(assertNotNull(lookupIdIn(resolve().bodyAsText())))
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(ALREADY_CONTACTED_TEXT in response.bodyAsText())
    assertEquals(1, t.rowCount())
  }

  @Test
  fun theHoneypotAndTheOriginCheckComeFirst() = testApplication {
    val t = module()
    install(t)
    val bot = lookup(city = null, country = null, osm = "N1", website = "bot")
    assertEquals(HttpStatusCode.OK, bot.status)
    assertTrue("Nothing found" in bot.bodyAsText())
    val foreign = lookup(city = null, country = null, osm = "N1", headers = mapOf(HttpHeaders.Origin to "https://evil.example"))
    assertEquals(HttpStatusCode.Forbidden, foreign.status)
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun resolvesAndNameLookupsShareThePerClientBucket() = testApplication {
    val t = module(limits = emptyArray())
    install(t)
    val n = t.config.lookupRateLimitPerHour
    repeat(n - 1) { assertEquals(HttpStatusCode.OK, lookup().status) }
    assertEquals(HttpStatusCode.OK, resolve().status)
    assertEquals(HttpStatusCode.TooManyRequests, resolve().status)
    assertEquals(HttpStatusCode.TooManyRequests, lookup().status)
    assertEquals(1, t.placeSource.findByIdCalls.get())
  }
}
