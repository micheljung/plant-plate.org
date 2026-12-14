package com.plantplate.plugins

import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.pickForLanguage
import com.plantplate.support.request
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The daily caps of the intake: `DAILY_QUEUE_CAP` at the confirm (requests confirmed per UTC day) and
 * `VISITOR_MAIL_DAILY_CAP` at `POST /request` (visitor requests created per UTC day). The send caps
 * are covered in `OutreachWorkerTest` and `VisitorMailWorkerTest`.
 */
class DailyCapTest {
  private val t = TestModule(
    "DAILY_QUEUE_CAP" to "2",
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  @AfterTest
  fun tearDown() = t.close()

  /** A pick of a place tagged with [address] and a request for it; returns the confirm token. */
  private suspend fun ApplicationTestBuilder.requested(address: String): String {
    t.seedPick(address = address)
    assertTrue(CHECK_INBOX_TEXT in request(pickForLanguage()).bodyAsText())
    return assertNotNull(t.lastConfirmToken())
  }

  @Test
  fun queueCapAtConfirm() = testApplication {
    install(t)
    // All requests happen before the cap is reached; the confirms then meet it.
    val a = requested("a@restaurant.ch")
    val b = requested("b@restaurant.ch")
    val c = requested("c@restaurant.ch")
    assertTrue(CONFIRMED_TEXT in confirmRequest(a).bodyAsText())
    assertTrue(CONFIRMED_TEXT in confirmRequest(b).bodyAsText())

    val refused = confirmRequest(c)
    assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    val body = refused.bodyAsText()
    assertTrue("try again tomorrow" in body)
    assertTrue("c@restaurant.ch" !in body && "estaurant" !in body)
    assertNull(t.repo.findByAddress("c@restaurant.ch"))
    assertEquals(2, t.rowCount())

    // A new UTC day has a fresh cap, and the refused link is still valid within its TTL.
    t.clock.now = Instant.parse("2026-12-09T00:00:01Z")
    assertTrue(CONFIRMED_TEXT in confirmRequest(c).bodyAsText())
    assertEquals(3, t.rowCount())
  }

  @Test
  fun aFullQueueStillShowsThePick() = testApplication {
    install(t)
    confirmRequest(requested("a@restaurant.ch"))
    confirmRequest(requested("b@restaurant.ch"))
    t.seedPick(address = "c@restaurant.ch")
    val pick = lookup(osm = "N1")
    assertEquals(HttpStatusCode.OK, pick.status, "the cap is met at the confirm, not at the pick")
    assertTrue("No requests yet" in pick.bodyAsText())
  }

  @Test
  fun theVisitorMailCapAnswers503WithoutStoring() = testApplication {
    val capped = TestModule("VISITOR_MAIL_DAILY_CAP" to "1", "RATE_LIMIT_PER_HOUR" to "100")
    try {
      install(capped)
      capped.seedPick(address = "a@restaurant.ch")
      assertEquals(HttpStatusCode.OK, request(pickForLanguage()).status)
      val refused = request(pickForLanguage())
      assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
      assertTrue("try again tomorrow" in refused.bodyAsText())
      assertEquals(1L, capped.requestCount())
    } finally {
      capped.close()
    }
  }
}
