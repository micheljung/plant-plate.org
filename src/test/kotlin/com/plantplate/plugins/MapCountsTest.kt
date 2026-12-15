package com.plantplate.plugins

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
    assertTrue(t.submissions.submit(listed.upload_token, null, "note"))
    assertTrue(t.submissions.approve(t.submissions.listPending(10).single().id))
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
}
