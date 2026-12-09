package com.vegangastro.plugins

import com.vegangastro.support.ALREADY_CONTACTED_TEXT
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** AC 12: concurrent submits of one address through the web layer yield one row and one mail. */
class ConcurrencyTest {
  // Rate limit left at its default (5): every request comes from its own forwarded client.
  private val t = TestModule("TRUST_FORWARDED_HEADERS" to "true")

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun fiftyConcurrentVariantsOfOneAddress() = testApplication {
    install(t)
    startApplication()
    val bases = listOf("info@restaurant.ch", "Info@Restaurant.CH", " INFO@restaurant.ch", "info@RESTAURANT.ch ", "\tinfo@restaurant.ch")
    val responses = coroutineScope {
      (1..50).map { i ->
        async {
          val response = submit(bases[i % bases.size], headers = mapOf("X-Forwarded-For" to "198.51.100.$i"))
          response.status to response.bodyAsText()
        }
      }.awaitAll()
    }

    assertTrue(responses.all { it.first == HttpStatusCode.OK }, responses.map { it.first }.toString())
    assertEquals(1, responses.count { QUEUED_TEXT in it.second })
    assertEquals(49, responses.count { ALREADY_CONTACTED_TEXT in it.second })
    assertEquals(1, t.rowCount())

    t.worker().processDue()
    assertEquals(listOf("info@restaurant.ch"), t.mailer.sent.map { it.to })
    assertEquals(1, t.repo.countSent())
  }
}
