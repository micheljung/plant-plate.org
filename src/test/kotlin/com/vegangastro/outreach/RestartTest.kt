package com.vegangastro.outreach

import com.vegangastro.db.Database
import com.vegangastro.module
import com.vegangastro.support.FakeMailer
import com.vegangastro.support.MutableClock
import com.vegangastro.support.testConfig
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC 14: the database persists across restarts and the worker resumes queued rows. */
class RestartTest {
  private val dir = Files.createTempDirectory("vegan-gastro-restart").toFile()
  private val path = dir.resolve("test.db").path
  private val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))

  @AfterTest
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun <T> withRepo(block: suspend (RecipientRepository) -> T): T = runBlocking {
    val db = Database.open(path)
    try {
      block(RecipientRepository(db, clock, 100))
    } finally {
      db.close()
    }
  }

  @Test
  fun queuedRowSurvivesCloseAndReopenAndANewWorkerSendsIt() {
    withRepo { assertEquals(SubmitResult.Queued, it.submit("info@a.ch", "en")) }

    val mailer = FakeMailer()
    withRepo { repo ->
      assertEquals("queued", assertNotNull(repo.findByAddress("info@a.ch")).status)
      OutreachWorker(repo, mailer, testConfig(), clock, SimpleMeterRegistry()).processDue()
    }
    assertEquals(listOf("info@a.ch"), mailer.sent.map { it.to })
    withRepo { assertEquals("sent", assertNotNull(it.findByAddress("info@a.ch")).status) }
  }

  @Test
  fun sendingRowBecomesInterruptedAtModuleStartEvenWithoutWorker() {
    withRepo { repo ->
      repo.submit("info@a.ch", "de")
      assertTrue(repo.claim(assertNotNull(repo.findByAddress("info@a.ch")).id))
    }
    val mailer = FakeMailer()
    testApplication {
      application { module(testConfig(), mailer, Database.open(path), clock, startWorker = false, safeHttp = null) }
      startApplication()
    }
    withRepo { repo ->
      val row = assertNotNull(repo.findByAddress("info@a.ch"))
      assertEquals("failed", row.status)
      assertEquals("interrupted", row.failure_kind)
    }
    assertTrue(mailer.attempts.isEmpty())
  }

  @Test
  fun schemaCreationReRunsOnAnExistingFileWithoutLosingRows() {
    withRepo { it.submit("info@a.ch", "de") }
    // Force Database.open to run Schema.create again on the populated file.
    DriverManager.getConnection("jdbc:sqlite:$path").use { it.createStatement().execute("PRAGMA user_version = 0") }
    withRepo { repo ->
      assertEquals("queued", assertNotNull(repo.findByAddress("info@a.ch")).status)
      assertEquals(SubmitResult.Queued, repo.submit("info@b.ch", "de"))
    }
    DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
      c.createStatement().executeQuery("PRAGMA user_version").use { assertEquals(2, it.getInt(1)) }
    }
  }
}
