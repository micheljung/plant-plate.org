package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.ScrapeResult
import com.plantplate.outreach.Business
import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.PAUSED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import com.plantplate.support.confirmRequest
import com.plantplate.support.details
import com.plantplate.support.request
import com.plantplate.support.requestAndConfirm
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The lookup and request routes with fakes: a pick ([pickForLanguage]) answers the request form, then
 * `/request`; a submit without a pick; the intake flag; the Overpass budgets and the rate limits.
 */
class LookupTest {
  private val modules = mutableListOf<TestModule>()

  private val roomy = arrayOf(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  private val oidc = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  private val n1 = OsmRef.parse("N1")!!
  private val n2 = OsmRef.parse("N2")!!

  /**
   * A TestModule with room in every rate limit and two findable picks without a language signal:
   * `N1` scraped (its page declares no language), `N2` by OSM tag.
   */
  private fun module(vararg overrides: Pair<String, String>): TestModule = TestModule(*roomy, *overrides).also { t ->
    modules += t
    t.placeSource.byId[n1] = OsmPlace("node/1", "Hiltl", "https://foo.ch", null, street = "Sihlstrasse 28", place = "Zürich")
    t.placeSource.byId[n2] = OsmPlace("node/2", "Hiltl Akademie", null, "zq7tag@hiltl-akademie.ch", place = "Zürich")
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", null)
  }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private suspend fun ApplicationTestBuilder.metrics(): String = client.get("/metrics-micrometer").bodyAsText()

  private suspend fun ApplicationTestBuilder.foundId(osm: String = "N1"): String = pickForLanguage(osm)

  @Test
  fun lookupAndRequestExistWithAndWithoutOidcAndSubmitAndConfirmAreGone() {
    for (env in listOf(emptyArray(), oidc)) {
      val t = module(*env)
      testApplication {
        install(t)
        assertEquals(HttpStatusCode.OK, lookup(osm = "N1").status)
        assertEquals(HttpStatusCode.BadRequest, request("nope").status)
        assertEquals(HttpStatusCode.NotFound, client.submitForm(url = "/confirm", formParameters = parameters { append("lookup", "x") }).status)
        assertEquals(
          HttpStatusCode.NotFound,
          client.submitForm(
            url = "/submit",
            formParameters = parameters {
              append("emailAddress", "info@restaurant.ch")
              append("language", "de")
            },
          ).status,
        )
        assertEquals(0, t.rowCount())
      }
    }
  }

  @Test
  fun aSubmitWithoutAPickAsksForASuggestionAndSearchesNothing() = testApplication {
    val t = module()
    install(t)
    // A typed name only: the field missing, or empty as a submit without the script posts it.
    for ((osm, path) in listOf(null to "/lookup", "" to "/lookup", "" to "/lookup?lang=de")) {
      val response = lookup(osm = osm, path = path)
      assertEquals(HttpStatusCode.BadRequest, response.status, osm.toString())
      assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
      assertNull(response.headers[HttpHeaders.SetCookie])
      val body = response.bodyAsText()
      if ("lang=de" in path) {
        assertTrue("Bitte wähle einen Vorschlag" in body && "Die Suche braucht JavaScript." in body, body)
      } else {
        assertTrue("Please pick a suggestion" in body && "The search needs JavaScript." in body, body)
      }
      assertNull(lookupIdIn(body))
    }
    // The same view as a fragment, without a retry button (the stage has one static back arrow).
    val fragment = lookup(osm = "", headers = mapOf("X-VG-Fragment" to "1"))
    assertEquals(HttpStatusCode.BadRequest, fragment.status)
    assertEquals("1", fragment.headers["X-VG-Fragment"])
    val body = fragment.bodyAsText()
    assertTrue(body.startsWith("<div class=\"vg-pick-step\">") && "Please pick a suggestion" in body && "data-vg-retry" !in body, body)
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue(t.scraper.calls.isEmpty())
    assertEquals(0, t.rowCount())
    val metrics = metrics()
    assertTrue("lookup_total{outcome=\"no_pick\"} 4.0" in metrics, metrics)
    assertFalse("lookup_resolve_total" in metrics, metrics)
  }

  @Test
  fun anUnparseableRefAsksForASuggestionAndCountsAsAnInvalidResolve() = testApplication {
    val t = module()
    install(t)
    for (bad in listOf("x", "n1", "N0", "N1 ", "node/1")) {
      val response = lookup(osm = bad)
      assertEquals(HttpStatusCode.BadRequest, response.status, bad)
      assertTrue("Please pick a suggestion" in response.bodyAsText(), bad)
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.rowCount())
    val metrics = metrics()
    assertTrue("lookup_resolve_total{outcome=\"invalid\"} 5.0" in metrics, metrics)
    assertFalse("lookup_total{" in metrics, metrics)
  }

  @Test
  fun aRequestStoresTheChosenAddressWithTheChosenLanguageOnce() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    val response = request(id, language = "en")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    val body = response.bodyAsText()
    assertTrue(CHECK_INBOX_TEXT in body)
    assertFalse("zq7kontakt" in body)
    assertEquals(1L, t.requestCount())
    // The lookup is spent: a second request gives "expired".
    assertEquals(HttpStatusCode.BadRequest, request(id).status)
    assertEquals(1L, t.requestCount())
    assertTrue(CONFIRMED_TEXT in confirmRequestOfLast(t).bodyAsText())
    val row = assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
    assertEquals("queued" to "en", t.seed.mail("zq7kontakt@foo.ch").status to row.language)
    assertTrue("request_total{outcome=\"created\"}" in metrics())
    assertTrue("request_total{outcome=\"expired\"}" in metrics())
    assertTrue("request_confirm_total{outcome=\"confirmed\"}" in metrics())
  }

  private suspend fun ApplicationTestBuilder.confirmRequestOfLast(t: TestModule): HttpResponse =
    confirmRequest(assertNotNull(t.lastConfirmToken()))

  @Test
  fun anOsmTagAddressIsRequestedLikeAScrapedOne() = testApplication {
    val t = module()
    install(t)
    assertTrue(CONFIRMED_TEXT in requestAndConfirm(t, foundId("N2")).bodyAsText())
    assertNotNull(t.repo.findByAddress("zq7tag@hiltl-akademie.ch"))
  }

  @Test
  fun thePickShowsTheCountAndAnAlreadyContactedRestaurantStillTakesRequests() = testApplication {
    val t = module()
    install(t)
    assertTrue("No requests yet – be the first." in lookup(osm = "N1").bodyAsText())
    t.seed.queued("zq7kontakt@foo.ch")
    assertTrue("No requests yet – be the first." in lookup(osm = "N1").bodyAsText(), "an admin request counts 0")
    val response = requestAndConfirm(t, foundId())
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue("1 person has asked." in response.bodyAsText())
    assertTrue("1 person has asked." in lookup(osm = "N1").bodyAsText())
    requestAndConfirm(t, foundId())
    assertTrue("2 people have asked." in lookup(osm = "N1").bodyAsText())
    assertEquals(1, t.rowCount())
  }

  @Test
  fun withTheIntakeOffThePickSaysPausedBeforeAnyEmailFieldAndRequestIs503() = testApplication {
    val t = module("VISITOR_MAIL_ENABLED" to "false")
    install(t)
    for (headers in listOf(emptyMap(), mapOf("X-VG-Fragment" to "1"))) {
      val response = lookup(osm = "N1", headers = headers)
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue("Hiltl" in body && "No requests yet" in body && PAUSED_TEXT in body, body)
      assertFalse("name=\"email\"" in body || "action=\"/request\"" in body || "name=\"lookup\"" in body, body)
    }
    assertTrue("lookup_pending 0.0" in metrics(), "nothing kept for a form that is not shown")
    val refused = request("A".repeat(22))
    assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    assertTrue("Requests paused" in refused.bodyAsText())
    assertEquals(0L, t.requestCount())
    assertTrue("request_total{outcome=\"paused\"}" in metrics())
  }

  @Test
  fun theRequestFormAsksForTheAddressAndTwoUncheckedConsentsWithoutAnAtSign() = testApplication {
    val t = module()
    install(t)
    val body = lookup(osm = "N1").bodyAsText()
    assertTrue("type=\"email\"" in body && "name=\"email\"" in body, body)
    assertTrue("name=\"reply\"" in body && "name=\"notify\"" in body, body)
    assertFalse("checked" in body, "both consents start unchecked")
    assertFalse("@" in body, "no at sign in any placeholder or text")
    assertTrue("placeholder=\"your e-mail address\"" in body)
    // A restaurant already in the catalogue: nothing to notify about, so (b) is not offered.
    val row = t.seed.sent("zq7kontakt@foo.ch", business = Business("node/1", "Hiltl", null, null))
    assertTrue(t.submissions.submit(row.upload_token, null, null, photo = PROOF_PHOTO))
    t.submissions.approve(assertNotNull(t.submissions.listPending(10).single()))
    val listed = lookup(osm = "N1").bodyAsText()
    assertTrue("name=\"reply\"" in listed && "name=\"notify\"" !in listed, listed)
  }

  @Test
  fun notFoundLinksTheWebsiteAndStoresNothing() = testApplication {
    val t = module()
    install(t)
    t.scraper.results.clear()
    val response = lookup(osm = "N1")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue("Nothing found" in body, body)
    assertTrue("contact form" in body)
    assertTrue("<a href=\"https://foo.ch/\" rel=\"noopener noreferrer\">foo.ch</a>" in body, body)
    assertFalse("did not respond in time" in body)
    assertNull(lookupIdIn(body))
    assertTrue("lookup_pending 0.0" in metrics())
    assertTrue("lookup_resolve_total{outcome=\"no_address_on_pages\"}" in metrics())
    assertEquals(0, t.rowCount())
  }

  @Test
  fun notFoundSaysWhenWebsitesDidNotAnswerInTime() = testApplication {
    val t = module("LOOKUP_TIMEOUT_SECONDS" to "2", "LOOKUP_LOCK_WAIT_SECONDS" to "1")
    install(t)
    t.scraper.behaviour = { awaitCancellation() }
    val body = lookup(osm = "N1").bodyAsText()
    assertTrue("Nothing found" in body)
    assertTrue("did not respond in time" in body)
    assertTrue("href=\"https://foo.ch/\"" in body)
    assertFalse("zq7tag" in body)
    assertTrue("lookup_resolve_total{outcome=\"timeout\"} 1.0" in metrics(), metrics())
  }

  @Test
  fun eachNotFoundReasonIsItsOwnOutcomeLabel() = testApplication {
    val t = module()
    install(t)
    t.placeSource.byId[OsmRef.parse("W2")!!] = OsmPlace("way/2", "Hiltl", null, null)
    assertTrue("Nothing found" in lookup(osm = "W2").bodyAsText(), "no_website")
    for ((result, label) in listOf(
      ScrapeResult(null, null, hits = emptyList(), complete = false) to "fetch_failed",
      ScrapeResult(null, null, hits = emptyList(), complete = false, timedOut = true) to "timeout",
      ScrapeResult(null, null) to "no_address_on_pages",
      ScrapeResult(null, null, formSeen = true) to "form_only",
    )) {
      t.scraper.results["https://foo.ch/"] = result
      val body = lookup(osm = "N1").bodyAsText()
      assertTrue("Nothing found" in body, label)
      assertTrue("<a href=\"https://foo.ch/\" rel=\"noopener noreferrer\">foo.ch</a>" in body, label)
    }
    val metrics = metrics()
    for (label in listOf("no_website", "fetch_failed", "timeout", "no_address_on_pages", "form_only")) {
      assertTrue("lookup_resolve_total{outcome=\"$label\"} 1.0" in metrics, "$label: $metrics")
    }
    assertFalse("lookup_resolve_total{outcome=\"not_found" in metrics, metrics)
    assertEquals(0, t.rowCount())
  }

  @Test
  fun overpassFailuresAndTimeoutsAnswer503Unavailable() = testApplication {
    val t = module("LOOKUP_TIMEOUT_SECONDS" to "2", "LOOKUP_LOCK_WAIT_SECONDS" to "1")
    install(t)
    for (behaviour in listOf<suspend (OsmRef) -> OsmPlace?>({ throw DiscoveryException("Overpass returned HTTP 500") }, { awaitCancellation() })) {
      t.placeSource.byIdBehaviour = behaviour
      val response = lookup(osm = "N1")
      assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
      assertTrue("Temporarily unavailable" in response.bodyAsText())
    }
    assertTrue("lookup_resolve_total{outcome=\"unavailable\"} 2.0" in metrics())
  }

  @Test
  fun aBusyLockAnswers503LockBusyAndChargesNothing() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    install(t)
    t.placeSource.lockHeld = true
    assertEquals(HttpStatusCode.ServiceUnavailable, lookup(osm = "N1").status)
    val metrics = metrics()
    assertTrue("lookup_resolve_total{outcome=\"lock_busy\"} 1.0" in metrics, metrics)
    assertFalse("global_limited" in metrics)
    t.placeSource.lockHeld = false
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1").status, "the one budget unit is still there")
  }

  @Test
  fun anExhaustedGlobalBudgetAnswers503GlobalLimited() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    install(t)
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1").status)
    assertEquals(HttpStatusCode.ServiceUnavailable, lookup(osm = "N1").status)
    assertEquals(2, t.placeSource.findByIdCalls.get(), "the second call was refused by the charge")
    assertEquals(1, t.scraper.calls.size)
    assertTrue("lookup_resolve_total{outcome=\"global_limited\"} 1.0" in metrics())
  }

  @Test
  fun aZeroGlobalBudgetPausesTheLookup() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "0")
    install(t)
    val response = lookup(osm = "N1")
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Temporarily unavailable" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue(t.scraper.calls.isEmpty())
    val metrics = metrics()
    assertTrue("lookup_resolve_total{outcome=\"paused\"} 1.0" in metrics, metrics)
    assertTrue("lookup_pending 0.0" in metrics, metrics)
    assertTrue("action=\"/lookup\"" in client.get("/").bodyAsText(), "the form stays")
  }

  @Test
  fun unknownMalformedOrExpiredIdsAre400() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    for (bad in listOf(null, "", "x", id.dropLast(1), id + "A", "A".repeat(22))) {
      val response = request(bad)
      assertEquals(HttpStatusCode.BadRequest, response.status, bad.toString())
      assertTrue("Search expired" in response.bodyAsText())
    }
    val stale = foundId()
    t.clock.advance(Duration.ofMinutes(15))
    assertEquals(HttpStatusCode.BadRequest, request(stale).status)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun twoConcurrentRequestsOnOneIdGiveOneResultAndOne400() = testApplication {
    val t = module()
    install(t)
    repeat(5) { round ->
      val before = t.requestCount()
      val id = foundId()
      val statuses = coroutineScope { listOf("de", "en").map { language -> async { request(id, language = language).status } }.awaitAll() }
      assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.BadRequest), statuses.sortedBy { it.value }, "round $round")
      assertEquals(before + 1, t.requestCount(), "round $round")
    }
  }

  @Test
  fun theRequestHoneypotGetsTheNeutralPageByteForByte() = testApplication {
    val t = module()
    install(t)
    val real = request(foundId()).bodyAsBytes()
    for (args in listOf(null to null, "x" to "zq7@mailbox.ch", foundId() to "zq7@mailbox.ch")) {
      val response = request(args.first, email = args.second, website = "https://spam.example")
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(real, response.bodyAsBytes())
    }
    assertEquals(1L, t.requestCount())
  }

  @Test
  fun aForeignOriginOnRequestIs403() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    assertEquals(HttpStatusCode.Forbidden, request(id, headers = mapOf("Origin" to "https://evil.ch")).status)
    assertEquals(HttpStatusCode.OK, request(id).status, "a refused origin does not spend the lookup")
  }

  @Test
  fun anExplicitLanguageIsKeptThroughLookupRequestAndConfirm() = testApplication {
    val t = module()
    install(t)
    val body = lookup(osm = "N1", path = "/lookup?lang=de").bodyAsText()
    assertTrue("action=\"/request?lang=de\"" in body, body)
    assertTrue("In welcher Sprache sollen wir schreiben?" in body)
    assertTrue("placeholder=\"deine E-Mail-Adresse\"" in body)
    val response = request(assertNotNull(lookupIdIn(body)), path = "/request?lang=de")
    assertTrue("Bitte prüfe dein Postfach" in response.bodyAsText())
    val page = client.get("/request/confirm/${assertNotNull(t.lastConfirmToken())}?lang=de").bodyAsText()
    assertTrue("Anfrage bestätigen" in page && "method=\"post\"" in page && "Jetzt bestätigen" in page, page)
    assertTrue("action=\"/lookup?lang=de\"" in client.get("/?lang=de").bodyAsText())
  }

  @Test
  fun aClientOverItsLimitDoesNotSpendTheGlobalBudget() = testApplication {
    val t = module(
      "TRUST_FORWARDED_HEADERS" to "true",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "2",
      "LOOKUP_GLOBAL_PER_HOUR" to "3",
    )
    install(t)
    val a = mapOf("X-Forwarded-For" to "203.0.113.7")
    val b = mapOf("X-Forwarded-For" to "198.51.100.9")
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1", headers = a).status)
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1", headers = a).status)
    repeat(3) { assertEquals(HttpStatusCode.TooManyRequests, lookup(osm = "N1", headers = a).status) }
    assertEquals(HttpStatusCode.OK, lookup(osm = "N1", headers = b).status)
    assertEquals(3, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun networkKeyVectors() {
    assertEquals("203.0.113.0/24", networkKey("203.0.113.7"))
    assertEquals("203.0.113.0/24", networkKey("203.0.113.250:51234"))
    assertEquals("203.0.113.0/24", networkKey("[::ffff:203.0.113.7]:443"))
    assertEquals("2001:db8:1::/48", networkKey("[2001:db8:1:2::1]:443"))
    assertEquals(networkKey("2001:db8:1:ffff::1"), networkKey("2001:db8:1::2"))
    assertTrue(networkKey("2001:db8:2::1") != networkKey("2001:db8:1::1"))
    assertTrue(networkKey("203.0.114.7") != networkKey("203.0.113.7"))
    assertEquals("localhost", networkKey("localhost"))
  }

  private fun limited(): TestModule = module(
    "TRUST_FORWARDED_HEADERS" to "true",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "10",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "30",
  )

  private suspend fun ApplicationTestBuilder.statusFrom(ip: String): HttpStatusCode = lookup(osm = "N1", headers = mapOf("X-Forwarded-For" to ip)).status

  @Test
  fun theNetworkLimitCoversAllAddressesOfA24() = testApplication {
    install(limited())
    val statuses = (1..4).flatMap { host -> (1..10).map { statusFrom("10.9.8.$host") } }
    assertEquals(30, statuses.count { it == HttpStatusCode.OK })
    assertEquals(10, statuses.count { it == HttpStatusCode.TooManyRequests })
    assertEquals(HttpStatusCode.OK, statusFrom("10.9.7.1"), "another /24 is unaffected")
  }

  @Test
  fun oneAddressOverItsLimitLeavesItsNetworkNeighboursUnaffected() = testApplication {
    install(limited())
    val statuses = (1..31).map { statusFrom("10.1.2.3") }
    assertEquals(10, statuses.count { it == HttpStatusCode.OK })
    assertEquals(21, statuses.count { it == HttpStatusCode.TooManyRequests })
    // With the per-network limiter outermost the 21 refused requests would have drained the /24.
    assertEquals(HttpStatusCode.OK, statusFrom("10.1.2.4"))
  }

  @Test
  fun aLookupRightAfterDetailsReusesTheCachedPlaceWithoutASecondOverpassRequest() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    t.placeSource.details[n1] = OsmPlace("node/1", "Hiltl", null, "info@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich")
    install(t)
    assertEquals(HttpStatusCode.OK, details(osm = "N1", headers = mapOf("X-VG-Fragment" to "1")).status)
    val id = pickForLanguage("N1")
    assertNotNull(id)
    assertEquals(1, t.placeSource.findDetailsCalls.get())
    assertEquals(0, t.placeSource.findByIdCalls.get())
    // The budget (1 per hour) was spent once, by the details request.
    assertEquals(HttpStatusCode.ServiceUnavailable, lookup(osm = "N2").status)
  }

  @Test
  fun aLookupWithoutDetailsStillFetchesById() = testApplication {
    val t = module()
    t.seedPick("N1")
    install(t)
    pickForLanguage("N1")
    assertEquals(1, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.placeSource.findDetailsCalls.get())
  }

  @Test
  fun anImportedRefAnswersTheListedViewWithoutAFetchAFormOrAPendingLookup() = testApplication {
    val t = module()
    t.seedPick("N1")
    runBlocking { t.osmListings.upsert("node/1", "CH", "Hiltl", "Zürich", null, "only", 1) }
    install(t)
    for (headers in listOf(emptyMap(), mapOf("X-VG-Fragment" to "1"))) {
      val response = lookup(osm = "N1", headers = headers)
      assertEquals(HttpStatusCode.OK, response.status)
      val body = response.bodyAsText()
      assertTrue("Already listed" in body && "href=\"/catalogue\"" in body, body)
      assertNull(lookupIdIn(body))
      assertFalse("<form" in body || "name=\"email\"" in body || "vegan" in body.lowercase(), body)
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertEquals(0, t.requestCount())
    assertTrue("lookup_resolve_total{outcome=\"listed\"} 2.0" in metrics())
  }

  @Test
  fun aPendingMatchThatBecameImportedListedIsRefusedNeutrallyAndStoresNothing() = testApplication {
    val t = module()
    t.seedPick("N1")
    install(t)
    val id = pickForLanguage("N1")
    runBlocking { t.osmListings.upsert("node/1", "CH", "Hiltl", "Zürich", null, "yes", 1) }
    val response = request(id)
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(CHECK_INBOX_TEXT in response.bodyAsText())
    assertEquals(0, t.requestCount())
    assertNull(t.lastConfirmToken())
    assertTrue("request_total{outcome=\"refused\"} 1.0" in metrics())
  }
}
