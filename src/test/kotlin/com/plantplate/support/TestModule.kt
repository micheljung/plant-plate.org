package com.plantplate.support

import app.cash.sqldelight.db.QueryResult
import com.plantplate.config.AppConfig
import com.plantplate.db.Database
import com.plantplate.discovery.DiscoveryRepository
import com.plantplate.discovery.DiscoveryWorker
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.module
import com.plantplate.db.Recipient
import com.plantplate.outreach.Business
import com.plantplate.outreach.OsmListingRepository
import com.plantplate.outreach.OutboxRepository
import com.plantplate.outreach.OutreachWorker
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.RequestRepository
import com.plantplate.outreach.visitorCrypto
import com.plantplate.outreach.SubmissionRepository
import io.ktor.client.request.forms.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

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
  val repo = RecipientRepository(db, clock)
  val outbox = OutboxRepository(db, clock, config.restaurantMinInterval, config.restaurantDailyCap)
  val requests = RequestRepository(db, clock, config)
  val seed = Seed(repo, outbox, requests)
  val submissions = SubmissionRepository(db, clock)
  val placeSource = FakePlaceSource()
  val scraper = FakeScraper()
  val suggestions = FakeSuggestionSource()

  /** The name lookup's scraper: the same fake, so lookup tests script [scraper]. */
  val lookupScraper: FakeScraper get() = scraper
  val oidc = FakeOidcClient()
  val discoveryRepo = DiscoveryRepository(db, clock)
  val osmListings = OsmListingRepository(db, clock)

  fun worker(): OutreachWorker = OutreachWorker(outbox, mailer, config, clock, SimpleMeterRegistry())

  fun discoveryWorker(): DiscoveryWorker = DiscoveryWorker(discoveryRepo, placeSource, scraper, config, osmListings)

  /**
   * Seeds [placeSource] so a pick of [ref] finds [name] with the e-mail tag [address] and no website.
   * [country] `DE` (`addr:country`) is a language signal, so the request form carries a hidden
   * `language`; the default (none) leaves the mail language open, so the form asks for it.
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

  /** Total number of request rows (any origin, confirmed or not). */
  fun requestCount(): Long = db.driver.executeQuery(
    identifier = null,
    sql = "SELECT count(*) FROM request",
    mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! else 0L) },
    parameters = 0,
  ).value

  /**
   * The raw confirm token of the newest request that still carries one, decrypted from the DB with the
   * test keys (what the confirm mail would carry); null when there is none.
   */
  fun lastConfirmToken(): String? {
    val (hash, enc) = db.driver.executeQuery(
      identifier = null,
      sql = "SELECT confirm_hash, confirm_token_enc FROM request WHERE confirm_token_enc IS NOT NULL ORDER BY id DESC LIMIT 1",
      mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0) to cursor.getString(1) else null) },
      parameters = 0,
    ).value ?: return null
    return checkNotNull(config.visitorCrypto()).decrypt(checkNotNull(enc), RequestRepository.confirmAad(checkNotNull(hash)))
  }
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
 * Posts the upload form to [url] as a browser does (`multipart/form-data`): the text [fields] and, when
 * given, [photo] as the `photo` file part.
 */
suspend fun io.ktor.client.HttpClient.submitUpload(
  url: String,
  fields: List<Pair<String, String>>,
  photo: ByteArray? = null,
  block: HttpRequestBuilder.() -> Unit = {},
): HttpResponse = submitFormWithBinaryData(
  url = url,
  formData = formData {
    fields.forEach { (name, value) -> append(name, value) }
    photo?.let {
      append("photo", it, Headers.build {
        append(HttpHeaders.ContentDisposition, "filename=\"menu.jpg\"")
        append(HttpHeaders.ContentType, "image/jpeg")
      })
    }
  },
  block = block,
)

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

/** Posts the pick to `/details` (or [path]); like [lookup], [osm] null leaves the field out. */
suspend fun ApplicationTestBuilder.details(
  osm: String?,
  name: String? = "Hiltl",
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/details",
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
 * Picks [osm] (seeded with [TestModule.seedPick]), which answers the request form, and returns the
 * pending lookup id the form posts to `/request`.
 */
suspend fun ApplicationTestBuilder.pickForLanguage(
  osm: String = "N1",
  headers: Map<String, String> = emptyMap(),
  path: String = "/lookup",
): String {
  val body = lookup(osm = osm, headers = headers, path = path).bodyAsText()
  return checkNotNull(lookupIdIn(body)) { "no request form: $body" }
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

private val visitorEmails = AtomicInteger()

/** A fresh visitor address per call, so the per-address limit and the dedupe never meet by accident. */
fun nextVisitorEmail(): String = "visitor${visitorEmails.incrementAndGet()}@mailbox.ch"

/** Posts the request form to `/request` (or [path]); null leaves a field out, [reply]/[notify] tick the consents. */
suspend fun ApplicationTestBuilder.request(
  lookupId: String?,
  email: String? = nextVisitorEmail(),
  language: String? = "de",
  reply: Boolean = false,
  notify: Boolean = false,
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/request",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    lookupId?.let { append("lookup", it) }
    email?.let { append("email", it) }
    language?.let { append("language", it) }
    if (reply) append("reply", "yes")
    if (notify) append("notify", "yes")
    website?.let { append("website", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** Posts a basket to `/request`: one `lookup` field per id of [lookupIds]; otherwise like [request]. */
suspend fun ApplicationTestBuilder.requestBasket(
  lookupIds: List<String>,
  email: String? = nextVisitorEmail(),
  language: String? = "de",
  reply: Boolean = false,
  notify: Boolean = false,
  website: String? = null,
  headers: Map<String, String> = emptyMap(),
  path: String = "/request",
): HttpResponse = client.submitForm(
  url = path,
  formParameters = parameters {
    lookupIds.forEach { append("lookup", it) }
    email?.let { append("email", it) }
    language?.let { append("language", it) }
    if (reply) append("reply", "yes")
    if (notify) append("notify", "yes")
    website?.let { append("website", it) }
  },
) {
  headers.forEach { (name, value) -> header(name, value) }
}

/** Posts the confirm button of the link `/request/confirm/<token>` (with [query], e.g. `?lang=de`). */
suspend fun ApplicationTestBuilder.confirmRequest(
  token: String,
  headers: Map<String, String> = emptyMap(),
  query: String = "",
): HttpResponse = client.submitForm(url = "/request/confirm/$token$query", formParameters = parameters {}) {
  headers.forEach { (name, value) -> header(name, value) }
}

/**
 * The whole visitor flow after a pick: posts the request form for [lookupId], then confirms the link
 * the confirm mail would carry ([TestModule.lastConfirmToken]); returns the confirm response.
 */
suspend fun ApplicationTestBuilder.requestAndConfirm(
  t: TestModule,
  lookupId: String,
  language: String = "de",
  email: String = nextVisitorEmail(),
  reply: Boolean = false,
  notify: Boolean = false,
  headers: Map<String, String> = emptyMap(),
): HttpResponse {
  val before = t.lastConfirmToken()
  val response = request(lookupId, email = email, language = language, reply = reply, notify = notify, headers = headers)
  check(response.status == HttpStatusCode.OK) { "request answered ${response.status}" }
  val token = checkNotNull(t.lastConfirmToken()) { "no confirm token" }
  check(token != before) { "no new request" }
  return confirmRequest(token, headers = headers)
}

/** The lookup id in the request form, or null when the page has none. */
fun lookupIdIn(body: String): String? =
  Regex("""<input[^>]*name="lookup"[^>]*value="([^"]*)"""").find(body)?.groupValues?.get(1)

/** Result-page texts in the default UI language (English: the test client sends no `Accept-Language`). */
const val CHECK_INBOX_TEXT = "If the address can receive messages, a confirmation link is on its way."
const val CONFIRMED_TEXT = "Thank you, your request is confirmed!"
const val PAUSED_TEXT = "Requests are paused right now."
