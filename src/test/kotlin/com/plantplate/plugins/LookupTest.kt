package com.plantplate.plugins

import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.ScrapeResult
import com.plantplate.outreach.SubmitResult
import com.plantplate.support.ALREADY_CONTACTED_TEXT
import com.plantplate.support.QUEUED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.confirm
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.pickForLanguage
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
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
 * The lookup and confirm routes with fakes: a pick without a language signal ([pickForLanguage]),
 * then `/confirm`; a submit without a pick; the Overpass budgets and the rate limits.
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
  fun lookupAndConfirmExistWithAndWithoutOidcAndSubmitIsGone() {
    for (env in listOf(emptyArray(), oidc)) {
      val t = module(*env)
      testApplication {
        install(t)
        assertEquals(HttpStatusCode.OK, lookup(osm = "N1").status)
        assertEquals(HttpStatusCode.BadRequest, confirm("nope").status)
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
    // The same view as a fragment, with the retry button instead of Back.
    val fragment = lookup(osm = "", headers = mapOf("X-VG-Fragment" to "1"))
    assertEquals(HttpStatusCode.BadRequest, fragment.status)
    assertEquals("1", fragment.headers["X-VG-Fragment"])
    val body = fragment.bodyAsText()
    assertTrue(body.startsWith("<div class=\"vg-pick-step\">") && "Please pick a suggestion" in body && "data-vg-retry" in body, body)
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
  fun confirmingQueuesTheChosenAddressWithTheLookupsLanguageOnce() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    val response = confirm(id, language = "en")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    val body = response.bodyAsText()
    assertTrue(QUEUED_TEXT in body)
    assertFalse("zq7kontakt" in body)
    val row = assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
    assertEquals("queued" to "en", row.status to row.language)
    // The lookup is spent: the same match or any other index gives "expired".
    for (match in listOf("0", "1")) assertEquals(HttpStatusCode.BadRequest, confirm(id, match = match).status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_confirm_total{outcome=\"queued\"}" in metrics())
    assertTrue("lookup_confirm_total{outcome=\"expired\"}" in metrics())
  }

  @Test
  fun anOsmTagAddressIsConfirmedLikeAScrapedOne() = testApplication {
    val t = module()
    install(t)
    assertTrue(QUEUED_TEXT in confirm(foundId("N2")).bodyAsText())
    assertNotNull(t.repo.findByAddress("zq7tag@hiltl-akademie.ch"))
  }

  @Test
  fun anAlreadyContactedAddressGetsTodaysMessage() = testApplication {
    val t = module()
    install(t)
    assertEquals(SubmitResult.Queued, t.repo.submit("zq7kontakt@foo.ch", "de"))
    val response = confirm(foundId())
    assertEquals(HttpStatusCode.OK, response.status)
    assertTrue(ALREADY_CONTACTED_TEXT in response.bodyAsText())
    assertEquals(1, t.rowCount())
  }

  @Test
  fun aReachedCapAtConfirmGetsTheQueueFullPage() = testApplication {
    val t = module("DAILY_QUEUE_CAP" to "1")
    install(t)
    val id = foundId()
    assertEquals(SubmitResult.Queued, t.repo.submit("other@elsewhere.ch", "de"))
    val response = confirm(id)
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Daily limit reached" in response.bodyAsText())
    assertEquals(1, t.rowCount())
  }

  @Test
  fun aFullQueueAnswersTheLookupWithoutSearching() = testApplication {
    val t = module("DAILY_QUEUE_CAP" to "1")
    install(t)
    assertEquals(SubmitResult.Queued, t.repo.submit("other@elsewhere.ch", "de"))
    val response = lookup(osm = "N1")
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Daily limit reached" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertTrue("lookup_resolve_total{outcome=\"queue_full\"}" in metrics())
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
    assertTrue("lookup_resolve_total{outcome=\"not_found_website\"}" in metrics())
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
  fun unknownMalformedOrExpiredIdsAndBadIndexesAre400() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    for (bad in listOf(null, "", "x", id.dropLast(1), id + "A", "A".repeat(22))) {
      val response = confirm(bad)
      assertEquals(HttpStatusCode.BadRequest, response.status, bad.toString())
      assertTrue("Search expired" in response.bodyAsText())
    }
    // A bad index spends the lookup too.
    assertEquals(HttpStatusCode.BadRequest, confirm(id, match = "5").status)
    assertEquals(HttpStatusCode.BadRequest, confirm(id, match = "0").status)
    for (index in listOf(null, "-1", "x", "1")) assertEquals(HttpStatusCode.BadRequest, confirm(foundId(), match = index).status, index.toString())
    val stale = foundId()
    t.clock.advance(Duration.ofMinutes(15))
    assertEquals(HttpStatusCode.BadRequest, confirm(stale).status)
    assertEquals(0, t.rowCount())
  }

  @Test
  fun twoConcurrentConfirmsOnOneIdGiveOneResultAndOne400() = testApplication {
    val t = module()
    install(t)
    repeat(5) { round ->
      val before = t.rowCount()
      val id = foundId()
      val statuses = coroutineScope { listOf("de", "en").map { language -> async { confirm(id, language = language).status } }.awaitAll() }
      // One result page (queued, or already contacted from the second round on) and one "expired".
      assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.BadRequest), statuses.sortedBy { it.value }, "round $round")
      assertTrue(t.rowCount() - before <= 1, "round $round")
    }
  }

  @Test
  fun theConfirmHoneypotGetsTheQueuedPageByteForByte() = testApplication {
    val t = module()
    install(t)
    val real = confirm(foundId()).bodyAsBytes()
    for (args in listOf(null to null, "x" to "9", foundId() to "0")) {
      val response = confirm(args.first, match = args.second, website = "https://spam.example")
      assertEquals(HttpStatusCode.OK, response.status)
      assertContentEquals(real, response.bodyAsBytes())
    }
    assertEquals(1, t.rowCount())
  }

  @Test
  fun aForeignOriginOnConfirmIs403() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    assertEquals(HttpStatusCode.Forbidden, confirm(id, headers = mapOf("Origin" to "https://evil.ch")).status)
    assertEquals(HttpStatusCode.OK, confirm(id).status, "a refused origin does not spend the lookup")
  }

  @Test
  fun anExplicitLanguageIsKeptThroughLookupAndConfirm() = testApplication {
    val t = module()
    install(t)
    val body = lookup(osm = "N1", path = "/lookup?lang=de").bodyAsText()
    assertTrue("action=\"/confirm?lang=de\"" in body, body)
    assertTrue("In welcher Sprache sollen wir schreiben?" in body)
    val response = confirm(assertNotNull(lookupIdIn(body)), path = "/confirm?lang=de")
    assertTrue("Deine Einladung ist vorgemerkt" in response.bodyAsText())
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
}
