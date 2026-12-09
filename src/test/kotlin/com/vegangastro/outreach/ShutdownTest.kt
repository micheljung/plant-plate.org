package com.vegangastro.outreach

import com.vegangastro.db.Database
import com.vegangastro.module
import com.vegangastro.support.FakeMailer
import com.vegangastro.support.MutableClock
import com.vegangastro.support.testConfig
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertTrue

/** X3: the shutdown sequence in `Application.module` (worker join before `database.close()`). */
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
        module(testConfig(), mailer, Database.open(path), clock, startWorker = true)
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
      application { module(testConfig("SHUTDOWN_WAIT_SECONDS" to "1"), mailer, Database.open(path), clock) }
      startApplication()
      assertTrue(entered.await(10, TimeUnit.SECONDS))
    }
    // Shutdown gave up on the join and closed the database while the send was still in flight.
    assertEquals("sending" to null, statusOf("info@a.ch"))
    // The abandoned send now finishes; its markSent hits the closed database.
    release.complete(Unit)

    val nextMailer = FakeMailer()
    testApplication {
      application { module(testConfig(), nextMailer, Database.open(path), clock, startWorker = false) }
      startApplication()
    }
    assertEquals("failed" to "interrupted", statusOf("info@a.ch"))
    assertEquals(0, nextMailer.attempts.size, "never resent")
  }
}
