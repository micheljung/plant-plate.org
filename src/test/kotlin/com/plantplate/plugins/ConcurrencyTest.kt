package com.plantplate.plugins

import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.request
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Concurrent confirms through the web layer: fifty visitors of one restaurant (address variants) give
 * one recipient, fifty requests and fifty restaurant mails, of which the worker sends one (throttle);
 * one visitor confirming three of their requests at once counts once.
 */
class ConcurrencyTest {
  // Every client comes from its own /24 (10.$i.0.1), so neither the per-IP nor the per-network limits trip.
  private val t = TestModule("TRUST_FORWARDED_HEADERS" to "true")

  @AfterTest
  fun tearDown() = t.close()

  /** Picks `N$i` (seeded by the caller) as client `10.$i.0.1`, requests it for [email]; returns the confirm token. */
  private suspend fun ApplicationTestBuilder.requested(i: Int, email: String): String {
    val headers = mapOf("X-Forwarded-For" to "10.$i.0.1")
    val id = assertNotNull(lookupIdIn(lookup(osm = "N$i", headers = headers).bodyAsText()))
    assertEquals(HttpStatusCode.OK, request(id, email = email, headers = headers).status)
    return assertNotNull(t.lastConfirmToken())
  }

  @Test
  fun fiftyConcurrentConfirmsOfOneRestaurant() = testApplication {
    install(t)
    startApplication()
    val bases = listOf("info@restaurant.ch", "Info@Restaurant.CH", " INFO@restaurant.ch", "info@RESTAURANT.ch ", "\tinfo@restaurant.ch")
    // One picked object per client, each tagged with a variant of the same address.
    for (i in 1..50) t.seedPick(ref = "N$i", address = bases[i % bases.size])
    val tokens = (1..50).map { i -> requested(i, "visitor$i@mailbox.ch") }
    val responses = coroutineScope {
      tokens.mapIndexed { i, token ->
        async {
          val response = confirmRequest(token, headers = mapOf("X-Forwarded-For" to "10.${i + 1}.0.1"))
          response.status to response.bodyAsText()
        }
      }.awaitAll()
    }

    assertTrue(responses.all { it.first == HttpStatusCode.OK && CONFIRMED_TEXT in it.second }, responses.map { it.first }.toString())
    assertEquals(1, t.rowCount())
    val recipient = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    assertEquals(50L, t.requests.countRequests(recipient.id))
    assertEquals(50, t.outbox.restaurantMails(recipient.id).size)

    t.worker().processDue()
    assertEquals(listOf("info@restaurant.ch"), t.mailer.sent.map { it.to }.filter { "restaurant" in it }, "one per minute")
    assertEquals(1, t.repo.countSent())
  }

  @Test
  fun oneVisitorConfirmingThreeRequestsAtOnceCountsOnce() = testApplication {
    install(t)
    startApplication()
    for (i in 1..3) t.seedPick(ref = "N$i", address = "info@restaurant.ch")
    val tokens = (1..3).map { i -> requested(i, "same+$i@mailbox.ch") }
    val responses = coroutineScope {
      tokens.map { token -> async { confirmRequest(token) } }.awaitAll()
    }
    assertTrue(responses.all { it.status == HttpStatusCode.OK }, responses.map { it.status }.toString())
    val recipient = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    assertEquals(1L, t.requests.countRequests(recipient.id))
    assertEquals(1, t.outbox.restaurantMails(recipient.id).size)
  }
}
