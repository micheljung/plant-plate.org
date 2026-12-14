package com.plantplate.outreach

import com.plantplate.support.testRequests
import com.plantplate.db.Database
import com.plantplate.mail.FailureKind
import com.plantplate.support.FakeMailer
import com.plantplate.support.MutableClock
import com.plantplate.support.Seed
import com.plantplate.support.anotherRequest
import com.plantplate.support.testConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** AC2/AC3 at the worker level: per-restaurant throttle and daily cap, fairness, global cap, transport pause. */
class ThrottleTest {
  private val dir = Files.createTempDirectory("plant-plate-throttle").toFile()
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  private val db = Database.open(dir.resolve("test.db").path)
  private val mailer = FakeMailer()

  @AfterTest
  fun tearDown() {
    db.close()
    dir.deleteRecursively()
  }

  /** A worker and a seed with [overrides] on top of the test config (sending on). */
  private fun setup(vararg overrides: Pair<String, String>): Pair<OutreachWorker, Seed> {
    val config = testConfig(*overrides)
    val outbox = OutboxRepository(db, clock, config.restaurantMinInterval, config.restaurantDailyCap)
    return OutreachWorker(outbox, mailer, config, clock, SimpleMeterRegistry()) to Seed(RecipientRepository(db, clock), outbox, testRequests(db, clock))
  }

  /** [address] with [requests] confirmed requests in all, each with its restaurant mail queued. */
  private suspend fun Seed.restaurant(address: String, requests: Int) {
    queued(address)
    repeat(requests - 1) { checkNotNull(anotherRequest(db, clock, address)) }
  }

  private fun sentTo(address: String): Int = mailer.sent.count { it.to == address }

  @Test
  fun twoRequestsForOneRestaurantAreMailedSixtySecondsApart() = runBlocking<Unit> {
    val (worker, seed) = setup()
    seed.restaurant("info@a.ch", 2)
    worker.processDue()
    assertEquals(1, sentTo("info@a.ch"))
    clock.advance(Duration.ofSeconds(59))
    worker.processDue()
    assertEquals(1, sentTo("info@a.ch"), "throttled at 59 s")
    clock.advance(Duration.ofSeconds(1))
    worker.processDue()
    assertEquals(2, sentTo("info@a.ch"))
  }

  @Test
  fun restaurantDailyCapDefersTheRestToTheNextUtcDay() = runBlocking<Unit> {
    val (worker, seed) = setup("RESTAURANT_DAILY_CAP" to "10", "DAILY_SEND_CAP" to "1000")
    seed.restaurant("info@a.ch", 12)
    repeat(12) {
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
    }
    assertEquals(10, sentTo("info@a.ch"), "10 on day 1")
    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    repeat(3) {
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
    }
    assertEquals(12, sentTo("info@a.ch"), "2 on day 2, none lost")
  }

  @Test
  fun restaurantDailyCapZeroIsNoCap() = runBlocking<Unit> {
    val (worker, seed) = setup("RESTAURANT_DAILY_CAP" to "0", "DAILY_SEND_CAP" to "1000")
    seed.restaurant("info@a.ch", 12)
    repeat(12) {
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
    }
    assertEquals(12, sentTo("info@a.ch"))
  }

  @Test
  fun aBusyRestaurantDoesNotDelayAnothersFirstMail() = runBlocking<Unit> {
    val (worker, seed) = setup()
    seed.restaurant("info@a.ch", 10)
    seed.queued("info@b.ch")
    worker.processDue()
    assertEquals(listOf("info@a.ch", "info@b.ch"), mailer.sent.map { it.to })
  }

  @Test
  fun dailySendCapOfOneSendsOneMailPerDay() = runBlocking<Unit> {
    val (worker, seed) = setup("DAILY_SEND_CAP" to "1")
    for (a in listOf("info@a.ch", "info@b.ch", "info@c.ch")) seed.queued(a)
    for ((day, expected) in listOf("2026-12-08" to 1, "2026-12-09" to 2, "2026-12-10" to 3)) {
      clock.now = Instant.parse("${day}T10:00:00Z")
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
      worker.processDue()
      assertEquals(expected, mailer.sent.size, day)
    }
  }

  @Test
  fun bothCapsTogetherNeitherDropsAMail() = runBlocking<Unit> {
    // Global cap 3 a day, at most 2 a day for one restaurant: A has 3 requests, B 2.
    val (worker, seed) = setup("DAILY_SEND_CAP" to "3", "RESTAURANT_DAILY_CAP" to "2")
    seed.restaurant("info@a.ch", 3)
    seed.restaurant("info@b.ch", 2)
    repeat(5) {
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
    }
    assertEquals(3, mailer.sent.size, "global cap on day 1")
    assertEquals(2, sentTo("info@a.ch"))
    clock.now = Instant.parse("2026-12-09T00:00:00Z")
    repeat(5) {
      worker.processDue()
      clock.advance(Duration.ofMinutes(1))
    }
    assertEquals(3, sentTo("info@a.ch"))
    assertEquals(2, sentTo("info@b.ch"))
  }

  @Test
  fun aTransportPauseUsesNeitherTheThrottleNorACapSlot() = runBlocking<Unit> {
    val (worker, seed) = setup("RESTAURANT_DAILY_CAP" to "1")
    seed.queued("info@a.ch")
    mailer.thenFail(FailureKind.TransportUnavailable)
    worker.processDue()
    assertEquals("queued", seed.mail("info@a.ch").status)
    // After the 60 s pause the mail goes out: the failed attempt left no throttle and used no cap slot.
    clock.advance(Duration.ofSeconds(60))
    worker.processDue()
    assertEquals(1, sentTo("info@a.ch"))
    assertEquals("sent", seed.mail("info@a.ch").status)
  }
}
