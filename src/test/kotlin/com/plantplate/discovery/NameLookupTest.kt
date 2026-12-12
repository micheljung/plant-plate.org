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

class NameLookupTest {
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val places = FakePlaceSource()
  private val scraper = FakeScraper()

  private fun lookup(
    vararg overrides: Pair<String, String>,
    budget: GlobalBudget = GlobalBudget(120, clock),
  ): NameLookup = NameLookup(places, scraper, testConfig(*overrides), budget)

  private fun NameLookup.run(name: String, timeout: Duration = Duration.ofSeconds(10)): LookupOutcome =
    runBlocking { lookup(Country.CH, "Zürich", name, timeout) }

  private fun place(n: Int, name: String, email: String? = null, website: String? = null, street: String? = null) =
    OsmPlace("node/$n", name, website, email, street = street, place = "Zürich")

  private fun found(outcome: LookupOutcome): List<Match> = assertIs<LookupOutcome.Found>(outcome).matches

  @Test
  fun matchesAreFilteredByTheFoldedNameAndRankedExactPrefixSubstring() {
    places.places = listOf(
      place(1, "Haus Hiltl", email = "haus@hiltl.ch"),
      place(2, "Tibits", email = "info@tibits.ch"),
      place(3, "Hiltl Dachterrasse", email = "dach@hiltl.ch"),
      place(4, "HILTL", email = "info@hiltl.ch", street = "Sihlstrasse 28"),
    )
    val matches = found(lookup().run("Hiltl"))
    assertEquals(listOf("HILTL", "Hiltl Dachterrasse", "Haus Hiltl"), matches.map { it.name })
    assertEquals(listOf("info@hiltl.ch", "dach@hiltl.ch", "haus@hiltl.ch"), matches.map { it.address })
    assertEquals("Sihlstrasse 28", matches.first().street)
    assertEquals("Zürich", matches.first().place)
    assertEquals(listOf(FakePlaceSource.Search(Country.CH, "Zürich", null, "Hiltl")), places.searches)
    assertTrue(scraper.calls.isEmpty(), "OSM addresses need no scrape")
  }

  @Test
  fun languageHintComesFromTheTagsOfATagOnlyPlace() {
    places.places = listOf(
      OsmPlace("node/1", "Hiltl", null, "info@hiltl.ch", postcode = "10115"),
      OsmPlace("node/2", "Hiltl Zwei", null, "info@hiltl2.ch", postcode = "8001"),
    )
    assertEquals(listOf("de", null), found(lookup().run("Hiltl")).map { it.languageHint })
  }

  @Test
  fun languageHintComesFromTheScrapedHtmlLang() {
    places.places = listOf(place(1, "Hiltl", website = "https://hiltl.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", "en-GB")
    assertEquals(listOf("en"), found(lookup().run("Hiltl")).map { it.languageHint })
    // An unsupported page language is no hint: the visitor is asked.
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", "fr-CH")
    assertEquals(listOf(null), found(lookup().run("Hiltl")).map { it.languageHint })
  }

  @Test
  fun accentsAndSharpSAreFoldedInTheSecondFilter() {
    places.places = listOf(place(1, "Café Zähringer", email = "a@zaehringer.ch"), place(2, "Gasthaus Straße", email = "b@strasse.ch"))
    assertEquals(listOf("Café Zähringer"), found(lookup().run("Cafe Zahringer")).map { it.name })
    assertEquals(listOf("Gasthaus Straße"), found(lookup().run("Strasse")).map { it.name })
  }

  @Test
  fun atMostFiveMatchesAndNoScrapeBeyondThem() {
    places.places = (1..7).map { place(it, "Hiltl $it", email = "info@hiltl$it.ch") } +
      place(8, "Hiltl 8", website = "https://hiltl8.ch")
    val matches = found(lookup().run("Hiltl"))
    assertEquals((1..5).map { "Hiltl $it" }, matches.map { it.name })
    assertTrue(scraper.calls.isEmpty(), "the best five were settled without scraping")
  }

  @Test
  fun aScrapedAddressCountsOnlyOnTheOsmWebsitesOwnDomain() {
    places.places = listOf(
      place(1, "Hiltl Own", website = "https://www.own.ch"),
      place(2, "Hiltl Agency", website = "https://agency-client.ch"),
      place(3, "Hiltl Moved", website = "https://old.ch"),
      place(4, "Hiltl Mail", email = "hiltl.mail@gmail.com"),
    )
    scraper.results["https://www.own.ch/"] = ScrapeResult("zq7kontakt@own.ch", "de")
    scraper.results["https://agency-client.ch/"] = ScrapeResult("info@webagency.ch", "de")
    // The site redirects to another domain; the scraper reports the address found there.
    scraper.results["https://old.ch/"] = ScrapeResult("info@new.ch", "de")
    val matches = found(lookup().run("Hiltl"))
    assertEquals(listOf("Hiltl Own" to "zq7kontakt@own.ch", "Hiltl Mail" to "hiltl.mail@gmail.com"), matches.map { it.name to it.address })
    assertEquals("www.own.ch", matches.first().websiteHost)
    assertEquals(null, matches.last().websiteHost)
    assertEquals(setOf("https://www.own.ch/", "https://agency-client.ch/", "https://old.ch/"), scraper.calls.toSet())
  }

  @Test
  fun anOsmTagNextToAWebsiteCountsOnlyOnThatWebsitesDomain() {
    places.places = listOf(
      place(1, "Hiltl Own Tag", email = "info@own.ch", website = "https://www.own.ch"),
      place(2, "Hiltl Foreign Tag", email = "victim@target.ch", website = "https://foreign.ch"),
      place(3, "Hiltl Foreign Fallback", email = "victim@target.ch", website = "https://fallback.ch"),
      place(4, "Hiltl Foreign Dropped", email = "victim@target.ch", website = "https://dropped.ch"),
      place(5, "Hiltl No Website", email = "hiltl.mail@gmail.com"),
    )
    // A foreign tag is ignored and the website is scraped instead: its own-domain address is used,
    // anything else (or nothing) drops the place.
    scraper.results["https://foreign.ch/"] = ScrapeResult("kontakt@foreign.ch", "de")
    scraper.results["https://fallback.ch/"] = ScrapeResult("victim@target.ch", "de")
    val matches = found(lookup().run("Hiltl"))
    assertEquals(
      setOf(
        "Hiltl Own Tag" to "info@own.ch",
        "Hiltl Foreign Tag" to "kontakt@foreign.ch",
        "Hiltl No Website" to "hiltl.mail@gmail.com",
      ),
      matches.map { it.name to it.address }.toSet(),
    )
    assertEquals("www.own.ch", matches.first { it.name == "Hiltl Own Tag" }.websiteHost)
    // The matching tag needed no scrape; the three places with a foreign tag were scraped.
    assertEquals(setOf("https://foreign.ch/", "https://fallback.ch/", "https://dropped.ch/"), scraper.calls.toSet())
  }

  @Test
  fun ownDomainIgnoresCaseAndWww() {
    assertTrue(NameLookup.ownDomain("Info@Own.CH", "https://www.own.ch/menu"))
    assertFalse(NameLookup.ownDomain("info@mail.own.ch", "https://own.ch"))
    assertFalse(NameLookup.ownDomain("info@own.ch.evil.example", "https://own.ch"))
  }

  @Test
  fun withoutUsableMatchesUpToThreeWebsitesAreHinted() {
    places.places = (1..5).map { place(it, "Hiltl $it", website = "https://hiltl$it.ch") } + place(6, "Hiltl 6")
    val outcome = assertIs<LookupOutcome.NotFound>(lookup().run("Hiltl"))
    assertEquals(listOf("https://hiltl1.ch/", "https://hiltl2.ch/", "https://hiltl3.ch/"), outcome.websites)
    assertFalse(outcome.incomplete)
    places.places = emptyList()
    assertEquals(LookupOutcome.NotFound(emptyList(), false), lookup().run("Hiltl"))
  }

  @Test
  fun scrapesThatOutliveTheBudgetAreDroppedAndMarkTheResultIncomplete() {
    places.places = listOf(place(1, "Hiltl", website = "https://hiltl.ch"), place(2, "Hiltl 2", website = "https://hiltl2.ch"))
    scraper.behaviour = { awaitCancellation() }
    val started = System.nanoTime()
    val outcome = assertIs<LookupOutcome.NotFound>(lookup().run("Hiltl", timeout = Duration.ofMillis(500)))
    assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
    assertTrue(outcome.incomplete)
    assertEquals(listOf("https://hiltl.ch/", "https://hiltl2.ch/"), outcome.websites)
  }

  @Test
  fun aSlowScrapeDropsOnlyItsCandidate() {
    places.places = listOf(place(1, "Hiltl", website = "https://slow.ch"), place(2, "Hiltl 2", website = "https://fast.ch"))
    scraper.behaviour = { url -> if ("slow" in url) awaitCancellation() else ScrapeResult("info@fast.ch", null) }
    val matches = found(lookup().run("Hiltl", timeout = Duration.ofMillis(500)))
    assertEquals(listOf("info@fast.ch"), matches.map { it.address })
  }

  @Test
  fun aFailingScrapeDropsOnlyItsCandidate() {
    places.places = listOf(place(1, "Hiltl", website = "https://broken.ch"), place(2, "Hiltl 2", website = "https://fast.ch"))
    scraper.behaviour = { url -> if ("broken" in url) error("boom") else ScrapeResult("info@fast.ch", null) }
    assertEquals(listOf("info@fast.ch"), found(lookup().run("Hiltl")).map { it.address })
  }

  @Test
  fun overpassFailuresAndTimeoutsAreUnavailable() {
    places.then { throw DiscoveryException("Overpass returned HTTP 500") }
    assertSame(LookupOutcome.Unavailable, lookup().run("Hiltl"))
    places.then { awaitCancellation() }
    val started = System.nanoTime()
    assertSame(LookupOutcome.Unavailable, lookup().run("Hiltl", timeout = Duration.ofMillis(300)))
    assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
  }

  @Test
  fun aBusyLockAnswersLockBusyAndLeavesTheBudgetUntouched() {
    val budget = GlobalBudget(5, clock)
    places.lockHeld = true
    places.places = listOf(place(1, "Hiltl", email = "info@hiltl.ch"))
    assertSame(LookupOutcome.LockBusy, lookup(budget = budget).run("Hiltl"))
    assertEquals(5, budget.remaining())
    assertTrue(places.searches.isEmpty())
  }

  @Test
  fun anExhaustedBudgetAnswersGlobalLimitedWithoutAnOverpassRequest() {
    val budget = GlobalBudget(1, clock)
    assertTrue(budget.tryCharge())
    places.places = listOf(place(1, "Hiltl", email = "info@hiltl.ch"))
    assertSame(LookupOutcome.GlobalLimited, lookup(budget = budget).run("Hiltl"))
    assertTrue(places.searches.isEmpty())
    assertEquals(1, places.findByNameCalls.get())
  }

  @Test
  fun theBudgetIsChargedExactlyOncePerOverpassRequest() {
    val budget = GlobalBudget(5, clock)
    places.places = listOf(place(1, "Hiltl", website = "https://hiltl.ch"), place(2, "Hiltl 2", website = "https://hiltl2.ch"))
    scraper.results["https://hiltl.ch/"] = ScrapeResult("info@hiltl.ch", null)
    found(lookup(budget = budget).run("Hiltl"))
    assertEquals(4, budget.remaining())
    lookup(budget = budget).run("Nothing")
    assertEquals(3, budget.remaining())
  }

  @Test
  fun aZeroGlobalBudgetPausesWithoutAnyCall() {
    places.places = listOf(place(1, "Hiltl", website = "https://hiltl.ch"))
    assertSame(LookupOutcome.Paused, lookup("LOOKUP_GLOBAL_PER_HOUR" to "0", budget = GlobalBudget(0, clock)).run("Hiltl"))
    assertEquals(0, places.findByNameCalls.get())
    assertTrue(scraper.calls.isEmpty())
  }

  @Test
  fun aMatchsToStringOmitsTheAddress() {
    val match = Match("Hiltl", "Sihlstrasse 28", "Zürich", "hiltl.ch", "zq7kontakt@hiltl.ch", "node/7", "https://hiltl.ch/zq7site", null)
    for (field in listOf("zq7kontakt", "node/7", "zq7site")) assertFalse(field in match.toString(), match.toString())
  }
}
