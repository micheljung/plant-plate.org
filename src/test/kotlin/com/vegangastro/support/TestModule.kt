package com.vegangastro.support

import com.vegangastro.config.AppConfig
import com.vegangastro.db.Database
import com.vegangastro.discovery.DiscoveryRepository
import com.vegangastro.discovery.DiscoveryWorker
import com.vegangastro.module
import com.vegangastro.outreach.OutreachWorker
import com.vegangastro.outreach.RecipientRepository
import io.ktor.client.request.forms.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.nio.file.Files
import java.time.Instant

/**
 * A temp SQLite file, a [FakeMailer], [FakePlaceSource], [FakeScraper], [FakeOidcClient] and a fixed clock for
 * `module(...)` with `startWorker = false` and no outbound HTTP client. Tests drive the workers
 * themselves through [worker] and [discoveryWorker]. The module closes [db] when the application
 * stops, so DB assertions belong inside the `testApplication` block.
 */
class TestModule(vararg overrides: Pair<String, String>) : AutoCloseable {
  val dir = Files.createTempDirectory("vegan-gastro-web").toFile()
  val path: String = dir.resolve("test.db").path
  val config: AppConfig = testConfig(*overrides)
  val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  val mailer = FakeMailer()
  val db: Database = Database.open(path)
  val repo = RecipientRepository(db, clock, config.dailyQueueCap)
  val placeSource = FakePlaceSource()
  val scraper = FakeScraper()
  val oidc = FakeOidcClient()
  val discoveryRepo = DiscoveryRepository(db, clock)

  fun worker(): OutreachWorker = OutreachWorker(repo, mailer, config, clock, SimpleMeterRegistry())

  fun discoveryWorker(): DiscoveryWorker = DiscoveryWorker(discoveryRepo, placeSource, scraper, config)

  /** Total number of recipient rows. */
  suspend fun rowCount(): Long = repo.countCreatedSince(0)

  override fun close() {
    db.close()
    dir.deleteRecursively()
  }
}

fun ApplicationTestBuilder.install(t: TestModule) {
  application {
    module(
      t.config, t.mailer, t.db, t.clock, startWorker = false, safeHttp = null, placeSource = t.placeSource, scraper = t.scraper,
      oidcClient = t.oidc,
    )
  }
}

suspend fun ApplicationTestBuilder.submit(
  emailAddress: String?,
  language: String? = "de",
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/submit",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    emailAddress?.let { append("emailAddress", it) }
    language?.let { append("language", it) }
    website?.let { append("website", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** Result-page texts in the default UI language (English: the test client sends no `Accept-Language`). */
const val QUEUED_TEXT = "The request is queued and will be sent once."
const val ALREADY_CONTACTED_TEXT = "This address has already been submitted."
