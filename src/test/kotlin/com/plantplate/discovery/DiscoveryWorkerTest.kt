package com.plantplate.discovery

import com.plantplate.support.FakePlaceSource
import com.plantplate.support.TestModule
import com.plantplate.support.install
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscoveryWorkerTest {
  private val t = TestModule("DISCOVERY_MAX_PLACES" to "3")
  private val repo = t.discoveryRepo

  @AfterTest
  fun tearDown() {
    t.close()
  }

  private fun place(n: Int, website: String? = "https://place$n.ch", email: String? = null) =
    OsmPlace("node/$n", "Place $n", website, email)

  private suspend fun job(id: Long) = assertNotNull(repo.findJob(id))

  @Test
  fun aJobStoresCandidatesUsingTheOsmAddressFirstAndScrapingOtherwise() = runBlocking {
    t.placeSource.places = listOf(
      place(1, email = "Info@Place1.ch"),
      place(2),
      place(3, website = "https://www.place3.ch", email = null),
    )
    t.scraper.results["https://place2.ch/"] = ScrapeResult("anna@place2.ch", "fr")
    t.scraper.results["https://www.place3.ch/"] = ScrapeResult("info@place3.ch", "de-CH")
    val id = repo.insertJob(Country.CH, "Bern", "Bern")
    assertTrue(t.discoveryWorker().processNext())
    assertFalse(t.discoveryWorker().processNext(), "no job left")

    assertEquals(listOf(FakePlaceSource.Search(Country.CH, "Bern", "Bern")), t.placeSource.searches)
    assertEquals(setOf("https://place2.ch/", "https://www.place3.ch/"), t.scraper.calls.toSet(), "the OSM address is not scraped")
    val job = job(id)
    assertEquals("done" to null, job.status to job.message)
    assertEquals(3L to 3L, job.places_found to job.scraped)
    val rows = repo.listByJob(id).associateBy { it.osm_id }
    with(rows.getValue("node/1")) {
      assertEquals("info@place1.ch", address)
      assertEquals("de", language)
      assertEquals(1L, looks_safe)
      assertNotNull(scraped_at)
    }
    with(rows.getValue("node/2")) {
      assertEquals("anna@place2.ch", address)
      assertEquals("en", language)
      assertEquals(0L, looks_safe)
    }
    with(rows.getValue("node/3")) {
      assertEquals("info@place3.ch", address)
      assertEquals("de", language)
      assertEquals(1L, looks_safe)
      assertEquals("pending", status)
      assertFalse(in_registry)
    }
  }

  /**
   * A chain site's contact page: one address per location in the same block as its street and city.
   * The local parts name no city, so only the page context tells the locations apart.
   */
  private val chainPage = """
    <p>Marktgasse 3, 3011 Bern filiale1@kette.ch</p>
    <p>Bahnhofstrasse 10, 8001 Zürich filiale2@kette.ch</p>
  """.trimIndent()

  private fun scraped(html: String, complete: Boolean = true) =
    ScrapeResult(ScraperParsing.findAddress(html, "kette.ch", emptySet()), "de", ScraperParsing.findHits(html, emptySet()), complete)

  @Test
  fun eachChainCandidateGetsTheAddressOfItsOwnLocation() = runBlocking {
    t.placeSource.places = listOf(
      OsmPlace("node/1", "Kette", "https://kette.ch", null, street = "Marktgasse 3", place = "Bern", postcode = "3011"),
      OsmPlace("node/2", "Kette", "https://kette.ch", null, street = "Bahnhofstrasse 10", place = "Zürich", postcode = "8001"),
    )
    t.scraper.results["https://kette.ch/"] = scraped(chainPage)
    val id = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    val rows = repo.listByJob(id).associateBy { it.osm_id }
    assertEquals("filiale1@kette.ch", rows.getValue("node/1").address)
    assertEquals("filiale2@kette.ch", rows.getValue("node/2").address)
    assertEquals(listOf("https://kette.ch/", "https://kette.ch/"), t.scraper.calls)
    assertEquals(2L, job(id).scraped)
  }

  @Test
  fun anAmbiguousSiteGivesTheCandidateNoAddress() = runBlocking {
    // Two own branch addresses and neither near the place's street or city, none generic: never a guess,
    // and the foreign address on the same site is no hint either (the site has own addresses).
    t.placeSource.places = listOf(
      OsmPlace("node/1", "Kette", "https://kette.ch", "events@elsewhere.ch", street = "Seeweg 1", place = "Thun", postcode = "3600"),
    )
    t.scraper.results["https://kette.ch/"] = scraped(chainPage + "\n<p>Events: kette.events@gmail.com</p>")
    val id = repo.insertJob(Country.CH, "Thun", null)
    t.discoveryWorker().processNext()
    with(repo.listByJob(id).single()) {
      assertNull(address)
      assertNotNull(scraped_at)
      assertEquals(0L, looks_safe)
    }
  }

  @Test
  fun aSingleAddressSiteResolvesOnlyWhenReadCompletely() = runBlocking {
    t.placeSource.places = listOf(place(1), place(2))
    t.scraper.results["https://place1.ch/"] = ScrapeResult("reservation@place1.ch", "de", listOf(AddressHit("reservation@place1.ch", "Tisch reservieren")), complete = true)
    // The same page with a contact page that failed: rule (a) is barred, and the address is not generic.
    t.scraper.results["https://place2.ch/"] = ScrapeResult("reservation@place2.ch", "de", listOf(AddressHit("reservation@place2.ch", "Tisch reservieren")), complete = false)
    val id = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    val rows = repo.listByJob(id).associateBy { it.osm_id }
    assertEquals("reservation@place1.ch", rows.getValue("node/1").address)
    assertNull(rows.getValue("node/2").address)
  }

  @Test
  fun aForeignOsmTagNextToAWebsiteIsScrapedInstead() = runBlocking {
    t.placeSource.places = listOf(place(1, email = "someone@elsewhere.ch"), place(2, website = null, email = "wirt@gmail.com"))
    t.scraper.results["https://place1.ch/"] = ScrapeResult("info@place1.ch", "de")
    val id = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    val rows = repo.listByJob(id).associateBy { it.osm_id }
    assertEquals("info@place1.ch", rows.getValue("node/1").address)
    assertEquals("wirt@gmail.com", rows.getValue("node/2").address, "without a website the tag stands")
    assertEquals(listOf("https://place1.ch/"), t.scraper.calls)
  }

  @Test
  fun aSiteWithOnlyAForeignAddressKeepsItAsAHintThatNeverLooksSafe() = runBlocking {
    t.placeSource.places = listOf(place(1), place(2, email = "info@elsewhere.ch"))
    // info@ would look safe on its own domain; a freemail one is only a hint.
    t.scraper.results["https://place1.ch/"] = scraped("<p>Reservationen: info@gmail.com</p>")
    t.scraper.results["https://place2.ch/"] = scraped("<p>Reservationen: info@gmail.com</p>")
    val id = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    for (row in repo.listByJob(id)) {
      assertEquals("info@gmail.com", row.address, "the scraped hint comes before the foreign tag")
      assertEquals(0L, row.looks_safe)
      assertNotNull(row.scraped_at)
    }
    assertFalse(ReviewHeuristic.looksSafe("info@gmail.com", "https://place1.ch"))
  }

  @Test
  fun aForeignOsmTagIsTheHintWhenTheSiteShowsNoAddress(): Unit = runBlocking {
    t.placeSource.places = listOf(place(1, email = "Wirt@Gmail.com"))
    val id = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    assertEquals(listOf("https://place1.ch/"), t.scraper.calls, "a foreign tag next to a website is scraped")
    with(repo.listByJob(id).single()) {
      assertEquals("wirt@gmail.com", address)
      assertEquals(0L, looks_safe)
      assertNotNull(scraped_at)
    }
  }

  @Test
  fun placesAreDedupedByOsmIdAcrossJobs() = runBlocking {
    t.placeSource.places = listOf(place(1), place(2))
    val first = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    t.placeSource.places = listOf(place(2), place(3))
    val second = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    assertEquals(listOf("node/1", "node/2"), repo.listByJob(first).map { it.osm_id })
    assertEquals(listOf("node/3"), repo.listByJob(second).map { it.osm_id })
    assertEquals(3, t.scraper.calls.size, "a scraped place is not scraped again")
    assertEquals(2L to 2L, job(second).places_found to job(second).scraped)
    assertEquals("done", job(second).status)
  }

  @Test
  fun aSearchWithoutRegionIsStillBoundedByMaxPlaces() = runBlocking {
    t.placeSource.places = (1..10).map { place(it) }
    val id = repo.insertJob(Country.DE, "Neustadt", null)
    t.discoveryWorker().processNext()
    assertEquals(3, repo.listByJob(id).size)
    assertEquals(3L, job(id).places_found)
    assertEquals(3, t.scraper.calls.size)
  }

  @Test
  fun aPlaceSourceFailureFailsTheJobWithItsMessage() = runBlocking {
    t.placeSource.then { throw DiscoveryException("Overpass is busy (HTTP 429); try again later") }
    t.placeSource.then { throw IllegalStateException("boom with secret details") }
    val busy = repo.insertJob(Country.CH, "Bern", null)
    val broken = repo.insertJob(Country.CH, "Thun", null)
    t.discoveryWorker().processNext()
    t.discoveryWorker().processNext()
    assertEquals("failed" to "Overpass is busy (HTTP 429); try again later", job(busy).status to job(busy).message)
    assertEquals("failed" to "Internal error (IllegalStateException)", job(broken).status to job(broken).message)
  }

  @Test
  fun aRunningJobIsFailedAtTheNextStart() {
    val id = runBlocking {
      repo.insertJob(Country.CH, "Bern", null).also { assertTrue(repo.claimJob(it)) }
    }
    testApplication {
      install(t)
      startApplication()
      val job = job(id)
      assertEquals("failed" to DiscoveryRepository.INTERRUPTED, job.status to job.message)
    }
  }

  @Test
  fun scrapesRunAtMostFourAtATime() = runBlocking {
    val t2 = TestModule("DISCOVERY_MAX_PLACES" to "12")
    try {
      val running = AtomicInteger()
      val peak = AtomicInteger()
      t2.scraper.behaviour = {
        peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
        delay(30)
        running.decrementAndGet()
        ScrapeResult(null, null)
      }
      t2.placeSource.places = (1..12).map { place(it) }
      val id = t2.discoveryRepo.insertJob(Country.CH, "Bern", null)
      t2.discoveryWorker().processNext()
      assertEquals(12, t2.scraper.calls.size)
      assertEquals(4, peak.get())
      assertEquals(12L, t2.discoveryRepo.findJob(id)!!.scraped)
    } finally {
      t2.close()
    }
  }

  @Test
  fun cancellationLeavesTheJobRunningAndTheNextSearchScrapesTheLeftovers() = runBlocking {
    // Place 1 is settled by its OSM address before any scrape starts; place 2 hangs in its scrape.
    t.placeSource.places = listOf(place(1, email = "info@place1.ch"), place(2))
    val entered = CompletableDeferred<Unit>()
    t.scraper.behaviour = { url ->
      if (url == "https://place2.ch/") {
        entered.complete(Unit)
        awaitCancellation()
      }
      ScrapeResult(null, null)
    }
    val first = repo.insertJob(Country.CH, "Bern", null)
    val worker = launch(Dispatchers.Default) { t.discoveryWorker().processNext() }
    withTimeout(5_000) { entered.await() }
    worker.cancel()
    worker.join()

    assertEquals("running", job(first).status, "not finished as done")
    val leftover = repo.listByJob(first).single { it.osm_id == "node/2" }
    assertNull(leftover.scraped_at, "no empty scrape result written")
    assertNull(leftover.address)
    assertEquals(1L, repo.failRunningJobs())
    assertEquals("failed" to DiscoveryRepository.INTERRUPTED, job(first).status to job(first).message)

    // The same search again: the unscraped leftover moves to the new job and is scraped.
    t.scraper.behaviour = null
    t.scraper.results["https://place2.ch/"] = ScrapeResult("info@place2.ch", "de")
    val second = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    val adopted = repo.listByJob(second).single()
    assertEquals("node/2", adopted.osm_id)
    assertEquals("info@place2.ch", adopted.address)
    assertNotNull(adopted.scraped_at)
    assertEquals("done", job(second).status)
    assertEquals(listOf("node/1"), repo.listByJob(first).map { it.osm_id })
  }

  @Test
  fun anEditMadeWhileTheScrapeRunsKeepsTheEditedAddress() = runBlocking {
    t.placeSource.places = listOf(place(1))
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    t.scraper.behaviour = {
      entered.complete(Unit)
      release.await()
      ScrapeResult("scraped@place1.ch", "en")
    }
    val id = repo.insertJob(Country.CH, "Bern", null)
    val worker = launch(Dispatchers.Default) { t.discoveryWorker().processNext() }
    withTimeout(5_000) { entered.await() }
    val candidate = repo.listByJob(id).single()
    assertTrue(repo.editCandidate(candidate.id, "edited@place1.ch", "de", looksSafe = true))
    release.complete(Unit)
    worker.join()

    val row = repo.listByJob(id).single()
    assertEquals("edited@place1.ch" to "de", row.address to row.language)
    assertEquals(1L, row.looks_safe)
    assertEquals(t.clock.millis(), row.scraped_at)
    assertEquals("done" to 1L, job(id).status to job(id).scraped)
  }

  @Test
  fun anEditedPlaceIsNotRescrapedByALaterSearch() = runBlocking {
    // The first job is stopped before the scrape, so the place stays pending and unscraped.
    t.placeSource.places = listOf(place(1))
    val first = repo.insertJob(Country.CH, "Bern", null)
    t.scraper.behaviour = { awaitCancellation() }
    val worker = launch(Dispatchers.Default) { t.discoveryWorker().processNext() }
    withTimeout(5_000) { while (t.scraper.calls.isEmpty()) delay(10) }
    worker.cancel()
    worker.join()
    repo.failRunningJobs()
    val candidate = repo.listByJob(first).single()
    assertNull(candidate.scraped_at)
    assertTrue(repo.editCandidate(candidate.id, "edited@place1.ch", "de", looksSafe = true))

    t.scraper.behaviour = null
    t.scraper.results["https://place1.ch/"] = ScrapeResult("scraped@place1.ch", "en")
    val second = repo.insertJob(Country.CH, "Bern", null)
    t.discoveryWorker().processNext()
    assertEquals(1, t.scraper.calls.size, "the edited place is not scraped again")
    assertEquals(emptyList(), repo.listByJob(second))
    val row = repo.listByJob(first).single()
    assertEquals("edited@place1.ch" to "de", row.address to row.language)
    assertEquals("done" to 1L, job(second).status to job(second).scraped)
  }

  @Test
  fun osmDataIsSanitised() {
    val place = DiscoveryWorker.sanitize(OsmPlace("node/1", " Bär\u0000en\n" + "x".repeat(300), "roessli.ch", null))
    assertEquals(200, place.name!!.length)
    assertFalse(place.name.any { it.isISOControl() })
    assertEquals("http://roessli.ch/", place.website)
    assertNull(DiscoveryWorker.sanitize(OsmPlace("node/2", null, "javascript:alert(1)", null)).website)
    assertNull(DiscoveryWorker.sanitize(OsmPlace("node/3", null, "ftp://roessli.ch", null)).website)
    assertNull(DiscoveryWorker.sanitize(OsmPlace("node/4", "   ", null, null)).name)
  }
}
