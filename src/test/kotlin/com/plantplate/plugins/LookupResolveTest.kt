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

  private val sameSite = mapOf(HttpHeaders.Origin to "https://plant-plate.test")

  /** A resolve as the script posts it: `osm`, the picked name, our own Origin; no city or country. */
  private suspend fun ApplicationTestBuilder.resolve(
    osm: String = "N1",
    name: String? = "Hiltl",
    path: String = "/lookup",
    headers: Map<String, String> = sameSite,
  ) = lookup(name = name, city = null, country = null, osm = osm, path = path, headers = headers)

  private fun inputTag(body: String, name: String): String =
    assertNotNull(Regex("""<input[^>]*name="$name"[^>]*>""").find(body), name).value

  @Test
  fun aPickWithoutALanguageSignalAsksOnlyForTheLanguageAndConfirmQueuesItOnce() = testApplication {
    val t = module()
    install(t)
    val response = resolve()
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertNull(response.headers[HttpHeaders.SetCookie])
    val body = response.bodyAsText()
    assertEquals(1, Regex("""action="/confirm"""").findAll(body).count(), body)
    assertTrue("Which language should we write in?" in body, body)
    assertFalse("Is this the right place?" in body || "<select" in body, body)
    // One button per language, the UI language (en) first.
    val buttons = Regex("""<button name="language" type="submit"[^>]*value="(de|en)"[^>]*>""").findAll(body).map { it.groupValues[1] }.toList()
    assertEquals(listOf("en", "de"), buttons, body)
    assertTrue("Hiltl" in body && "Sihlstrasse 28, Zürich" in body, body)
    for (secret in listOf("zq7tag", "@")) assertFalse(secret in body, secret)
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.placeSource.findByNameCalls.get())
    assertEquals(0, t.rowCount(), "nothing is queued before the language is chosen")
    val id = assertNotNull(lookupIdIn(body))
    assertTrue(QUEUED_TEXT in confirm(id, language = "en").bodyAsText())
    val row = assertNotNull(t.repo.findByAddress("zq7tag@hiltl.ch"))
    assertEquals("queued" to "en", row.status to row.language)
    assertEquals(HttpStatusCode.BadRequest, confirm(id).status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_resolve_total{outcome=\"found\"}" in metrics())
  }

  @Test
  fun aPickWithAWebsiteIsScrapedOnItsOwnDomainAndQueuedInItsLanguageAtOnce() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "de")
    val response = resolve()
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue(QUEUED_TEXT in body, body)
    assertFalse("zq7kontakt" in body)
    assertNull(lookupIdIn(body), "no confirm step")
    assertEquals(listOf("https://foo.ch/"), t.scraper.calls)
    val row = assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
    assertEquals("queued" to "de", row.status to row.language)
    assertEquals("https://foo.ch/", row.business_website)
    assertTrue("lookup_confirm_total{outcome=\"pick_queued\"}" in metrics())
  }

  @Test
  fun aPickWithAGermanSignalIsQueuedOnceAndAPickAgainSaysAlreadyContacted() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    assertTrue(QUEUED_TEXT in resolve().bodyAsText())
    val again = resolve()
    assertEquals(HttpStatusCode.OK, again.status)
    assertTrue(ALREADY_CONTACTED_TEXT in again.bodyAsText())
    assertEquals(1, t.rowCount())
    assertEquals("de", assertNotNull(t.repo.findByAddress("zq7tag@cafe-berlin.de")).language)
    assertTrue("lookup_confirm_total{outcome=\"pick_already_contacted\"}" in metrics())
  }

  @Test
  fun aPickWithAnEnglishPageIsQueuedInEnglishAndAFrenchPageAsksForTheLanguage() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "en-US")
    assertTrue(QUEUED_TEXT in resolve().bodyAsText())
    assertEquals("en", assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch")).language)
    val n2 = OsmRef.parse("N2")!!
    t.placeSource.byId[n2] = OsmPlace("node/2", "Café Rive", "https://bar.ch", null)
    t.scraper.results["https://bar.ch/"] = ScrapeResult("zq7kontakt@bar.ch", "fr-CH")
    val body = resolve(osm = "N2").bodyAsText()
    assertTrue("Which language should we write in?" in body, body)
    assertNull(t.repo.findByAddress("zq7kontakt@bar.ch"), "an unsupported page language is no signal")
  }

  @Test
  fun aPickWithAKnownLanguageButNoOriginEvidenceAsksInsteadOfQueueing() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    val bare = resolve(headers = emptyMap())
    assertEquals(HttpStatusCode.OK, bare.status)
    val body = bare.bodyAsText()
    assertTrue("Which language should we write in?" in body, body)
    assertEquals(0, t.rowCount(), "no write without positive same-origin evidence")
    // Sec-Fetch-Site: same-origin alone is evidence too, and the no-script full page is the result page.
    val fetched = resolve(headers = mapOf("Sec-Fetch-Site" to "same-origin"))
    assertEquals("no-store", fetched.headers[HttpHeaders.CacheControl])
    val page = fetched.bodyAsText()
    assertTrue(QUEUED_TEXT in page && "<html" in page, page)
    assertEquals(1, t.rowCount())
  }

  @Test
  fun picksQueuedAtOnceSpendTheClientsQueueBudget() = testApplication {
    val t = module("RATE_LIMIT_PER_HOUR" to "1")
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    t.placeSource.byId[OsmRef.parse("N2")!!] = OsmPlace("node/2", "Cafe Mitte", null, "zq7tag@cafe-mitte.de", place = "Berlin", postcode = "10117")
    assertTrue(QUEUED_TEXT in resolve().bodyAsText())
    assertEquals(HttpStatusCode.TooManyRequests, resolve(osm = "N2").status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_confirm_total{outcome=\"pick_rate_limited\"}" in metrics())
    // A new hour, a new budget.
    t.clock.advance(java.time.Duration.ofHours(1))
    assertTrue(QUEUED_TEXT in resolve(osm = "N2").bodyAsText())
    assertEquals(2, t.rowCount())
  }

  @Test
  fun aPickWithAKnownLanguageOverTheDailyCapIsA503() = testApplication {
    val t = module("DAILY_QUEUE_CAP" to "1", "ADMIN_QUEUE_RESERVE" to "0")
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    t.placeSource.byId[OsmRef.parse("N2")!!] = OsmPlace("node/2", "Cafe Mitte", null, "zq7tag@cafe-mitte.de", place = "Berlin", postcode = "10117")
    assertTrue(QUEUED_TEXT in resolve().bodyAsText())
    val full = resolve(osm = "N2")
    assertEquals(HttpStatusCode.ServiceUnavailable, full.status)
    assertEquals(1, t.rowCount())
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
  fun aMalformedRefIs400WithoutAnOverpassCall() = testApplication {
    val t = module()
    install(t)
    for (osm in listOf("N0", "node/1", "n1", "N1<b>")) {
      val response = resolve(osm = osm)
      assertEquals(HttpStatusCode.BadRequest, response.status, osm)
      assertTrue("Invalid input" in response.bodyAsText())
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue("lookup_resolve_total{outcome=\"invalid\"} 4.0" in metrics(), metrics())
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
        assertTrue("We couldn't look up this place just now. Please enter the town and search again." in body, body)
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
    assertFalse("We couldn't look up this place" in body)
    assertTrue(Regex("""<div[^>]*id="vg-place-fields"""").containsMatchIn(body))
  }

  @Test
  fun aFullQueueAnswersTheResolveWithoutAnOverpassCall() = testApplication {
    val t = module("DAILY_QUEUE_CAP" to "1", "ADMIN_QUEUE_RESERVE" to "0")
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
