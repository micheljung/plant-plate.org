package com.plantplate.discovery

import com.plantplate.support.FakePlaceSource
import com.plantplate.support.FakeScraper
import com.plantplate.support.MutableClock
import com.plantplate.support.testConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [NameLookup.resolve]: one picked object through [FakePlaceSource.findById], then its address. */
class NameLookupTest {
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val places = FakePlaceSource()
  private val scraper = FakeScraper()
  private val n1 = OsmRef.parse("N1")!!

  private fun lookup(
    vararg overrides: Pair<String, String>,
    budget: GlobalBudget = GlobalBudget(120, clock),
  ): NameLookup = NameLookup(places, scraper, testConfig(*overrides), budget, com.plantplate.discovery.PlaceDetailsCache(clock))

  private fun NameLookup.run(timeout: Duration = Duration.ofSeconds(10)): LookupOutcome =
    runBlocking { resolve(n1, timeout) }

  /** Seeds `N1` as [place]. */
  private fun pick(place: OsmPlace) {
    places.byId[n1] = place
  }

  private fun place(name: String = "Hiltl", email: String? = null, website: String? = null, street: String? = null) =
    OsmPlace("node/1", name, website, email, street = street, place = "Zürich")

  private fun found(outcome: LookupOutcome): Match = assertIs<LookupOutcome.Found>(outcome).matches.single()

  @Test
  fun anOsmAddressNeedsNoScrape() {
    pick(place(email = "info@hiltl.ch", street = "Sihlstrasse 28"))
    val match = found(lookup().run())
    assertEquals("Hiltl" to "info@hiltl.ch", match.name to match.address)
    assertEquals("Sihlstrasse 28", match.street)
    assertEquals("Zürich", match.place)
    assertEquals(1, places.findByIdCalls.get())
    assertTrue(scraper.calls.isEmpty(), "OSM addresses need no scrape")
  }

  @Test
  fun languageHintComesFromTheTagsOfATagOnlyPlace() {
    pick(OsmPlace("node/1", "Hiltl", null, "info@hiltl.ch", postcode = "10115"))
    assertEquals("de", found(lookup().run()).languageHint)
    pick(OsmPlace("node/1", "Hiltl", null, "info@hiltl.ch", postcode = "8001"))
    assertEquals(null, found(lookup().run()).languageHint)
  }

  @Test
  fun languageHintComesFromTheScrapedHtmlLang() {
    pick(place(website = "https://hiltl.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", "en-GB")
    assertEquals("en", found(lookup().run()).languageHint)
    // An unsupported page language is no hint: the visitor is asked.
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", "fr-CH")
    assertEquals(null, found(lookup().run()).languageHint)
  }

  @Test
  fun aScrapedAddressCountsOnlyOnTheOsmWebsitesOwnDomain() {
    pick(place(website = "https://www.own.ch"))
    scraper.results["https://www.own.ch/"] = ScrapeResult("zq7kontakt@own.ch", "de")
    val match = found(lookup().run())
    assertEquals("zq7kontakt@own.ch", match.address)
    assertEquals("www.own.ch", match.websiteHost)
    // An agency address, or the address of the domain a site redirected to, is no match.
    pick(place(website = "https://agency-client.ch"))
    scraper.results["https://agency-client.ch/"] = ScrapeResult("info@webagency.ch", "de")
    assertEquals(LookupOutcome.NotFound(listOf("https://agency-client.ch/"), false, NotFoundReason.NO_ADDRESS_ON_PAGES), lookup().run())
    pick(place(website = "https://old.ch"))
    scraper.results["https://old.ch/"] = ScrapeResult("info@new.ch", "de")
    assertEquals(LookupOutcome.NotFound(listOf("https://old.ch/"), false, NotFoundReason.NO_ADDRESS_ON_PAGES), lookup().run())
    // Without a website the tag stands unchecked.
    pick(place(email = "hiltl.mail@gmail.com"))
    val mail = found(lookup().run())
    assertEquals("hiltl.mail@gmail.com", mail.address)
    assertEquals(null, mail.websiteHost)
  }

  @Test
  fun anOsmTagNextToAWebsiteCountsOnlyOnThatWebsitesDomain() {
    pick(place(email = "info@own.ch", website = "https://www.own.ch"))
    assertEquals("info@own.ch", found(lookup().run()).address)
    assertTrue(scraper.calls.isEmpty(), "the matching tag needed no scrape")
    // A foreign tag is ignored and the website is scraped instead: its own-domain address is used,
    // anything else (or nothing) drops the place.
    pick(place(email = "victim@target.ch", website = "https://foreign.ch"))
    scraper.results["https://foreign.ch/"] = ScrapeResult("kontakt@foreign.ch", "de")
    assertEquals("kontakt@foreign.ch", found(lookup().run()).address)
    pick(place(email = "victim@target.ch", website = "https://fallback.ch"))
    scraper.results["https://fallback.ch/"] = ScrapeResult("victim@target.ch", "de")
    assertIs<LookupOutcome.NotFound>(lookup().run())
    pick(place(email = "victim@target.ch", website = "https://dropped.ch"))
    assertIs<LookupOutcome.NotFound>(lookup().run())
    assertEquals(listOf("https://foreign.ch/", "https://fallback.ch/", "https://dropped.ch/"), scraper.calls.toList())
  }

  @Test
  fun ownDomainIgnoresCaseAndWww() {
    assertTrue(NameLookup.ownDomain("Info@Own.CH", "https://www.own.ch/menu"))
    assertFalse(NameLookup.ownDomain("info@mail.own.ch", "https://own.ch"))
    assertFalse(NameLookup.ownDomain("info@own.ch.evil.example", "https://own.ch"))
  }

  @Test
  fun withoutAnAddressTheWebsiteIsHintedAndAnUnknownObjectIsNotFound() {
    pick(place(website = "https://hiltl.ch"))
    val outcome = assertIs<LookupOutcome.NotFound>(lookup().run())
    assertEquals(listOf("https://hiltl.ch/"), outcome.websites)
    assertFalse(outcome.incomplete)
    assertEquals(NotFoundReason.NO_ADDRESS_ON_PAGES, outcome.reason)
    places.byId.clear()
    assertEquals(LookupOutcome.NotFound(emptyList(), false, NotFoundReason.NO_WEBSITE), lookup().run())
    // a form seen on a complete scrape without an address
    pick(place(website = "https://hiltl.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult(null, null, formSeen = true)
    assertEquals(LookupOutcome.NotFound(listOf("https://hiltl.ch/"), false, NotFoundReason.FORM_ONLY), lookup().run())
  }

  @Test
  fun aFormSeenNextToUnchosenHitsIsNotFormOnly() {
    pick(place(website = "https://hiltl.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult(
      null,
      null,
      hits = listOf(AddressHit("filiale.a@hiltl.ch", "Marktgasse 3, 3011 Bern"), AddressHit("filiale.b@hiltl.ch", "Freie Strasse 1, 4051 Basel")),
      formSeen = true,
    )
    assertEquals(LookupOutcome.NotFound(listOf("https://hiltl.ch/"), false, NotFoundReason.NO_ADDRESS_ON_PAGES), lookup().run())
  }

  @Test
  fun aScrapeThatOutlivesTheBudgetIsDroppedAndMarksTheResultIncomplete() {
    pick(place(website = "https://hiltl.ch"))
    scraper.behaviour = { awaitCancellation() }
    val started = System.nanoTime()
    val outcome = assertIs<LookupOutcome.NotFound>(lookup().run(timeout = Duration.ofMillis(500)))
    assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
    assertTrue(outcome.incomplete)
    assertEquals(NotFoundReason.TIMEOUT, outcome.reason)
    assertEquals(listOf("https://hiltl.ch/"), outcome.websites)
  }

  @Test
  fun aFailingScrapeMarksTheResultIncomplete() {
    pick(place(website = "https://broken.ch"))
    scraper.behaviour = { error("boom") }
    val outcome = assertIs<LookupOutcome.NotFound>(lookup().run())
    assertTrue(outcome.incomplete)
    assertEquals(NotFoundReason.FETCH_FAILED, outcome.reason)
  }

  @Test
  fun overpassFailuresAndTimeoutsAreUnavailable() {
    places.byIdBehaviour = { throw DiscoveryException("Overpass returned HTTP 500") }
    assertSame(LookupOutcome.Unavailable, lookup().run())
    places.byIdBehaviour = { awaitCancellation() }
    val started = System.nanoTime()
    assertSame(LookupOutcome.Unavailable, lookup().run(timeout = Duration.ofMillis(300)))
    assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
  }

  @Test
  fun aBusyLockAnswersLockBusyAndLeavesTheBudgetUntouched() {
    val budget = GlobalBudget(5, clock)
    places.lockHeld = true
    pick(place(email = "info@hiltl.ch"))
    assertSame(LookupOutcome.LockBusy, lookup(budget = budget).run())
    assertEquals(5, budget.remaining())
  }

  @Test
  fun anExhaustedBudgetAnswersGlobalLimited() {
    val budget = GlobalBudget(1, clock)
    assertTrue(budget.tryCharge())
    pick(place(email = "info@hiltl.ch"))
    assertSame(LookupOutcome.GlobalLimited, lookup(budget = budget).run())
    assertEquals(1, places.findByIdCalls.get())
  }

  @Test
  fun theBudgetIsChargedExactlyOncePerOverpassRequest() {
    val budget = GlobalBudget(5, clock)
    pick(place(website = "https://hiltl.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", null)
    found(lookup(budget = budget).run())
    assertEquals(4, budget.remaining())
    places.byId.clear()
    lookup(budget = budget).run()
    assertEquals(3, budget.remaining())
  }

  @Test
  fun aZeroGlobalBudgetPausesWithoutAnyCall() {
    pick(place(website = "https://hiltl.ch"))
    assertSame(LookupOutcome.Paused, lookup("LOOKUP_GLOBAL_PER_HOUR" to "0", budget = GlobalBudget(0, clock)).run())
    assertEquals(0, places.findByIdCalls.get())
    assertTrue(scraper.calls.isEmpty())
  }

  @Test
  fun anOsmTagOnTheWebsiteDomainWinsOverAMatchingPerLocationHit() {
    pick(OsmPlace("node/1", "Kette", "https://x.ch", "info@x.ch", street = "Limmatquai 2", place = "Zürich"))
    scraper.results["https://x.ch/"] = ScrapeResult(null, null, hits = listOf(AddressHit("filiale.b@x.ch", "Limmatquai 2, 8001 Zürich")))
    assertEquals("info@x.ch", found(lookup().run()).address)
    assertTrue(scraper.calls.isEmpty(), "the tag needed no scrape")
  }

  @Test
  fun theMatcherChoosesTheBranchOfThePick() {
    val hits = listOf(AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern"), AddressHit("filiale.b@x.ch", "Limmatquai 2, 8001 Zürich"))
    scraper.results["https://x.ch/"] = ScrapeResult("filiale.a@x.ch", "de", hits = hits)
    pick(OsmPlace("node/1", "Kette", "https://x.ch", null, street = "Limmatquai 2", place = "Zürich", postcode = "8001"))
    assertEquals("filiale.b@x.ch", found(lookup().run()).address)
    // No branch matches and no generic address: not found with the website listed, complete scrape.
    pick(OsmPlace("node/1", "Kette", "https://x.ch", null, street = "Freie Strasse 1", place = "Basel", postcode = "4051"))
    assertEquals(LookupOutcome.NotFound(listOf("https://x.ch/"), false, NotFoundReason.NO_ADDRESS_ON_PAGES), lookup().run())
  }

  @Test
  fun aPartialScrapeWithoutAMatchIsNotFoundAndIncomplete() {
    pick(place(website = "https://x.ch"))
    scraper.results["https://x.ch/"] =
      ScrapeResult(null, null, hits = listOf(AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern ", at = 23)), complete = false)
    assertEquals(LookupOutcome.NotFound(listOf("https://x.ch/"), true, NotFoundReason.FETCH_FAILED), lookup().run())
    // A complete scrape with two non-matching branches and no generic address: not found, no line.
    scraper.results["https://x.ch/"] = ScrapeResult(
      null,
      null,
      hits = listOf(AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern"), AddressHit("filiale.b@x.ch", "Freie Strasse 1, 4051 Basel")),
    )
    assertEquals(LookupOutcome.NotFound(listOf("https://x.ch/"), false, NotFoundReason.NO_ADDRESS_ON_PAGES), lookup().run())
  }

  @Test
  fun aPartialScrapeThatStillResolvesIsAMatch() {
    pick(place(website = "https://x.ch"))
    scraper.results["https://x.ch/"] = ScrapeResult(
      "info@x.ch",
      null,
      hits = listOf(AddressHit("info@x.ch", ""), AddressHit("filiale.a@x.ch", "Marktgasse 3, 3011 Bern")),
      complete = false,
    )
    assertEquals("info@x.ch", found(lookup().run()).address)
  }

  @Test
  fun theScrapeGetsTheRemainingTimeLessTheMargin() {
    pick(place(website = "https://x.ch"))
    val budgets = mutableListOf<kotlin.time.Duration?>()
    val recording = object : Scraper {
      override suspend fun scrape(url: String, budget: kotlin.time.Duration?): ScrapeResult {
        budgets += budget
        return ScrapeResult(null, null)
      }
    }
    fun lookupWith(timeout: Duration) = runBlocking {
      NameLookup(places, recording, testConfig(), GlobalBudget(120, clock), PlaceDetailsCache(clock)).resolve(n1, timeout)
    }
    lookupWith(Duration.ofSeconds(10))
    val budget = checkNotNull(budgets.single())
    assertTrue(budget > kotlin.time.Duration.parse("9s") && budget <= kotlin.time.Duration.parse("9.75s"), budget.toString())
    // Less time left than the margin: a zero budget, never a negative one.
    budgets.clear()
    lookupWith(Duration.ofMillis(200))
    assertEquals(listOf<kotlin.time.Duration?>(kotlin.time.Duration.ZERO), budgets)
  }

  @Test
  fun aMatchsToStringOmitsTheAddress() {
    val match = Match("Hiltl", "Sihlstrasse 28", "Zürich", "hiltl.ch", "zq7kontakt@hiltl.ch", "node/7", "https://hiltl.ch/zq7site", null)
    for (field in listOf("zq7kontakt", "node/7", "zq7site")) assertFalse(field in match.toString(), match.toString())
  }
}
