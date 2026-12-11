package com.vegangastro.outreach

import com.vegangastro.db.Database
import com.vegangastro.discovery.Country
import com.vegangastro.discovery.DiscoveryRepository
import com.vegangastro.discovery.OsmPlace
import com.vegangastro.discovery.SafeHttp
import com.vegangastro.module
import com.vegangastro.support.FakeMailer
import com.vegangastro.support.FakePlaceSource
import com.vegangastro.support.FakeScraper
import com.vegangastro.support.MutableClock
import com.vegangastro.support.testConfig
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * X3: the shutdown sequence in `Application.module`: discovery cancelled first, live HTTP calls
 * cancelled, both workers joined under one `SHUTDOWN_WAIT_SECONDS` wait, then `database.close()`.
 */
class ShutdownTest {
  private val dir = Files.createTempDirectory("vegan-gastro-shutdown").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun seed(address: String) = runBlocking {
    val db = Database.open(path)
    try {
      assertEquals(SubmitResult.Queued, RecipientRepository(db, clock, 100).submit(address, "de"))
    } finally {
      db.close()
    }
  }

  private fun statusOf(address: String): Pair<String, String?> = runBlocking {
    val db = Database.open(path)
    try {
      val row = assertNotNull(RecipientRepository(db, clock, 100).findByAddress(address))
      row.status to row.failure_kind
    } finally {
      db.close()
    }
  }

  @Test
  fun shutdownWaitsForAnInFlightSendAndItsMarkSent() {
    seed("info@a.ch")
    val mailer = FakeMailer()
    val entered = CountDownLatch(1)
    val stopping = CountDownLatch(1)
    val release = CompletableDeferred<Unit>()
    mailer.then {
      entered.countDown()
      release.await()
    }
    // Releases the send only once shutdown has begun.
    val releaser = thread {
      stopping.await()
      release.complete(Unit)
    }
    testApplication {
      application {
        monitor.subscribe(ApplicationStopping) { stopping.countDown() } // runs before module's handler
        module(testConfig(), mailer, Database.open(path), clock, startWorker = true, safeHttp = null)
      }
      startApplication()
      assertTrue(entered.await(10, TimeUnit.SECONDS))
    }
    releaser.join()
    assertEquals("sent" to null, statusOf("info@a.ch"))
    assertEquals(1, mailer.sent.size)
  }

  @Test
  fun aSendOutlivingTheWaitLeavesTheRowSendingAndTheNextStartMarksItInterrupted() {
    seed("info@a.ch")
    val mailer = FakeMailer()
    val entered = CountDownLatch(1)
    val release = CompletableDeferred<Unit>()
    mailer.then {
      entered.countDown()
      release.await()
    }
    testApplication {
      application { module(testConfig("SHUTDOWN_WAIT_SECONDS" to "1"), mailer, Database.open(path), clock, safeHttp = null) }
      startApplication()
      assertTrue(entered.await(10, TimeUnit.SECONDS))
    }
    // Shutdown gave up on the join and closed the database while the send was still in flight.
    assertEquals("sending" to null, statusOf("info@a.ch"))
    // The abandoned send now finishes; its markSent hits the closed database.
    release.complete(Unit)

    val nextMailer = FakeMailer()
    testApplication {
      application { module(testConfig(), nextMailer, Database.open(path), clock, startWorker = false, safeHttp = null) }
      startApplication()
    }
    assertEquals("failed" to "interrupted", statusOf("info@a.ch"))
    assertEquals(0, nextMailer.attempts.size, "never resent")
  }

  /** Discovery starts only with all four OIDC variables set (and startWorker = true). */
  private val oidc = arrayOf(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  /** A SafeHttp that refuses everything; the shutdown still calls its cancelAll(). */
  private fun refusingHttp() = SafeHttp("test-agent", { false }, emptySet(), { emptyList() })

  private fun seedJob(): Long = runBlocking {
    val db = Database.open(path)
    try {
      DiscoveryRepository(db, clock).insertJob(Country.CH, "Bern", null)
    } finally {
      db.close()
    }
  }

  private fun jobOf(id: Long): Pair<String, String?> = runBlocking {
    val db = Database.open(path)
    try {
      val job = assertNotNull(DiscoveryRepository(db, clock).findJob(id))
      job.status to job.message
    } finally {
      db.close()
    }
  }

  /** A place source with one website and a scraper that suspends until cancelled. */
  private fun hangingDiscovery(entered: CountDownLatch): Pair<FakePlaceSource, FakeScraper> {
    val places = FakePlaceSource().apply { this.places = listOf(OsmPlace("node/1", "Rössli", "https://roessli.ch", null)) }
    val scraper = FakeScraper().apply {
      behaviour = {
        entered.countDown()
        awaitCancellation()
      }
    }
    return places to scraper
  }

  @Test
  fun aHangingScrapeIsCancelledPromptlyAndTheJobIsFailedAtTheNextStart() {
    val id = seedJob()
    val entered = CountDownLatch(1)
    val (places, scraper) = hangingDiscovery(entered)
    var stoppingAt = 0L
    val http = refusingHttp()
    testApplication {
      application {
        monitor.subscribe(ApplicationStopping) { stoppingAt = System.nanoTime() }
        module(testConfig(*oidc), FakeMailer(), Database.open(path), clock, startWorker = true, safeHttp = http, placeSource = places, scraper = scraper)
      }
      startApplication()
      assertTrue(entered.await(10, TimeUnit.SECONDS))
    }
    assertTrue(System.nanoTime() - stoppingAt < 15_000_000_000, "far below the 40 s wait")
    assertTrue(http.client.dispatcher.executorService.isShutdown, "stop releases the OkHttp dispatcher")
    assertEquals("running" to null, jobOf(id), "a cancelled job is not finished as done")

    testApplication {
      application { module(testConfig(*oidc), FakeMailer(), Database.open(path), clock, startWorker = false, safeHttp = null, placeSource = FakePlaceSource(), scraper = FakeScraper()) }
      startApplication()
    }
    assertEquals("failed" to DiscoveryRepository.INTERRUPTED, jobOf(id))
    val db = Database.open(path)
    try {
      assertNull(db.candidateQueries.listByJob(id).executeAsList().single().scraped_at)
    } finally {
      db.close()
    }
  }

  @Test
  fun bothWorkersBusyShareOneWait() {
    seed("info@a.ch")
    val id = seedJob()
    val mailer = FakeMailer()
    val sending = CountDownLatch(1)
    val release = CompletableDeferred<Unit>()
    mailer.then {
      sending.countDown()
      release.await()
    }
    val scraping = CountDownLatch(1)
    val (places, scraper) = hangingDiscovery(scraping)
    var stoppingAt = 0L
    testApplication {
      application {
        monitor.subscribe(ApplicationStopping) { stoppingAt = System.nanoTime() }
        module(testConfig(*oidc, "SHUTDOWN_WAIT_SECONDS" to "6"), mailer, Database.open(path), clock, safeHttp = refusingHttp(), placeSource = places, scraper = scraper)
      }
      startApplication()
      assertTrue(sending.await(10, TimeUnit.SECONDS))
      assertTrue(scraping.await(10, TimeUnit.SECONDS))
    }
    val elapsed = (System.nanoTime() - stoppingAt) / 1_000_000
    assertTrue(elapsed in 6_000 until 12_000, "one shared 6 s wait, not two: $elapsed ms")
    assertEquals("sending" to null, statusOf("info@a.ch"))
    release.complete(Unit)

    testApplication {
      application { module(testConfig(*oidc), FakeMailer(), Database.open(path), clock, startWorker = false, safeHttp = null, placeSource = FakePlaceSource(), scraper = FakeScraper()) }
      startApplication()
    }
    assertEquals("failed" to "interrupted", statusOf("info@a.ch"))
    assertEquals("failed" to DiscoveryRepository.INTERRUPTED, jobOf(id))
  }
}
