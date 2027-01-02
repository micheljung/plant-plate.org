package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.discovery.AddressHit
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.GlobalBudgetExhausted
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.ScrapeResult
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.confirmRequest
import com.plantplate.support.TestModule
import com.plantplate.support.request
import com.plantplate.support.requestAndConfirm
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

/** `POST /lookup` with `osm` (a picked suggestion): resolve, the request form, not-found and the 503 status page. */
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

  /** A resolve as the script posts it: `osm`, the picked name, our own Origin. */
  private suspend fun ApplicationTestBuilder.resolve(
    osm: String = "N1",
    name: String? = "Hiltl",
    path: String = "/lookup",
    headers: Map<String, String> = sameSite,
  ) = lookup(osm = osm, name = name, path = path, headers = headers)

  @Test
  fun aPickWithoutALanguageSignalAsksForTheLanguageAndQueuesNothing() = testApplication {
    val t = module()
    install(t)
    val response = resolve()
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertNull(response.headers[HttpHeaders.SetCookie])
    val body = response.bodyAsText()
    assertEquals(1, Regex("""action="/request"""").findAll(body).count(), body)
    assertTrue("Which language should we write in?" in body, body)
    assertFalse("Is this the right place?" in body || "<select" in body, body)
    // One button per language, the UI language (en) first.
    val buttons = Regex("""<button name="language" type="submit"[^>]*value="(de|en)"[^>]*>""").findAll(body).map { it.groupValues[1] }.toList()
    assertEquals(listOf("en", "de"), buttons, body)
    assertTrue("Hiltl" in body && "Sihlstrasse 28, Zürich" in body, body)
    for (secret in listOf("zq7tag", "@")) assertFalse(secret in body, secret)
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(0L, t.requestCount(), "the pick stores nothing")
    val id = assertNotNull(lookupIdIn(body))
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, id, language = "en").bodyAsText())
    val row = assertNotNull(t.repo.findByAddress("zq7tag@hiltl.ch"))
    assertEquals("queued" to "en", t.seed.mail("zq7tag@hiltl.ch").status to row.language)
    assertEquals(HttpStatusCode.BadRequest, request(id).status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_resolve_total{outcome=\"found\"}" in metrics())
  }

  @Test
  fun aPickWithAWebsiteIsScrapedOnItsOwnDomainAndItsLanguageRidesInTheForm() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "de")
    val response = resolve()
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue("<input type=\"hidden\" name=\"language\" value=\"de\">" in body, body)
    assertFalse("Which language should we write in?" in body, body)
    assertFalse("zq7kontakt" in body)
    assertEquals(listOf("https://foo.ch/"), t.scraper.calls)
    assertEquals(0L, t.requestCount(), "nothing is stored before the request")
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, assertNotNull(lookupIdIn(body))).bodyAsText())
    val row = assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
    assertEquals("queued" to "de", t.seed.mail("zq7kontakt@foo.ch").status to row.language)
    assertEquals("https://foo.ch/", row.business_website)
  }

  @Test
  fun aPickWithAnEnglishPageCarriesEnglishAndAFrenchPageAsksForTheLanguage() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null)
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "en-US")
    assertTrue("name=\"language\" value=\"en\"" in resolve().bodyAsText())
    val n2 = OsmRef.parse("N2")!!
    t.placeSource.byId[n2] = OsmPlace("node/2", "Café Rive", "https://bar.ch", null)
    t.scraper.results["https://bar.ch/"] = ScrapeResult("zq7kontakt@bar.ch", "fr-CH")
    val body = resolve(osm = "N2").bodyAsText()
    assertTrue("Which language should we write in?" in body, body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun aGermanSignalWithoutOriginEvidenceStillOnlyShowsTheForm() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    for (headers in listOf(emptyMap(), mapOf("Sec-Fetch-Site" to "same-origin"))) {
      val page = resolve(headers = headers).bodyAsText()
      assertTrue("name=\"language\" value=\"de\"" in page && "<html" in page, page)
    }
    assertEquals(0L, t.requestCount(), "a pick never writes")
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
    assertTrue("lookup_resolve_total{outcome=\"no_address_on_pages\"}" in metrics())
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
    assertTrue("lookup_resolve_total{outcome=\"no_website\"} 2.0" in metrics(), metrics())
    assertEquals(0, t.scraper.calls.size)
  }

  @Test
  fun aMalformedRefIs400WithoutAnOverpassCall() = testApplication {
    val t = module()
    install(t)
    for (osm in listOf("N0", "node/1", "n1", "N1<b>")) {
      val response = resolve(osm = osm)
      assertEquals(HttpStatusCode.BadRequest, response.status, osm)
      assertTrue("Please pick a suggestion" in response.bodyAsText())
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue("lookup_resolve_total{outcome=\"invalid\"} 4.0" in metrics(), metrics())
  }

  @Test
  fun anEmptyOsmFieldIsNoPickAndSearchesNothing() = testApplication {
    val t = module()
    install(t)
    val response = resolve(osm = "")
    assertEquals(HttpStatusCode.BadRequest, response.status)
    assertTrue("Please pick a suggestion" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun everyResolveFailureIsA503StatusPageWithoutTheForm() {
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
        val response = resolve(name = "Zq7Picked", path = "/lookup?lang=en")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, label)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val body = response.bodyAsText()
        assertTrue("Temporarily unavailable" in body, body)
        assertTrue("We couldn't look up this place just now. Please try again in a few minutes." in body, body)
        // A status page: Back to the landing page, only the retry form (the pick again), no script, the name not echoed.
        assertTrue("href=\"/?lang=en\"" in body, body)
        assertTrue("Try again" in body && "action=\"/lookup?lang=en\"" in body && "name=\"osm\"" in body, body)
        assertFalse("action=\"/request" in body || "name=\"name\"" in body || "name=\"email\"" in body, body)
        assertFalse("<script" in body, label)
        assertFalse("Zq7Picked" in body, label)
        for (secret in listOf("zq7tag", "@")) assertFalse(secret in body, secret)
        // As a fragment: the same message without a retry button.
        val fragment = resolve(path = "/lookup?lang=en", headers = sameSite + ("X-VG-Fragment" to "1"))
        assertEquals(HttpStatusCode.ServiceUnavailable, fragment.status, label)
        val part = fragment.bodyAsText()
        assertTrue("We couldn't look up this place just now." in part && "data-vg-retry" !in part, part)
        assertTrue("lookup_resolve_total{outcome=\"$label\"} 2.0" in metrics(), label)
        assertEquals(0, t.rowCount())
      }
    }
  }

  @Test
  fun aPartialScrapeWithoutAMatchListsTheWebsiteAndSaysItMayHelpToRetry() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[n1] = OsmPlace("node/1", "Kette", "https://x.ch", null, street = "Limmatquai 2", place = "Zürich", postcode = "8001")
    t.scraper.results["https://x.ch/"] =
      ScrapeResult(null, null, hits = listOf(AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern ", at = 23)), complete = false)
    for ((path, line) in listOf(
      "/lookup" to "Some websites did not respond in time",
      "/lookup?lang=de" to "Einige Websites haben nicht rechtzeitig geantwortet",
    )) {
      val response = resolve(path = path)
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue("<a href=\"https://x.ch/\" rel=\"noopener noreferrer\">x.ch</a>" in body, body)
      assertTrue(line in body, body)
      assertFalse("filiale" in body, body)
      assertNull(lookupIdIn(body))
    }
    assertTrue("lookup_resolve_total{outcome=\"fetch_failed\"}" in metrics())
    assertEquals(0, t.rowCount())
  }

  @Test
  fun anUnrequestedLocationOfAListedChainShowsTheListedPickWithTheSummedCount() = testApplication {
    val t = module()
    install(t)
    // One website, three locations; no branch address matches any of them, so all resolve to info@ (c).
    t.scraper.results["https://x.ch/"] = ScrapeResult(
      null,
      "de",
      hits = listOf(
        AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern"),
        AddressHit("filiale.b@x.ch", "Limmatquai 2, 8001 Zürich"),
        AddressHit("info@x.ch", ""),
      ),
    )
    val refs = listOf("N1" to "Basel", "N2" to "Thun", "N3" to "Luzern")
    for ((osm, city) in refs) {
      val ref = OsmRef.parse(osm)!!
      t.placeSource.byId[ref] = OsmPlace("node/${osm.drop(1)}", "Kette", "https://x.ch", null, street = "Seeweg 1", place = city)
    }
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, assertNotNull(lookupIdIn(resolve(osm = "N1").bodyAsText()))).bodyAsText())
    t.seed.send("info@x.ch")
    assertTrue(t.submissions.submit(t.seed.recipient("info@x.ch").upload_token, null, null, photo = PROOF_PHOTO))
    t.submissions.approve(assertNotNull(t.submissions.listPending(10).single()))

    // One visitor (two spellings of one address) asks for node/2 and node/3 before confirming either.
    assertEquals(HttpStatusCode.OK, request(assertNotNull(lookupIdIn(resolve(osm = "N2").bodyAsText())), email = "zq7chain@mailbox.ch").status)
    val second = assertNotNull(t.lastConfirmToken())
    assertEquals(HttpStatusCode.OK, request(assertNotNull(lookupIdIn(resolve(osm = "N3").bodyAsText())), email = "ZQ7Chain+tag@Mailbox.ch").status)
    val third = assertNotNull(t.lastConfirmToken())
    assertTrue(CONFIRMED_TEXT in confirmRequest(second).bodyAsText())

    val body = resolve(osm = "N3").bodyAsText()
    assertTrue("2 people have asked." in body, body)
    assertTrue("name=\"reply\"" in body && "name=\"notify\"" !in body, body)
    assertNotNull(lookupIdIn(body))

    val duplicate = confirmRequest(third)
    assertEquals(HttpStatusCode.OK, duplicate.status)
    assertTrue("Already confirmed" in duplicate.bodyAsText())
    assertEquals(2L, t.requests.countRequestsByAddress("info@x.ch"))
    assertEquals(1, t.rowCount())
  }

  @Test
  fun theLandingPageHasNoFallbackMarkers() = testApplication {
    install(module())
    val body = client.get("/").bodyAsText()
    assertFalse("data-vg-reveal" in body)
    assertFalse("We couldn't look up this place" in body)
    assertFalse("vg-place-fields" in body || "name=\"city\"" in body || "name=\"country\"" in body)
  }

  @Test
  fun anAlreadyContactedAddressStillTakesARequest() = testApplication {
    val t = module()
    install(t)
    t.seed.queued("zq7tag@hiltl.ch")
    val response = requestAndConfirm(t, assertNotNull(lookupIdIn(resolve().bodyAsText())))
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(CONFIRMED_TEXT in response.bodyAsText())
    assertEquals(1, t.rowCount())
    assertEquals(2, t.outbox.restaurantMails(t.seed.recipient("zq7tag@hiltl.ch").id).size)
  }

  @Test
  fun theHoneypotAndTheOriginCheckComeFirst() = testApplication {
    val t = module()
    install(t)
    val bot = lookup(osm = "N1", website = "bot")
    assertEquals(HttpStatusCode.OK, bot.status)
    assertTrue("Nothing found" in bot.bodyAsText())
    val foreign = lookup(osm = "N1", headers = mapOf(HttpHeaders.Origin to "https://evil.example"))
    assertEquals(HttpStatusCode.Forbidden, foreign.status)
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun resolvesAndSubmitsWithoutAPickShareThePerClientBucket() = testApplication {
    val t = module(limits = emptyArray())
    install(t)
    val n = t.config.lookupRateLimitPerHour
    repeat(n - 1) { assertEquals(HttpStatusCode.BadRequest, lookup(osm = null).status) }
    assertEquals(HttpStatusCode.OK, resolve().status)
    assertEquals(HttpStatusCode.TooManyRequests, resolve().status)
    assertEquals(HttpStatusCode.TooManyRequests, lookup(osm = null).status)
    assertEquals(1, t.placeSource.findByIdCalls.get())
  }
}
