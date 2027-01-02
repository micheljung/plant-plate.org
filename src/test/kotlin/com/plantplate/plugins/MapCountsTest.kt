package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.outreach.Business
import com.plantplate.support.TestModule
import com.plantplate.support.anotherRequest
import com.plantplate.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET /map/counts.json`: shape, filter, hourly snapshot, headers, only with `TILES_BASE_URL`. */
class MapCountsTest {
  private val t = TestModule("TILES_BASE_URL" to "https://tiles.example.org/plant-plate")

  @AfterTest
  fun tearDown() = t.close()

  private fun business(ref: String, name: String) = Business(ref, name, "Bern", "https://example.org/")

  private suspend fun HttpResponse.counts(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

  private fun JsonObject.entry(ref: String): Pair<Long, Boolean> =
    getValue(ref).jsonObject.let { it.getValue("n").jsonPrimitive.long to it.getValue("listed").jsonPrimitive.boolean }

  @Test
  fun listsNamedNotDelistedBusinessesWithRequestsOrCatalogueEntry() = testApplication {
    install(t)
    t.seed.sent("a@one.ch", business = business("node/1", "One")) // one request
    t.seed.sent("b@two.ch", business = business("way/22", "Two"))
    assertTrue(anotherRequest(t.db, t.clock, "b@two.ch") != null) // two requests
    t.seed.sent("c@listed.ch", business = business("relation/333", "Listed"))
    val listed = t.seed.recipient("c@listed.ch")
    assertTrue(t.submissions.submit(listed.upload_token, null, "note", photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(10).single()))
    t.seed.sent("d@gone.ch", business = business("node/4", "Gone"))
    assertTrue(t.repo.delist(t.seed.recipient("d@gone.ch").id))
    t.seed.sent("e@admin.ch") // admin-queued, nameless
    t.seed.sent("f@odd.ch", business = business("not-a-ref", "Odd")) // malformed ref: never published

    val response = client.get("/map/counts.json")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.counts()
    assertEquals(setOf("node/1", "way/22", "relation/333"), body.keys)
    assertEquals(1L to false, body.entry("node/1"))
    assertEquals(2L to false, body.entry("way/22"))
    assertEquals(1L to true, body.entry("relation/333"))
    for (value in body.values) assertEquals(setOf("n", "listed"), value.jsonObject.keys)
  }

  @Test
  fun importedPlacesArePublishedAsListedUnlessDelistedOrStale() = testApplication {
    install(t)
    t.osmListings.upsert("node/10", "CH", "Imported", "Bern", null, "yes", 1)
    t.osmListings.upsert("node/11", "CH", "Gone", "Bern", null, "only", 1)
    t.osmListings.upsert("node/12", "CH", "Stale", "Bern", null, "yes", 1)
    t.osmListings.upsert("node/13", "CH", "Owner Too", "Bern", null, "yes", 1)
    assertTrue(t.osmListings.delist("node/11"))
    assertEquals(4L, t.osmListings.markStale("CH", 2)) // run 2 saw none of the four
    t.osmListings.upsert("node/10", "CH", "Imported", "Bern", null, "yes", 2) // seen again: returns
    t.osmListings.upsert("node/13", "CH", "Owner Too", "Bern", null, "yes", 2)
    t.seed.sent("a@one.ch", business = business("node/13", "Owner Too")) // one request on an imported ref
    t.seed.sent("b@two.ch", business = business("node/10", "Imported")) // a visitor request on node/10

    val body = client.get("/map/counts.json").counts()
    assertEquals(setOf("node/10", "node/13"), body.keys, "delisted and stale refs are not published")
    assertEquals(1L to true, body.entry("node/10"))
    assertEquals(1L to true, body.entry("node/13"))
  }

  @Test
  fun importedPlaceWithoutRequestsHasCountZero() = testApplication {
    install(t)
    t.osmListings.upsert("way/20", "DE", "Quiet", null, null, "only", 1)
    assertEquals(0L to true, client.get("/map/counts.json").counts().entry("way/20"))
  }

  @Test
  fun invalidateRebuildsTheSnapshotAtOnce() = kotlinx.coroutines.runBlocking {
    var calls = 0
    val snapshot = MapCountsSnapshot(t.clock) { "{\"v\":${++calls}}" }
    assertEquals("{\"v\":1}", snapshot.get())
    assertEquals("{\"v\":1}", snapshot.get())
    snapshot.invalidate()
    assertEquals("{\"v\":2}", snapshot.get())
    assertEquals("{\"v\":2}", snapshot.get())
  }

  @Test
  fun snapshotIsReusedWithinAnHourAndRecomputedAfter() = testApplication {
    install(t)
    t.seed.sent("a@one.ch", business = business("node/1", "One"))
    assertEquals(setOf("node/1"), client.get("/map/counts.json").counts().keys)
    t.seed.sent("b@two.ch", business = business("node/2", "Two"))
    t.clock.advance(Duration.ofMinutes(59))
    assertEquals(setOf("node/1"), client.get("/map/counts.json").counts().keys)
    t.clock.advance(Duration.ofMinutes(2))
    assertEquals(setOf("node/1", "node/2"), client.get("/map/counts.json").counts().keys)
  }

  @Test
  fun snapshotIsRebuiltWhenTheClockStepsBackwards() = testApplication {
    install(t)
    t.seed.sent("a@one.ch", business = business("node/1", "One"))
    assertEquals(setOf("node/1"), client.get("/map/counts.json").counts().keys)
    t.seed.sent("b@two.ch", business = business("node/2", "Two"))
    t.clock.advance(Duration.ofMinutes(-5))
    assertEquals(setOf("node/1", "node/2"), client.get("/map/counts.json").counts().keys)
  }

  @Test
  fun headersAndNoCookie() = testApplication {
    install(t)
    val response = client.get("/map/counts.json")
    assertEquals("{}", response.bodyAsText())
    assertEquals("public, max-age=3600", response.headers[HttpHeaders.CacheControl])
    assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
    assertNull(response.headers[HttpHeaders.SetCookie])
  }

  @Test
  fun absentWithoutTilesBaseUrl() = testApplication {
    TestModule().use { plain ->
      install(plain)
      assertEquals(HttpStatusCode.NotFound, client.get("/map/counts.json").status)
    }
  }

  /** AC9 and AC9b: a chain publishes every confirmed-request ref with the summed count; a ref shared by two recipients sums. */
  @Test
  fun aChainPublishesEveryRequestedRefAndASharedRefSums() = testApplication {
    install(t)
    t.seed.sent("a@kette.ch", business = business("node/1", "Kette"))
    t.seed.enqueue("a@kette.ch", business = business("node/2", "Kette"))
    t.seed.sent("b@one.ch", business = business("node/7", "Shared A"))
    t.seed.enqueue("b@one.ch", business = business("node/7", "Shared A"))
    t.seed.sent("c@two.ch", business = business("node/7", "Shared B"))
    t.osmListings.upsert("node/7", "CH", "Shared", "Bern", null, "yes", 1)
    val body = client.get("/map/counts.json").counts()
    assertEquals(setOf("node/1", "node/2", "node/7"), body.keys, "an unrequested node/3 is absent")
    assertEquals(2L to false, body.entry("node/1"))
    assertEquals(2L to false, body.entry("node/2"))
    assertEquals(3L to true, body.entry("node/7"))
    assertEquals(3L, t.repo.countRequestsByRef("node/7"))
    assertEquals(3L, t.osmListings.countRequestsByLinkedRef()["node/7"])
    assertEquals(3L, t.osmListings.listAdmin(null).single { it.osmRef == "node/7" }.requests)
  }
}
