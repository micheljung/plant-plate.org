package com.plantplate.plugins

import com.plantplate.discovery.Country
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.ScrapeResult
import com.plantplate.outreach.SubmitResult
import com.plantplate.support.ALREADY_CONTACTED_TEXT
import com.plantplate.support.FakePlaceSource
import com.plantplate.support.QUEUED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.confirm
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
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

/** Plan AC 1, 2, 4 to 7, 9 to 11: the lookup and confirm routes with fakes. */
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

  /** A TestModule with room in every rate limit and two findable places (one scraped, one OSM tag). */
  private fun module(vararg overrides: Pair<String, String>): TestModule = TestModule(*roomy, *overrides).also { t ->
    modules += t
    t.placeSource.places = listOf(
      OsmPlace("node/1", "Hiltl", "https://foo.ch", null, street = "Sihlstrasse 28", place = "Zürich"),
      OsmPlace("node/2", "Hiltl Akademie", null, "zq7tag@hiltl-akademie.ch", place = "Zürich"),
    )
    t.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", "de")
  }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private suspend fun ApplicationTestBuilder.metrics(): String = client.get("/metrics-micrometer").bodyAsText()

  private suspend fun ApplicationTestBuilder.foundId(): String {
    val response = lookup()
    assertEquals(HttpStatusCode.OK, response.status)
    return assertNotNull(lookupIdIn(response.bodyAsText()))
  }

  @Test
  fun lookupAndConfirmExistWithAndWithoutOidcAndSubmitIsGone() {
    for (env in listOf(emptyArray(), oidc)) {
      val t = module(*env)
      testApplication {
        install(t)
        assertEquals(HttpStatusCode.OK, lookup().status)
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
  fun aLookupShowsTheMatchesWithoutAnyAddress() = testApplication {
    val t = module()
    install(t)
    val response = lookup()
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertNull(response.headers[HttpHeaders.SetCookie])
    val body = response.bodyAsText()
    assertTrue("Hiltl" in body && "Hiltl Akademie" in body, body)
    assertTrue("Sihlstrasse 28, Zürich" in body, body)
    assertTrue("foo.ch" in body, "the host as text")
    assertFalse("href=\"https://foo.ch" in body, "no link to the site")
    for (secret in listOf("zq7kontakt", "zq7tag", "@")) assertFalse(secret in body, secret)
    assertEquals(2, Regex("""action="/confirm"""").findAll(body).count())
    // A detected language (scraped html lang de) travels hidden; without one the card asks, preset to the UI language (en).
    val cards = body.split("""class="card vg-match""").drop(1)
    assertEquals(2, cards.size, body)
    assertTrue(Regex("""<input type="hidden" name="language" value="de">""").containsMatchIn(cards[0]), cards[0])
    assertTrue("E-mail in German" in cards[0] && "<select" !in cards[0], cards[0])
    assertTrue("id=\"language-1\"" in cards[1] && "<option value=\"en\" selected" in cards[1] && "<option value=\"de\" selected" !in cards[1], cards[1])
    assertFalse("name=\"language\" value=" in cards[1], cards[1])
    assertEquals(listOf(FakePlaceSource.Search(Country.CH, "Zürich", null, "Hiltl")), t.placeSource.searches)
    assertTrue("lookup_total{outcome=\"found\"}" in metrics())
    assertTrue("lookup_pending 1.0" in metrics())
  }

  @Test
  fun confirmingQueuesTheChosenAddressWithTheLookupsLanguageOnce() = testApplication {
    val t = module()
    install(t)
    val id = foundId()
    val response = confirm(id, match = "0", language = "en")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    val body = response.bodyAsText()
    assertTrue(QUEUED_TEXT in body)
    assertFalse("zq7kontakt" in body)
    val row = assertNotNull(t.repo.findByAddress("zq7kontakt@foo.ch"))
    assertEquals("queued" to "en", row.status to row.language)
    // The lookup is spent: the same or another match gives "expired".
    for (match in listOf("0", "1")) assertEquals(HttpStatusCode.BadRequest, confirm(id, match = match).status)
    assertEquals(1, t.rowCount())
    assertTrue("lookup_confirm_total{outcome=\"queued\"}" in metrics())
    assertTrue("lookup_confirm_total{outcome=\"expired\"}" in metrics())
  }

  @Test
  fun anOsmTagAddressIsConfirmedLikeAScrapedOne() = testApplication {
    val t = module()
    install(t)
    assertTrue(QUEUED_TEXT in confirm(foundId(), match = "1").bodyAsText())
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
    val response = lookup()
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Daily limit reached" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByNameCalls.get())
    assertTrue("lookup_total{outcome=\"queue_full\"}" in metrics())
  }

  @Test
  fun notFoundLinksUpToThreeWebsitesAndStoresNothing() = testApplication {
    val t = module()
    install(t)
    t.placeSource.places = (1..4).map { OsmPlace("node/$it", "Hiltl $it", "https://site$it.ch", null) }
    val response = lookup()
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()
    assertTrue("Nothing found" in body, body)
    assertTrue("contact form" in body)
    for (n in 1..3) assertTrue("<a href=\"https://site$n.ch/\" rel=\"noopener noreferrer\">site$n.ch</a>" in body, body)
    assertFalse("site4.ch" in body)
    assertFalse("did not respond in time" in body)
    assertNull(lookupIdIn(body))
    assertTrue("lookup_pending 0.0" in metrics())
    assertTrue("lookup_total{outcome=\"not_found\"}" in metrics())
    assertEquals(0, t.rowCount())
  }

  @Test
  fun notFoundSaysWhenWebsitesDidNotAnswerInTime() = testApplication {
    val t = module("LOOKUP_TIMEOUT_SECONDS" to "2", "LOOKUP_LOCK_WAIT_SECONDS" to "1")
    install(t)
    t.placeSource.places = t.placeSource.places.take(1)
    t.scraper.behaviour = { awaitCancellation() }
    val body = lookup().bodyAsText()
    assertTrue("Nothing found" in body)
    assertTrue("did not respond in time" in body)
    assertTrue("href=\"https://foo.ch/\"" in body)
    assertFalse("zq7tag" in body)
  }

  @Test
  fun overpassFailuresAndTimeoutsAnswer503Unavailable() = testApplication {
    val t = module("LOOKUP_TIMEOUT_SECONDS" to "2", "LOOKUP_LOCK_WAIT_SECONDS" to "1")
    install(t)
    t.placeSource.then { throw DiscoveryException("Overpass returned HTTP 500") }
    t.placeSource.then { awaitCancellation() }
    for (attempt in 1..2) {
      val response = lookup()
      assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
      assertTrue("Temporarily unavailable" in response.bodyAsText())
    }
    assertTrue("lookup_total{outcome=\"unavailable\"} 2.0" in metrics())
  }

  @Test
  fun aBusyLockAnswers503LockBusyAndChargesNothing() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    install(t)
    t.placeSource.lockHeld = true
    assertEquals(HttpStatusCode.ServiceUnavailable, lookup().status)
    val metrics = metrics()
    assertTrue("lookup_total{outcome=\"lock_busy\"} 1.0" in metrics, metrics)
    assertFalse("global_limited" in metrics)
    t.placeSource.lockHeld = false
    assertEquals(HttpStatusCode.OK, lookup().status, "the one budget unit is still there")
  }

  @Test
  fun anExhaustedGlobalBudgetAnswers503GlobalLimited() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "1")
    install(t)
    assertEquals(HttpStatusCode.OK, lookup().status)
    assertEquals(HttpStatusCode.ServiceUnavailable, lookup().status)
    assertEquals(1, t.placeSource.searches.size)
    assertTrue("lookup_total{outcome=\"global_limited\"} 1.0" in metrics())
  }

  @Test
  fun aZeroGlobalBudgetPausesTheLookup() = testApplication {
    val t = module("LOOKUP_GLOBAL_PER_HOUR" to "0")
    install(t)
    val response = lookup()
    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
    assertTrue("Temporarily unavailable" in response.bodyAsText())
    assertEquals(0, t.placeSource.findByNameCalls.get())
    assertTrue(t.scraper.calls.isEmpty())
    val metrics = metrics()
    assertTrue("lookup_total{outcome=\"paused\"} 1.0" in metrics, metrics)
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
    for (index in listOf(null, "-1", "x", "2")) assertEquals(HttpStatusCode.BadRequest, confirm(foundId(), match = index).status, index.toString())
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
      val statuses = coroutineScope { listOf("0", "1").map { m -> async { confirm(id, match = m).status } }.awaitAll() }
      // One result page (queued, or already contacted once both addresses are in) and one "expired".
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
    val body = lookup(path = "/lookup?lang=de").bodyAsText()
    assertTrue("action=\"/confirm?lang=de\"" in body, body)
    assertTrue("Welchen Betrieb meinst du?" in body)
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
    assertEquals(HttpStatusCode.OK, lookup(headers = a).status)
    assertEquals(HttpStatusCode.OK, lookup(headers = a).status)
    repeat(3) { assertEquals(HttpStatusCode.TooManyRequests, lookup(headers = a).status) }
    assertEquals(HttpStatusCode.OK, lookup(headers = b).status)
    assertEquals(3, t.placeSource.searches.size)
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

  private suspend fun ApplicationTestBuilder.statusFrom(ip: String): HttpStatusCode = lookup(headers = mapOf("X-Forwarded-For" to ip)).status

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
