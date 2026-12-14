package com.plantplate.support

import com.plantplate.config.AppConfig
import com.plantplate.db.Database
import com.plantplate.discovery.DiscoveryRepository
import com.plantplate.discovery.DiscoveryWorker
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.module
import com.plantplate.db.Recipient
import com.plantplate.outreach.Business
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.OutreachWorker
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.SubmissionRepository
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
  val outbox = OutboxRepository(db, clock, config.restaurantMinInterval, config.restaurantDailyCap)
  val requests = RequestRepository(db, clock, config)
  val seed = Seed(repo, outbox)
  val submissions = SubmissionRepository(db, clock)
  val placeSource = FakePlaceSource()
  val scraper = FakeScraper()
  val suggestions = FakeSuggestionSource()

  /** The name lookup's scraper: the same fake, so lookup tests script [scraper]. */
  val lookupScraper: FakeScraper get() = scraper
  val oidc = FakeOidcClient()
  val discoveryRepo = DiscoveryRepository(db, clock)

  fun worker(): OutreachWorker = OutreachWorker(outbox, mailer, config, clock, SimpleMeterRegistry())

  fun discoveryWorker(): DiscoveryWorker = DiscoveryWorker(discoveryRepo, placeSource, scraper, config)

  /**
   * Seeds [placeSource] so a pick of [ref] finds [name] with the e-mail tag [address] and no website.
   * [country] `DE` (`addr:country`) is a language signal, so the pick queues at once (with our own
   * Origin); the default (none) leaves the mail language open, so the pick asks for it.
   */
  fun seedPick(
    ref: String = "N1",
    address: String = "info@hiltl.ch",
    name: String = "Hiltl",
    city: String? = "Zürich",
    country: String? = null,
  ): OsmRef {
    val osmRef = checkNotNull(OsmRef.parse(ref))
    placeSource.byId[osmRef] = OsmPlace("${osmRef.type.overpass}/${osmRef.id}", name, null, address, street = "Sihlstrasse 28", place = city, country = country)
    return osmRef
  }

  /** Total number of recipient rows. */
  suspend fun rowCount(): Long = repo.countCreatedSince(0)

  /**
   * Queues [address] with a business (null [name]: a nameless row, like legacy and admin-queued ones)
   * and marks it sent at the current [clock] time; returns the row.
   */
  suspend fun sentBusiness(address: String, name: String?, city: String? = "Zürich", website: String? = "https://example.org/"): Recipient =
    seed.sent(address, business = name?.let { Business("node/${address.hashCode()}", it, city, website) })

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
 * [osm] is a picked suggestion's ref (`N123`), sent as the `osm` field; null or empty is a submit
 * without a pick.
 */
suspend fun ApplicationTestBuilder.lookup(
  osm: String?,
  name: String? = "Hiltl",
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/lookup",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    name?.let { append("name", it) }
    website?.let { append("website", it) }
    osm?.let { append("osm", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/**
 * Picks [osm] (seeded without a language signal, see [TestModule.seedPick]), which asks for the mail
 * language, and returns the pending lookup id its buttons post to `/confirm`.
 */
suspend fun ApplicationTestBuilder.pickForLanguage(
  osm: String = "N1",
  headers: Map<String, String> = emptyMap(),
  path: String = "/lookup",
): String {
  val body = lookup(osm = osm, headers = headers, path = path).bodyAsText()
  return checkNotNull(lookupIdIn(body)) { "no language question: $body" }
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

/** Posts the language question's form to `/confirm` (or [path]); null leaves a field out. */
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

/** The lookup id in the language question's form, or null when the page has none. */
fun lookupIdIn(body: String): String? =
  Regex("""<input[^>]*name="lookup"[^>]*value="([^"]*)"""").find(body)?.groupValues?.get(1)

/** Result-page texts in the default UI language (English: the test client sends no `Accept-Language`). */
const val QUEUED_TEXT = "Your invitation is queued. The e-mail will be sent exactly once."
const val ALREADY_CONTACTED_TEXT = "An invitation to this address is already queued or sent."
