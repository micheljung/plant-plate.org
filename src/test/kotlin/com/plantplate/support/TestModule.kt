package com.plantplate.support

import com.plantplate.config.AppConfig
import com.plantplate.db.Database
import com.plantplate.discovery.DiscoveryRepository
import com.plantplate.discovery.DiscoveryWorker
import com.plantplate.module
import com.plantplate.db.Recipient
import com.plantplate.outreach.Business
import com.plantplate.outreach.OutreachWorker
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.SubmissionRepository
import com.plantplate.outreach.SubmitResult
import io.ktor.client.request.forms.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.nio.file.Files
import java.time.Instant

/**
 * A temp SQLite file, a [FakeMailer], [FakePlaceSource], [FakeScraper], [FakeSuggestionSource], [FakeOidcClient] and a fixed clock for
 * `module(...)` with `startWorker = false` and no outbound HTTP client. Tests drive the workers
 * themselves through [worker] and [discoveryWorker]. The module closes [db] when the application
 * stops, so DB assertions belong inside the `testApplication` block.
 */
class TestModule(vararg overrides: Pair<String, String>) : AutoCloseable {
  val dir = Files.createTempDirectory("plant-plate-web").toFile()
  val path: String = dir.resolve("test.db").path
  val config: AppConfig = testConfig(*overrides)
  val clock = MutableClock(Instant.parse("2026-12-08T10:00:00Z"))
  val mailer = FakeMailer()
  val db: Database = Database.open(path)
  val repo = RecipientRepository(db, clock, config.dailyQueueCap)
  val submissions = SubmissionRepository(db, clock)
  val placeSource = FakePlaceSource()
  val scraper = FakeScraper()
  val suggestions = FakeSuggestionSource()

  /** The name lookup's scraper: the same fake, so lookup tests script [scraper]. */
  val lookupScraper: FakeScraper get() = scraper
  val oidc = FakeOidcClient()
  val discoveryRepo = DiscoveryRepository(db, clock)

  fun worker(): OutreachWorker = OutreachWorker(repo, mailer, config, clock, SimpleMeterRegistry())

  fun discoveryWorker(): DiscoveryWorker = DiscoveryWorker(discoveryRepo, placeSource, scraper, config)

  /** Total number of recipient rows. */
  suspend fun rowCount(): Long = repo.countCreatedSince(0)

  /**
   * Queues [address] with a business (null [name]: a nameless row, like legacy and admin-queued ones)
   * and marks it sent at the current [clock] time; returns the row.
   */
  suspend fun sentBusiness(address: String, name: String?, city: String? = "Zürich", website: String? = "https://example.org/"): Recipient {
    val business = name?.let { Business("node/${address.hashCode()}", it, city, website) }
    check(repo.submit(address, "de", business = business) == SubmitResult.Queued)
    val row = checkNotNull(repo.findByAddress(address))
    check(repo.claim(row.id) && repo.markSent(row.id))
    return checkNotNull(repo.findByAddress(address))
  }

  override fun close() {
    db.close()
    dir.deleteRecursively()
  }
}

fun ApplicationTestBuilder.install(t: TestModule) {
  application {
    module(
      t.config, t.mailer, t.db, t.clock, startWorker = false, safeHttp = null, placeSource = t.placeSource, scraper = t.scraper,
      lookupScraper = t.lookupScraper,
      oidcClient = t.oidc,
      suggestionSource = t.suggestions,
    )
  }
}

/**
 * Posts the landing form to `/lookup` (or [path], e.g. `/lookup?lang=de`); null leaves a field out.
 * [osm] is a picked suggestion's ref (`N123`), sent as the `osm` field.
 */
suspend fun ApplicationTestBuilder.lookup(
  name: String? = "Hiltl",
  city: String? = "Zürich",
  country: String? = "CH",
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/lookup",
  osm: String? = null,
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    name?.let { append("name", it) }
    city?.let { append("city", it) }
    country?.let { append("country", it) }
    website?.let { append("website", it) }
    osm?.let { append("osm", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** Posts a typed name fragment to `/suggest` (or [path]); null leaves `q` out. */
suspend fun ApplicationTestBuilder.suggest(
  q: String? = "Hil",
  headers: Map<String, String> = emptyMap(),
  path: String = "/suggest",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters { q?.let { append("q", it) } },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** Posts a match's confirm form to `/confirm` (or [path]); null leaves a field out. */
suspend fun ApplicationTestBuilder.confirm(
  lookupId: String?,
  match: String? = "0",
  language: String? = "de",
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/confirm",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    lookupId?.let { append("lookup", it) }
    match?.let { append("match", it) }
    language?.let { append("language", it) }
    website?.let { append("website", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** The lookup id in a matches page's confirm forms, or null when the page has none. */
fun lookupIdIn(body: String): String? =
  Regex("""<input[^>]*name="lookup"[^>]*value="([^"]*)"""").find(body)?.groupValues?.get(1)

/** Result-page texts in the default UI language (English: the test client sends no `Accept-Language`). */
const val QUEUED_TEXT = "Your invitation is queued. The e-mail will be sent exactly once."
const val ALREADY_CONTACTED_TEXT = "An invitation to this address is already queued or sent."
