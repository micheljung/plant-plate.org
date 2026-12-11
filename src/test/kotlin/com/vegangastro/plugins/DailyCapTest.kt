package com.vegangastro.plugins

import com.vegangastro.discovery.OsmPlace
import com.vegangastro.support.ALREADY_CONTACTED_TEXT
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.confirm
import com.vegangastro.support.install
import com.vegangastro.support.lookup
import com.vegangastro.support.lookupIdIn
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 5: the daily queue cap at confirm and the lookup's queue-cap precheck (the send cap is covered in `OutreachWorkerTest`). */
class DailyCapTest {
  private val t = TestModule(
    "DAILY_QUEUE_CAP" to "2",
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  @AfterTest
  fun tearDown() = t.close()

  private suspend fun ApplicationTestBuilder.found(address: String): String {
    t.placeSource.places = listOf(OsmPlace("node/1", "Hiltl", null, address, place = "Zürich"))
    val response = lookup()
    assertEquals(HttpStatusCode.OK, response.status)
    return assertNotNull(lookupIdIn(response.bodyAsText()))
  }

  @Test
  fun queueCapAtConfirm() = testApplication {
    install(t)
    // All lookups happen before the cap is reached; the confirms then meet it.
    val a = found("a@restaurant.ch")
    val b = found("b@restaurant.ch")
    val c = found("c@restaurant.ch")
    val duplicate = found(" A@Restaurant.ch ")
    assertTrue(QUEUED_TEXT in confirm(a).bodyAsText())
    assertTrue(QUEUED_TEXT in confirm(b).bodyAsText())

    val refused = confirm(c)
    assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    val body = refused.bodyAsText()
    assertTrue("try again tomorrow" in body)
    assertTrue("c@restaurant.ch" !in body)
    assertNull(t.repo.findByAddress("c@restaurant.ch"))
    assertEquals(2, t.rowCount())

    val again = confirm(duplicate)
    assertEquals(HttpStatusCode.OK, again.status)
    assertTrue(ALREADY_CONTACTED_TEXT in again.bodyAsText())

    // A new UTC day has a fresh cap.
    t.clock.advance(Duration.ofDays(1))
    assertTrue(QUEUED_TEXT in confirm(found("c@restaurant.ch")).bodyAsText())
    assertEquals(3, t.rowCount())
  }

  @Test
  fun aFullQueueAnswersTheLookupWithoutSearching() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in confirm(found("a@restaurant.ch")).bodyAsText())
    assertTrue(QUEUED_TEXT in confirm(found("b@restaurant.ch")).bodyAsText())
    val searches = t.placeSource.findByNameCalls.get()

    val refused = lookup()
    assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    assertTrue("try again tomorrow" in refused.bodyAsText())
    assertEquals(searches, t.placeSource.findByNameCalls.get(), "no Overpass request")

    t.clock.advance(Duration.ofDays(1))
    assertEquals(HttpStatusCode.OK, lookup().status)
  }
}
