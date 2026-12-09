package com.vegangastro.plugins

import com.vegangastro.support.ALREADY_CONTACTED_TEXT
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 5: the daily queue cap on submit (the send cap is covered in `OutreachWorkerTest`). */
class DailyCapTest {
  private val t = TestModule("DAILY_QUEUE_CAP" to "2", "RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun queueCap() = testApplication {
    install(t)
    assertTrue(QUEUED_TEXT in submit("a@restaurant.ch").bodyAsText())
    assertTrue(QUEUED_TEXT in submit("b@restaurant.ch").bodyAsText())

    val refused = submit("c@restaurant.ch")
    assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
    val body = refused.bodyAsText()
    assertTrue("try again tomorrow" in body)
    assertTrue("c@restaurant.ch" !in body)
    assertNull(t.repo.findByAddress("c@restaurant.ch"))
    assertEquals(2, t.rowCount())

    val duplicate = submit(" A@Restaurant.ch ")
    assertEquals(HttpStatusCode.OK, duplicate.status)
    assertTrue(ALREADY_CONTACTED_TEXT in duplicate.bodyAsText())

    // A new UTC day has a fresh cap.
    t.clock.advance(Duration.ofDays(1))
    assertTrue(QUEUED_TEXT in submit("c@restaurant.ch").bodyAsText())
    assertEquals(3, t.rowCount())
  }
}
