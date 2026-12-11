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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC 12: concurrent lookup + confirm pairs for one address through the web layer yield one row and one mail. */
class ConcurrencyTest {
  // Every client comes from its own /24 (10.$i.0.1), so neither the per-IP nor the per-network limits trip.
  private val t = TestModule("TRUST_FORWARDED_HEADERS" to "true")

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun fiftyConcurrentVariantsOfOneAddress() = testApplication {
    install(t)
    startApplication()
    val bases = listOf("info@restaurant.ch", "Info@Restaurant.CH", " INFO@restaurant.ch", "info@RESTAURANT.ch ", "\tinfo@restaurant.ch")
    repeat(50) { i ->
      t.placeSource.then { listOf(OsmPlace("node/1", "Hiltl", null, bases[i % bases.size], place = "Zürich")) }
    }
    val responses = coroutineScope {
      (1..50).map { i ->
        async {
          val headers = mapOf("X-Forwarded-For" to "10.$i.0.1")
          val found = lookup(headers = headers)
          val id = lookupIdIn(found.bodyAsText())
          val response = confirm(id, headers = headers)
          found.status to (response.status to response.bodyAsText())
        }
      }.awaitAll()
    }

    assertTrue(responses.all { it.first == HttpStatusCode.OK && it.second.first == HttpStatusCode.OK }, responses.map { it.first to it.second.first }.toString())
    assertEquals(1, responses.count { QUEUED_TEXT in it.second.second })
    assertEquals(49, responses.count { ALREADY_CONTACTED_TEXT in it.second.second })
    assertEquals(1, t.rowCount())

    t.worker().processDue()
    assertEquals(listOf("info@restaurant.ch"), t.mailer.sent.map { it.to })
    assertEquals(1, t.repo.countSent())
    assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
  }
}
