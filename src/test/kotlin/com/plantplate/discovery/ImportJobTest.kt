package com.plantplate.discovery

import com.plantplate.outreach.Business
import com.plantplate.support.TestModule
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportJobTest {
  private val t = TestModule()
  private val repo = t.discoveryRepo
  private val listings = t.osmListings

  @AfterTest
  fun tearDown() {
    t.close()
  }

  private fun ch(n: Int, label: String = "yes") = TaggedPlace("node/$n", "Place $n", "Bern", "https://place$n.ch", label)

  private fun de(n: Int, label: String = "only") = TaggedPlace("way/$n", "Ort $n", "Berlin", null, label)

  private fun serve(chPlaces: List<TaggedPlace>, dePlaces: List<TaggedPlace>) {
    t.placeSource.tagged[Country.CH] = chPlaces
    t.placeSource.tagged[Country.DE] = dePlaces
  }

  private suspend fun runImport(worker: DiscoveryWorker = t.discoveryWorker()): com.plantplate.db.Import_job {
    val id = assertNotNull(repo.enqueueImport())
    assertTrue(worker.processNext())
    return assertNotNull(repo.findImport(id))
  }

  private suspend fun active(vararg refs: String) = refs.map { listings.isImportedListedRef(it) }

  @Test
  fun anImportStoresBothCountriesAndRepeatingItChangesNothing() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2, "only")), listOf(de(3)))
    val first = runImport()
    assertEquals("done", first.status)
    assertEquals(listOf(2L, 1L, 3L, 0L, 0L), listOf(first.ch_seen, first.de_seen, first.added, first.updated, first.stale))
    assertEquals(listOf(Country.CH, Country.DE), t.placeSource.taggedCalls.toList(), "CH then DE")
    assertEquals(listOf(true, true, true), active("node/1", "node/2", "way/3"))
    assertEquals(listOf("Place 1" to "yes"), listings.list("yes", 0).map { it.name to it.label })
    assertEquals(2L, listings.count("only"))

    val second = runImport()
    assertEquals(listOf("done", 0L, 3L, 0L), listOf(second.status, second.added, second.updated, second.stale))
    assertEquals(2L, listings.countActive("CH"))
    assertEquals(1L, listings.countActive("DE"))
  }

  @Test
  fun onlyOneImportCanBeQueuedOrRunning() = runBlocking<Unit> {
    val id = assertNotNull(repo.enqueueImport())
    assertNull(repo.enqueueImport())
    assertTrue(repo.claimImport(id))
    assertNull(repo.enqueueImport(), "running counts too")
    assertFalse(repo.claimImport(id))
    repo.finishImport(id, 0, 0, 0, 0, 0)
    assertNotNull(repo.enqueueImport())
  }

  @Test
  fun noAddressOrEmailIsStoredOrRequested() = runBlocking<Unit> {
    serve(listOf(ch(1)), listOf(de(2)))
    runImport()
    assertEquals(
      listOf("osm_ref", "country", "name", "city", "website", "label", "import_run_id", "stale_at", "created_at", "updated_at"),
      t.db.driver.executeQuery(
        null, "PRAGMA table_info(osm_listing)",
        { c -> app.cash.sqldelight.db.QueryResult.Value(buildList { while (c.next().value) add(c.getString(1)!!) }) }, 0,
      ).value,
    )
    assertEquals(0, t.rowCount().toInt(), "no recipient is created")
  }

  @Test
  fun nameAndCityAreSanitisedTheWebsiteIsRuleWAndNamelessPlacesAreSkipped() = runBlocking<Unit> {
    serve(
      listOf(
        TaggedPlace("node/1", "  Bad\u0007Name  ", "Be\u0000rn", "javascript:alert(1)", "yes"),
        TaggedPlace("node/2", null, "Bern", "https://x.ch", "yes"),
        TaggedPlace("node/3", "Bare", null, "bare.ch", "only"),
        TaggedPlace("node/1", "Duplicate", null, null, "yes"),
      ),
      emptyList(),
    )
    runImport()
    val rows = listings.list("yes", 0) + listings.list("only", 0)
    assertEquals(listOf("BadName", "Bare"), rows.map { it.name })
    assertEquals(listOf("Bern", null), rows.map { it.city })
    assertEquals(listOf(null, "http://bare.ch/"), rows.map { it.website })
    assertFalse(listings.isImportedListedRef("node/2"))
  }

  @Test
  fun aDelistSurvivesTheNextImport() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2)), listOf(de(3)))
    runImport()
    assertTrue(listings.delist("node/1"))
    assertFalse(listings.delist("node/1"), "already delisted")
    assertFalse(listings.delist("node/999"), "unknown refs are not recorded")
    assertEquals(listOf(false, true), active("node/1", "node/2"))
    runImport()
    assertEquals(listOf(false, true), active("node/1", "node/2"), "the delist mark is never touched")
    assertEquals(listOf("Place 2"), listings.list("yes", 0).map { it.name })
    assertEquals(1L, listings.count("yes"))
  }

  @Test
  fun anUnseenPlaceIsHiddenAfterAFullRunAndReturnsWhenSeenAgain() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2), ch(3)), listOf(de(4)))
    runImport()
    serve(listOf(ch(1), ch(2)), listOf(de(4)))
    val pruned = runImport()
    assertEquals(1L, pruned.stale)
    assertEquals(listOf(true, true, false, true), active("node/1", "node/2", "node/3", "way/4"))
    serve(listOf(ch(1), ch(2), ch(3)), listOf(de(4)))
    val back = runImport()
    assertEquals(listOf(4L, 0L), listOf(back.updated, back.stale))
    assertTrue(listings.isImportedListedRef("node/3"))
  }

  @Test
  fun thePruneGuardRefusesAShrinkOfMoreThanHalfAndHidesNothing() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2), ch(3), ch(4)), listOf(de(5), de(6)))
    runImport()
    serve(listOf(ch(1)), listOf(de(5), de(6)))
    val refused = runImport()
    assertEquals("failed", refused.status)
    assertEquals("prune_guard", refused.failure_kind)
    assertEquals(listOf(true, true, true, true, true, true), active("node/1", "node/2", "node/3", "node/4", "way/5", "way/6"))
    serve(emptyList(), listOf(de(5), de(6)))
    assertEquals("prune_guard", runImport().failure_kind, "an empty country never prunes")
    assertEquals(4L, listings.countActive("CH"))
    serve(listOf(ch(1), ch(2)), listOf(de(5), de(6)))
    val ok = runImport()
    assertEquals(listOf("done", 2L), listOf(ok.status, ok.stale), "exactly half is allowed")
  }

  @Test
  fun aFailedRunPrunesNothingAndStoresNothing() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2)), listOf(de(3)))
    runImport()
    serve(listOf(ch(1)), listOf(de(3)))
    t.placeSource.taggedBehaviour = { country ->
      if (country == Country.DE) throw DiscoveryException("Overpass timed out") else listOf(ch(9))
    }
    val failed = runImport()
    assertEquals(listOf("failed", "overpass"), listOf(failed.status, failed.failure_kind))
    assertEquals(listOf(true, true, true, false), active("node/1", "node/2", "way/3", "node/9"), "CH of the failed run was not even stored")
    assertEquals(0L, failed.stale)
    t.placeSource.taggedBehaviour = { throw IllegalStateException("boom") }
    assertEquals("internal", runImport().failure_kind)
    assertEquals(2L, listings.countActive("CH"))
  }

  @Test
  fun aSuccessfulImportCallsTheHookAndAFailedOneDoesNot() = runBlocking<Unit> {
    val done = AtomicInteger()
    val worker = DiscoveryWorker(repo, t.placeSource, t.scraper, t.config, listings) { done.incrementAndGet() }
    serve(listOf(ch(1)), emptyList())
    assertEquals("failed", runImport(worker).status, "an empty DE never counts as a success")
    assertEquals(0, done.get())
    serve(listOf(ch(1)), listOf(de(2)))
    assertEquals("done", runImport(worker).status)
    assertEquals(1, done.get())
  }

  @Test
  fun anImportRunsBeforeASearchAndOneJobPerCall() = runBlocking<Unit> {
    serve(listOf(ch(1)), listOf(de(2)))
    val search = repo.insertJob(Country.CH, "Bern", null)
    val import = assertNotNull(repo.enqueueImport())
    val worker = t.discoveryWorker()
    assertTrue(worker.processNext())
    assertEquals("done", assertNotNull(repo.findImport(import)).status)
    assertEquals("queued", assertNotNull(repo.findJob(search)).status)
    assertTrue(worker.processNext())
    assertEquals("done", assertNotNull(repo.findJob(search)).status)
    assertFalse(worker.processNext())
  }

  @Test
  fun aRunningImportIsFailedAtTheNextStart() = runBlocking<Unit> {
    val id = assertNotNull(repo.enqueueImport())
    assertTrue(repo.claimImport(id))
    assertEquals(1L, repo.failRunningJobs())
    val job = assertNotNull(repo.findImport(id))
    assertEquals(listOf("failed", "interrupted"), listOf(job.status, job.failure_kind))
    assertEquals(job.id, repo.lastImport()?.id)
  }

  @Test
  fun anOwnerDelistAlsoHidesTheImportedPlaceAndTheRefCountsConfirmedRequests() = runBlocking<Unit> {
    serve(listOf(ch(1), ch(2)), listOf(de(3)))
    runImport()
    assertEquals(0L, (listings.countRequestsByLinkedRef()["node/1"] ?: 0L))
    t.seed.enqueue("owner@place1.ch", "de", business = Business("node/1", "Place 1", "Bern", null))
    assertEquals(1L, (listings.countRequestsByLinkedRef()["node/1"] ?: 0L))
    assertEquals(1L, t.repo.countRequestsByRef("node/1"))
    assertEquals(0L, (listings.countRequestsByLinkedRef()["node/2"] ?: 0L))
    assertTrue(listings.isImportedListedRef("node/1"))
    assertTrue(t.repo.delist(assertNotNull(t.repo.findByAddress("owner@place1.ch")).id))
    assertFalse(listings.isImportedListedRef("node/1"))
    assertTrue(listings.isImportedListedRef("node/2"))
    assertFalse(t.repo.delist(assertNotNull(t.repo.findByAddress("owner@place1.ch")).id))
  }
}
