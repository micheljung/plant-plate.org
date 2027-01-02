package com.plantplate

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import com.plantplate.admin.NimbusOidcClient
import com.plantplate.discovery.AddressHit
import com.plantplate.discovery.Country
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.discovery.ScrapeResult
import com.plantplate.discovery.ScraperParsing
import com.plantplate.discovery.Suggestion
import com.plantplate.mail.FailureKind
import com.plantplate.outreach.OutreachWorker
import com.plantplate.outreach.template.Placeholder
import com.plantplate.outreach.template.TemplateRenderer
import com.plantplate.support.CookieJar
import com.plantplate.support.submitUpload
import com.plantplate.support.FakeOidcProvider
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.requestAndConfirm
import com.plantplate.support.requestBasket
import com.plantplate.support.TestModule
import com.plantplate.support.csrfOf
import com.plantplate.support.getWith
import com.plantplate.support.details
import com.plantplate.support.install
import com.plantplate.support.postWith
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import com.plantplate.support.suggest
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.awaitCancellation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * X1: neither the submitter's IP, nor a recipient address, nor an upload or pixel token, nor any
 * OIDC code, token, admin session value or discovered candidate (name, website, address) appears in any log event, including exception messages,
 * causes and suppressed exceptions. Runs with `READ_RECEIPT_ENABLED=true`, so pixel loads are recorded.
 */
class PrivacyLogTest {
  private val ip = "203.0.113.77"
  private val t = TestModule("TRUST_FORWARDED_HEADERS" to "true", "RATE_LIMIT_PER_HOUR" to "50", "READ_RECEIPT_ENABLED" to "true")
  private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
  private val logs = ListAppender<ILoggingEvent>().also {
    it.start()
    root.addAppender(it)
  }

  @AfterTest
  fun tearDown() {
    root.detachAppender(logs)
    t.close()
  }

  /** A plain exception whose message, cause and suppressed exception all carry the recipient. */
  private fun leakyException(to: String): RuntimeException =
    RuntimeException("550 rejected <$to>", IOException("connection to $to lost", IllegalStateException("for $to"))).apply {
      addSuppressed(IllegalArgumentException("suppressed $to"))
    }

  @Test
  fun noIpAddressOrTokenInAnyLogEvent() = testApplication {
    install(t)
    // One distinct domain per row, so the policy streak spans enough domains to trip the breaker.
    val addresses = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta").map { "info@$it-restaurant.ch" }
    for (a in addresses) t.seed.queued(a)
    val tokens = addresses.map { assertNotNull(t.repo.findByAddress(it)).upload_token }
    val pixelTokens = addresses.map { assertNotNull(assertNotNull(t.repo.findByAddress(it)).pixel_token) }

    // Row order is (next_attempt_at, id): the first render fails, the others are sent in order.
    var renders = 0
    val worker = OutreachWorker(t.outbox, t.mailer, t.config, t.clock, SimpleMeterRegistry()) { template, values ->
      if (renders++ == 0) throw IllegalStateException("cannot render ${values[Placeholder.UPLOAD_URL]} for ${addresses[0]}")
      TemplateRenderer.render(template, values)
    }
    t.mailer
      .thenSucceed()
      .then { throw leakyException(it.to) } // AfterDataOrUnknown (non-MailerException): streak 1
      .thenFail(FailureKind.AfterDataOrUnknown, ".", 451, null) // streak 2
      .thenFail(FailureKind.Internal) // not counted
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 3
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 4
      .thenFail(FailureKind.PermanentBeforeData, "RCPT TO", 550, "5.7.1") // streak 5: trip
    worker.processDue()

    assertEquals(7, t.mailer.attempts.size)
    assertEquals(1, t.mailer.sent.size)
    assertTrue(logs.list.any { "policy rejections across domains" in it.formattedMessage }, "breaker tripped")
    assertTrue(logs.list.any { "render failed" in it.formattedMessage }, "render failure logged")

    for (pixel in pixelTokens + "0".repeat(32)) {
      assertEquals(HttpStatusCode.OK, client.get("/o/$pixel.gif") { header("X-Forwarded-For", ip) }.status)
    }
    assertNotNull(assertNotNull(t.repo.findByAddress(addresses[1])).opened_at)

    assertNoneLogged(listOf(ip) + addresses + tokens + pixelTokens)
  }

  /**
   * Admin login through the Nimbus client and the fake provider: neither the code, state, nonce,
   * PKCE verifier, ID token, client secret, session cookie, CSRF token nor the subject appears in
   * any log event, for a successful login, refused logins, a refused POST and a logout.
   */
  @Test
  fun noOidcSecretOrSessionValueInAnyLogEvent() {
    FakeOidcProvider().use { provider ->
      TestModule(*provider.env()).use { m ->
        testApplication {
          application {
            module(
              m.config, m.mailer, m.db, m.clock, startWorker = false, safeHttp = null, placeSource = m.placeSource, scraper = m.scraper,
              oidcClient = NimbusOidcClient(provider.adminConfig(), "${m.config.publicBaseUrl}/admin/callback", provider.http()),
            )
          }
          val client = createClient { followRedirects = false }
          val secrets = mutableListOf(provider.clientSecret, "admin-subject-1")

          suspend fun login(jar: CookieJar, tamper: (String) -> String = { it }): HttpResponse {
            val authorize = client.getWith(jar, "/admin/login").headers[HttpHeaders.Location]!!.toHttpUrl()
            secrets += listOf(authorize.queryParameter("state")!!, authorize.queryParameter("nonce")!!, authorize.queryParameter("code_challenge")!!)
            secrets += jar.cookies.values
            val callback = provider.authorize(authorize.toString()).toHttpUrl()
            secrets += callback.queryParameter("code")!!
            return client.getWith(jar, "${callback.encodedPath}?${tamper(callback.encodedQuery!!)}")
          }

          val jar = CookieJar()
          assertEquals(HttpStatusCode.Found, login(jar).status)
          val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())
          secrets += listOf(csrf) + jar.cookies.values
          assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = csrf.reversed()).status)
          assertEquals(HttpStatusCode.OK, client.postWith(jar, "/admin/logout", csrf = csrf).status)
          assertEquals(HttpStatusCode.BadRequest, login(CookieJar()) { it.replace("state=", "state=x") }.status)
          provider.claims = { audience("someone-else") }
          assertEquals(HttpStatusCode.Forbidden, login(CookieJar()).status)
          provider.claims = { claim("groups", listOf("other-group")) }
          assertEquals(HttpStatusCode.Forbidden, login(CookieJar()).status)

          secrets += provider.idTokens
          secrets += provider.tokenRequests.mapNotNull { r ->
            r.body!!.utf8().split('&').firstOrNull { it.startsWith("code_verifier=") }?.substringAfter('=')
          }
          assertEquals(3, provider.idTokens.size, "the tampered state never reached the token endpoint")
          assertTrue(logs.list.any { "admin logged in" in it.formattedMessage }, "login logged")
          assertTrue(logs.list.any { "not in the admin group" in it.formattedMessage }, "group refusal logged")
          assertTrue(logs.list.any { "invalid ID token" in it.formattedMessage }, "token refusal logged")
          assertNoneLogged(secrets)
        }
      }
    }
  }

  /**
   * A discovery job with fakes, a login, an approve (single and bulk) through the admin UI and a pixel
   * load, all with `X-Forwarded-For` set: no candidate name, website or address, recipient address,
   * pixel or upload token, login secret, session cookie or CSRF value appears in any log event.
   */
  @Test
  fun noCandidateDataInAnyLogEventDuringDiscoveryAndApproval() {
    val adminEnv = arrayOf(
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
      "OIDC_CLIENT_SECRET" to "secret-client-value",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    TestModule("TRUST_FORWARDED_HEADERS" to "true", "RATE_LIMIT_PER_HOUR" to "50", "READ_RECEIPT_ENABLED" to "true", *adminEnv).use { m ->
      testApplication {
        install(m)
        val client = createClient { followRedirects = false }
        val jar = CookieJar()
        client.getWith(jar, "/admin/login")
        val begun = m.oidc.begun.last()
        client.getWith(jar, "/admin/callback?code=the-code&state=${begun.state}")
        val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())

        val places = listOf(
          OsmPlace("node/1", "Zum Goldenen Kohlrabi", "https://www.kohlrabi-wirtshaus.ch", "kontakt@kohlrabi-wirtshaus.ch"),
          OsmPlace("node/2", "Cafe Quittenblau", "https://quittenblau.ch", null),
          OsmPlace("node/3", "Trattoria Rucola Nera", "https://rucola-nera.ch", "chef@gmail.com"),
        )
        m.placeSource.places = places
        m.scraper.results["https://quittenblau.ch/"] = ScrapeResult("info@quittenblau.ch", "de")
        val started = client.postWith(jar, "/admin/jobs", csrf, fields = listOf("country" to "CH", "city" to "Bern"))
        assertEquals(HttpStatusCode.SeeOther, started.status)
        assertTrue(m.discoveryWorker().processNext())

        val ids = m.discoveryRepo.listByJob(1).associate { it.osm_id to it.id }
        assertEquals(3, ids.size)
        assertEquals(HttpStatusCode.OK, client.postWith(jar, "/admin/candidates/${ids.getValue("node/1")}/approve", csrf).status)
        val bulk = client.postWith(jar, "/admin/jobs/1/approve-safe", csrf, fields = listOf("id" to ids.getValue("node/2").toString()))
        assertEquals(HttpStatusCode.OK, bulk.status)
        assertEquals(HttpStatusCode.SeeOther, client.postWith(jar, "/admin/candidates/${ids.getValue("node/3")}/ignore", csrf).status)

        val approved = listOf("kontakt@kohlrabi-wirtshaus.ch", "info@quittenblau.ch").map { assertNotNull(m.repo.findByAddress(it)) }
        for (row in approved) {
          assertEquals(HttpStatusCode.OK, client.get("/o/${row.pixel_token}.gif") { header("X-Forwarded-For", ip) }.status)
        }
        m.seed.queued("visitor@sonnenblume.ch")

        assertTrue(logs.list.any { "admin logged in" in it.formattedMessage }, "login logged")
        val secrets = buildList {
          add(ip)
          add("the-code")
          add("secret-client-value")
          addAll(listOf(begun.state, begun.nonce, begun.verifier))
          addAll(jar.cookies.values)
          add(csrf)
          addAll(places.flatMap { listOfNotNull(it.name, it.website, it.email, it.website?.removePrefix("https://")) })
          add("info@quittenblau.ch")
          add("visitor@sonnenblume.ch")
          addAll(approved.flatMap { listOfNotNull(it.upload_token, it.pixel_token, it.address) })
        }
        assertNoneLogged(secrets)
      }
    }
  }

  /**
   * The lookup with fakes: a pick of a place whose website yields `zq7kontakt@foo.ch` (the language
   * question), its confirm, a second confirm, malformed confirms, a pick whose scrape fails, submits
   * without a pick or with an invalid ref, a resolve timeout, a busy Overpass lock and a paused lookup.
   * Every request posts the sentinel name: it appears in no response body, and no address, local part,
   * name, website, host, OSM ref or lookup id appears in any log event or in `/metrics-micrometer`.
   */
  @Test
  fun noLookupDataInAnyLogEventOrMetric() {
    val roomy = arrayOf(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_TIMEOUT_SECONDS" to "2",
      "LOOKUP_LOCK_WAIT_SECONDS" to "1",
    )
    val sentinel = "Sentinel-Zq7"
    val refs = listOf("N7751", "N7752")
    val secrets = (
      listOf(sentinel, "zq7kontakt@foo.ch", "zq7kontakt", "Hiltl", "Zürich", "Hiltl Bar", "https://foo.ch", "foo.ch", "https://bar.ch", "bar.ch") + refs
    ).toMutableList()
    val bodies = mutableListOf<String>()
    val metrics = StringBuilder()
    TestModule(*roomy).use { m ->
      m.placeSource.byId[OsmRef.parse(refs[0])!!] = OsmPlace("node/7751", "Hiltl", "https://foo.ch", null, street = "Sihlstrasse 28", place = "Zürich")
      m.placeSource.byId[OsmRef.parse(refs[1])!!] = OsmPlace("node/7752", "Hiltl Bar", "https://bar.ch", null, place = "Zürich")
      m.scraper.behaviour = { url ->
        if ("bar.ch" in url) throw IOException("scrape of $url failed")
        m.scraper.results[url] ?: ScrapeResult(null, null)
      }
      m.scraper.results["https://foo.ch/"] = ScrapeResult("zq7kontakt@foo.ch", null)
      testApplication {
        install(m)
        suspend fun pick(osm: String?, status: HttpStatusCode): String {
          val response = lookup(osm = osm, name = sentinel)
          assertEquals(status, response.status, osm.toString())
          return response.bodyAsText().also { bodies += it }
        }
        val id = assertNotNull(lookupIdIn(pick(refs[0], HttpStatusCode.OK)))
        secrets += id
        assertEquals(HttpStatusCode.OK, request(id).status)
        assertEquals(HttpStatusCode.BadRequest, request(id).status)
        assertEquals(HttpStatusCode.BadRequest, request("malformed-id").status)
        assertEquals(HttpStatusCode.BadRequest, request(id.take(5), language = "x").status)
        pick(refs[1], HttpStatusCode.OK) // not found, the scrape failed
        pick(null, HttpStatusCode.BadRequest) // no pick
        pick("", HttpStatusCode.BadRequest) // no pick, the field empty
        pick("x", HttpStatusCode.BadRequest) // invalid ref
        m.placeSource.byIdBehaviour = { awaitCancellation() }
        pick(refs[0], HttpStatusCode.ServiceUnavailable) // timeout
        m.placeSource.byIdBehaviour = null
        m.placeSource.lockHeld = true
        pick(refs[0], HttpStatusCode.ServiceUnavailable) // lock busy
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    TestModule(*roomy, "LOOKUP_GLOBAL_PER_HOUR" to "0").use { m ->
      testApplication {
        install(m)
        val paused = lookup(osm = refs[0], name = sentinel)
        assertEquals(HttpStatusCode.ServiceUnavailable, paused.status)
        bodies += paused.bodyAsText()
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("lookup_total" in metrics && "lookup_resolve_total" in metrics, "outcome counters exist")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    for (body in bodies) assertTrue(sentinel !in body, "the typed name is never echoed")
    assertTrue(logs.list.any { "lookup unavailable" in it.formattedMessage }, "timeout logged")
    assertNoneLogged(secrets)
  }

  /**
   * The chain run (AC13): a site with two branch addresses and per-branch page contexts, resolved for a
   * pick of each branch, a pick that ends ambiguous (not found) and a partial scrape. No branch address,
   * context text, host or OSM ref appears in any log event or in `/metrics-micrometer`, and no address,
   * context or host in any response body.
   */
  @Test
  fun noChainHitDataInAnyLogEventMetricOrResponseBody() {
    val roomy = arrayOf(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_TIMEOUT_SECONDS" to "2",
      "LOOKUP_LOCK_WAIT_SECONDS" to "1",
    )
    val refs = listOf("N7761", "N7762", "N7763", "N7764")
    val secrets = mutableListOf(
      "zq5bern@zq5kette.ch", "zq5zuri@zq5kette.ch", "zq5bern", "zq5zuri", "zq5kette.ch", "https://zq5kette.ch",
      "Zq5gasse", "Zq5quai", "Zq5platz", "Zq5Bistro",
      "zq5cf@zq5agentur.ch", "zq5obf@zq5agentur.ch", "zq5cf", "zq5obf", "zq5agentur", "zq5formular.ch",
    ) + refs
    val bodies = mutableListOf<String>()
    val metrics = StringBuilder()
    TestModule(*roomy).use { m ->
      val site = "https://zq5kette.ch"
      m.placeSource.byId[OsmRef.parse(refs[0])!!] = OsmPlace("node/7761", "Kette Bern", site, null, street = "Zq5gasse 3", place = "Bern", postcode = "3011")
      m.placeSource.byId[OsmRef.parse(refs[1])!!] = OsmPlace("node/7762", "Kette Zuri", site, null, street = "Zq5quai 2", place = "Zuri", postcode = "8001")
      m.placeSource.byId[OsmRef.parse(refs[2])!!] = OsmPlace("node/7763", "Kette Basel", site, null, street = "Zq5platz 9", place = "Basel", postcode = "4001")
      val bernContext = "Zq5Bistro Zq5gasse 3, 3011 Bern"
      val zuriContext = "Zq5Bistro Zq5quai 2, 8001 Zuri"
      val hits = listOf(
        AddressHit("zq5bern@zq5kette.ch", "$bernContext ", at = bernContext.length),
        AddressHit("zq5zuri@zq5kette.ch", "$zuriContext ", at = zuriContext.length),
      )
      m.scraper.results["$site/"] = ScrapeResult(null, null, hits = hits, complete = false)
      // a Cloudflare-protected and an obfuscated agency address (foreign, never chosen) beside a contact form
      val cf = (listOf(0x2a) + "zq5cf@zq5agentur.ch".toByteArray().map { it.toInt() xor 0x2a }).joinToString("") { "%02x".format(it) }
      val page = """<p>Zq5Bistro <span data-cfemail="$cf">[email protected]</span> zq5obf (at) zq5agentur [dot] ch</p><form><textarea></textarea></form>"""
      m.placeSource.byId[OsmRef.parse(refs[3])!!] = OsmPlace("node/7764", "Formular", "https://zq5formular.ch", null, place = "Bern")
      val pageHits = ScraperParsing.findHits(page, emptySet())
      assertEquals(listOf("zq5cf@zq5agentur.ch", "zq5obf@zq5agentur.ch"), pageHits.map { it.address })
      m.scraper.results["https://zq5formular.ch/"] = ScrapeResult(null, null, hits = pageHits, formSeen = ScraperParsing.hasContactForm(page))
      testApplication {
        install(m)
        suspend fun pick(ref: String): String = lookup(osm = ref, name = "Sentinel-Zq5").bodyAsText().also { bodies += it }
        assertNotNull(lookupIdIn(pick(refs[0])), "Bern resolves")
        assertNotNull(lookupIdIn(pick(refs[1])), "Zuri resolves")
        assertEquals(null, lookupIdIn(pick(refs[2])), "Basel matches no branch")
        assertEquals(null, lookupIdIn(pick(refs[3])), "agency addresses are no match")
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("lookup_resolve_total" in metrics, "outcome counters exist")
    // the form page has (unchosen) hits, so it is no form_only
    assertTrue("lookup_resolve_total{outcome=\"no_address_on_pages\"} 1.0" in metrics, "the form page ends no_address_on_pages")
    assertTrue("lookup_resolve_total{outcome=\"form_only\"} 1.0" !in metrics, "the form page is no form_only")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    // the not-found page lists the website and the pick view its own street, so only addresses and the scraped context are barred from bodies
    val bodySecrets = listOf("zq5bern@zq5kette.ch", "zq5zuri@zq5kette.ch", "zq5bern", "zq5zuri", "Zq5Bistro", "zq5cf", "zq5obf", "zq5agentur")
    for (body in bodies) for (secret in bodySecrets) assertTrue(secret !in body, "a response leaks $secret")
    assertNoneLogged(secrets)
  }

  /**
   * Suggestions and the resolve of a pick: success, empty, an error whose message carries the typed
   * fragment, a timeout, a 429, and resolves that end found, not-found and lock busy. No fragment,
   * returned row (name, street, city), OSM ref or resolved address appears in any log event or in
   * `/metrics-micrometer`.
   */
  @Test
  fun noSuggestDataInAnyLogEventOrMetric() {
    val fragment = "Zq7frag"
    val refs = listOf("N7731", "W7732")
    val secrets = mutableListOf(fragment, "Zq7Name", "Zq7strasse 9", "Zq7stadt", "zq7pick@pick.ch", "zq7pick", "pick.ch", "47.98765", "8.12345") + refs
    val metrics = StringBuilder()
    TestModule(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_LOCK_WAIT_SECONDS" to "1",
      "SUGGEST_RATE_LIMIT_PER_HOUR" to "5",
      "SUGGEST_TIMEOUT_SECONDS" to "1",
    ).use { m ->
      m.suggestions.items = listOf(Suggestion(OsmRef.parse(refs[0])!!, "Zq7Name", "Zq7strasse 9", "Zq7stadt", Country.CH, 47.98765, 8.12345))
      m.placeSource.byId[OsmRef.parse(refs[0])!!] = OsmPlace("node/7731", "Zq7Name", null, "zq7pick@pick.ch", street = "Zq7strasse 9", place = "Zq7stadt")
      testApplication {
        install(m)
        val ok = suggest(q = fragment)
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(refs[0] in ok.bodyAsText(), "rows returned")
        m.suggestions.then { emptyList() }
        assertEquals(HttpStatusCode.OK, suggest(q = fragment).status) // empty
        m.suggestions.then { q -> throw DiscoveryException("photon failed for ${q.query}") }
        assertEquals(HttpStatusCode.ServiceUnavailable, suggest(q = fragment).status) // error
        m.suggestions.then { awaitCancellation() }
        assertEquals(HttpStatusCode.ServiceUnavailable, suggest(q = fragment).status) // timeout
        assertEquals(HttpStatusCode.OK, suggest(q = fragment).status)
        assertEquals(HttpStatusCode.TooManyRequests, suggest(q = fragment).status)

        assertEquals(HttpStatusCode.OK, lookup(osm = refs[0], name = "Zq7Name").status) // found
        assertEquals(HttpStatusCode.OK, lookup(osm = refs[1], name = "Zq7Name").status) // not found
        m.placeSource.lockHeld = true
        assertEquals(HttpStatusCode.ServiceUnavailable, lookup(osm = refs[0], name = "Zq7Name").status) // lock busy
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("suggest_total" in metrics && "lookup_resolve_total" in metrics, "outcome counters exist")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    assertTrue(logs.list.any { "suggest unavailable" in it.formattedMessage }, "error logged")
    assertNoneLogged(secrets)
  }

  /**
   * The same flows in fragment mode (`X-VG-Fragment: 1`): a pick that is found, one not found and one
   * with a busy lock, a confirm that queues and one with an invalid language. No name, ref, street,
   * city, address, host or lookup id appears in any log event or in `/metrics-micrometer`.
   */
  @Test
  fun noFragmentDataInAnyLogEventOrMetric() {
    val refs = listOf("N7741", "W7742")
    val secrets = (listOf("Zq7FragName", "Zq7fragstrasse 9", "Zq7fragstadt", "zq7frag@fragpick.ch", "zq7frag", "fragpick.ch") + refs).toMutableList()
    val fragment = mapOf("X-VG-Fragment" to "1")
    val metrics = StringBuilder()
    TestModule(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_LOCK_WAIT_SECONDS" to "1",
    ).use { m ->
      m.placeSource.byId[OsmRef.parse(refs[0])!!] =
        OsmPlace("node/7741", "Zq7FragName", null, "zq7frag@fragpick.ch", street = "Zq7fragstrasse 9", place = "Zq7fragstadt")
      testApplication {
        install(m)
        val found = lookup(osm = refs[0], name = "Zq7FragName", headers = fragment)
        assertEquals(HttpStatusCode.OK, found.status)
        val id = assertNotNull(lookupIdIn(found.bodyAsText()))
        secrets += id
        assertEquals(HttpStatusCode.BadRequest, request(id, language = "fr", headers = fragment).status) // invalid language
        assertEquals(HttpStatusCode.OK, request(id, language = "de", headers = fragment).status) // stored
        assertEquals(HttpStatusCode.OK, lookup(osm = refs[1], name = "Zq7FragName", headers = fragment).status) // not found
        m.placeSource.lockHeld = true
        assertEquals(
          HttpStatusCode.ServiceUnavailable,
          lookup(osm = refs[0], name = "Zq7FragName", headers = fragment).status,
        ) // lock busy
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    assertNoneLogged(secrets)
  }

  /**
   * `POST /details` (found, not found, invalid, lock busy, paused by a spent budget) and the follow-up
   * lookup that reuses the cache: no name, street, city, website, e-mail tag, ref or coordinate appears in
   * any log event or in `/metrics-micrometer`, and the posted name is never echoed.
   */
  @Test
  fun noDetailsDataInAnyLogEventOrMetric() {
    val refs = listOf("N7751", "W7752")
    val secrets = (listOf("Zq7DetName", "Zq7detstrasse 9", "Zq7detstadt", "zq7det@detpick.ch", "zq7det", "detpick.ch", "47.98765", "8.12345", "Zq7Typed") + refs).toMutableList()
    val fragment = mapOf("X-VG-Fragment" to "1")
    val metrics = StringBuilder()
    val bodies = mutableListOf<String>()
    TestModule(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "DETAILS_RATE_LIMIT_PER_HOUR" to "100",
      "DETAILS_NET_RATE_LIMIT_PER_HOUR" to "100",
    ).use { m ->
      m.placeSource.details[OsmRef.parse(refs[0])!!] =
        OsmPlace("node/7751", "Zq7DetName", "https://detpick.ch/", "zq7det@detpick.ch", street = "Zq7detstrasse 9", place = "Zq7detstadt", lat = 47.98765, lon = 8.12345)
      testApplication {
        install(m)
        for (h in listOf(fragment, emptyMap())) {
          for (osm in listOf(refs[0], refs[1], "bad")) bodies += details(osm = osm, name = "Zq7Typed", headers = h).bodyAsText()
        }
        m.placeSource.lockHeld = true
        assertEquals(HttpStatusCode.ServiceUnavailable, details(osm = refs[0], name = "Zq7Typed", headers = fragment).status)
        m.placeSource.lockHeld = false
        bodies += lookup(osm = refs[0], name = "Zq7Typed", headers = fragment).bodyAsText()
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("details_total" in metrics, "outcome counter exists")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    assertTrue(bodies.none { "Zq7Typed" in it }, "the typed name is never echoed")
    assertNoneLogged(secrets)
  }

  /**
   * A visitor confirm that stores a business (city from OSM), its mail, the upload page
   * (GET, an invalid POST, a submit, a resubmit, an `Origin: null` POST, a bogus token), both public
   * lists, an admin approve, the admin Listings section with `?q=` and two delists: no business name,
   * city, website, OSM ref, upload token, menu URL, note or `?q=` value appears in any log event or in
   * `/metrics-micrometer`.
   */
  @Test
  fun noBusinessOrUploadDataInAnyLogEventOrMetric() {
    val adminEnv = arrayOf(
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
      "OIDC_CLIENT_SECRET" to "secret-client-value",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    val secrets = mutableListOf(
      "Zq8Name", "Zqachtstadt", "https://zq8.ch/", "node/880011", "880011", "https://zq8.ch/menu", "Zq8note", "zq8info@zq8.ch",
      "Zq9Silent", "Zq9stadt", "https://zq9.ch/", "zq9info@zq9.ch",
    )
    val metrics = StringBuilder()
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100", *adminEnv).use { m ->
      testApplication {
        install(m)
        val client = createClient { followRedirects = false }

        // Visitor confirm: the business is stored, then mailed.
        m.placeSource.byId[OsmRef.parse("N880011")!!] = OsmPlace("node/880011", "Zq8Name", "https://zq8.ch/", "zq8info@zq8.ch", place = "Zqachtstadt")
        val id = assertNotNull(lookupIdIn(lookup(osm = "N880011", name = "Zq8Name").bodyAsText()))
        assertEquals(HttpStatusCode.OK, requestAndConfirm(m, id).status)
        val row = assertNotNull(m.repo.findByAddress("zq8info@zq8.ch"))
        assertEquals(listOf("node/880011", "Zq8Name", "Zqachtstadt", "https://zq8.ch/"), listOf(row.osm_ref, row.business_name, row.business_city, row.business_website))
        m.worker().processDue()
        val token = row.upload_token
        assertTrue("/upload/$token" in m.mailer.sent.single { it.to == "zq8info@zq8.ch" }.textBody)
        secrets += listOf(token, id)

        // The upload page.
        assertEquals(HttpStatusCode.OK, client.get("/upload/$token").status)
        assertEquals(HttpStatusCode.OK, client.get("/upload/AAAAAAAAAAAAAAAAAAAAAA").status)
        // The photo carries the sentinel in its EXIF data and file name; neither may surface anywhere.
        val photo = com.plantplate.support.Images.withExif(com.plantplate.support.Images.jpeg(), 6, description = "zq8photo")
        suspend fun upload(confirmed: Boolean, origin: String? = null, image: ByteArray? = photo) = client.submitFormWithBinaryData(
          "/upload/$token",
          formData {
            if (confirmed) append("offer_confirmed", "yes")
            append("menu_url", "https://zq8.ch/menu")
            append("note", "Zq8note")
            image?.let {
              append("photo", it, Headers.build {
                append(HttpHeaders.ContentDisposition, "filename=\"zq8photo.jpg\"")
                append(HttpHeaders.ContentType, "image/jpeg")
              })
            }
          },
        ) { origin?.let { header(HttpHeaders.Origin, it) } }
        assertEquals(HttpStatusCode.Forbidden, upload(true, origin = "null").status)
        assertEquals(HttpStatusCode.BadRequest, upload(false).status)
        assertEquals(HttpStatusCode.BadRequest, upload(true, image = byteArrayOf(1, 2, 3)).status) // unreadable photo
        assertEquals(HttpStatusCode.OK, upload(true).status)
        assertEquals(HttpStatusCode.OK, upload(true).status) // replaces the pending one
        secrets += "zq8photo"

        // The opt-out link: the page, a foreign origin, the opt-out, and an unknown well-formed token.
        val sentinelToken = "Zq8OptOutSentinelTok00"
        secrets += sentinelToken
        assertEquals(HttpStatusCode.OK, client.get("/optout/$token").status)
        assertEquals(HttpStatusCode.Forbidden, client.submitForm("/optout/$token", parameters { }) { header(HttpHeaders.Origin, "null") }.status)
        assertEquals(HttpStatusCode.OK, client.submitForm("/optout/$token", parameters { }).status)
        assertEquals(HttpStatusCode.OK, client.get("/optout/$sentinelToken").status)
        val unknown = client.submitForm("/optout/$sentinelToken", parameters { })
        assertEquals(HttpStatusCode.OK, unknown.status)
        assertTrue(sentinelToken !in unknown.bodyAsText(), "the done page does not echo the token")

        // A second business that never replies, then both public lists after 30 days.
        secrets += m.sentBusiness("zq9info@zq9.ch", "Zq9Silent", city = "Zq9stadt", website = "https://zq9.ch/").upload_token
        m.clock.advance(Duration.ofDays(30))
        assertTrue("Zq9Silent" in client.get("/no-reaction").bodyAsText())
        assertEquals(HttpStatusCode.OK, client.get("/catalogue").status)

        // Admin: approve the submission, then find and delist both businesses via ?q=.
        val jar = CookieJar()
        client.getWith(jar, "/admin/login")
        client.getWith(jar, "/admin/callback?code=the-code&state=${m.oidc.begun.last().state}")
        val dashboard = client.getWith(jar, "/admin").bodyAsText()
        val csrf = csrfOf(dashboard)
        secrets += csrf
        val approve = assertNotNull(Regex("<form action=\"(/admin/submissions/\\d+/approve)\"").find(dashboard)).groupValues[1]
        val revision = assertNotNull(Regex("name=\"revision\" value=\"(\\d+)\"").find(dashboard)).groupValues[1]
        assertEquals("1", revision, "the resubmit replaced the first upload")
        // The admin sees the re-encoded photo: no trace of the sentinel from its metadata or file name.
        val photoLink = assertNotNull(Regex("href=\"(/admin/submissions/\\d+/photo\\?rev=1)\"").find(dashboard)).groupValues[1]
        val stored = client.getWith(jar, photoLink).readRawBytes()
        assertFalse("zq8photo" in String(stored, Charsets.ISO_8859_1))
        assertEquals(HttpStatusCode.SeeOther, client.postWith(jar, approve, csrf, fields = listOf("revision" to revision)).status)
        assertTrue("Zq8Name" in client.get("/catalogue").bodyAsText())
        for (name in listOf("Zq8Name", "Zq9Silent")) {
          val listings = client.getWith(jar, "/admin/listings?q=$name").bodyAsText()
          assertTrue(name in listings)
          val delist = assertNotNull(Regex("<form action=\"(/admin/listings/\\d+/delist)\"").find(listings)).groupValues[1]
          assertEquals(HttpStatusCode.SeeOther, client.postWith(jar, delist, csrf).status)
        }
        assertTrue("Zq8Name" !in client.get("/catalogue").bodyAsText())
        assertTrue("Zq9Silent" !in client.get("/no-reaction").bodyAsText())
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("upload_total" in metrics, "outcome counters exist")
    val outcomes = Regex("upload_total\\{[^}]*outcome=\"([^\"]+)\"").findAll(metrics).map { it.groupValues[1] }.toSet()
    val allowed = setOf("form", "neutral", "forbidden", "invalid", "photo_invalid", "too_large", "busy", "timeout", "submitted", "resubmitted")
    assertTrue(outcomes.isNotEmpty() && allowed.containsAll(outcomes), outcomes.toString())
    val optOutOutcomes = Regex("optout_total\\{[^}]*outcome=\"([^\"]+)\"").findAll(metrics).map { it.groupValues[1] }.toSet()
    assertEquals(setOf("page", "neutral", "done", "forbidden"), optOutOutcomes)
    assertTrue("submission_oldest_pending_seconds" in metrics && "recipients_stopped" in metrics, "the new gauges exist")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    assertTrue(logs.list.any { "admin logged in" in it.formattedMessage }, "login logged")
    assertNoneLogged(secrets)
  }

  /**
   * The visitor flow end to end (plan Step 4 sentinels): a pick, `POST /request` with the visitor
   * address `zq9visitor+tag@zq9sentinel.ch` and both consents, an invalid address, a repeat of the same
   * visitor, a confirm mail that fails with an exception carrying the address and one that is sent, the
   * link's GET and POST, the restaurant mail with the Reply-To, and the admin dashboard. Neither the
   * address, its local part, its domain, the confirm token, the `visitor_hash`, the `rate_hash` nor the
   * `email_enc` value appears in any log event, in `/metrics-micrometer` or in any response body; the
   * restaurant mail carries the address only as Reply-To.
   */
  @Test
  fun noVisitorDataInAnyLogEventMetricOrResponseBody() {
    val visitor = "zq9visitor+tag@zq9sentinel.ch"
    val secrets = mutableListOf(visitor, "zq9visitor", "zq9sentinel.ch", "zq9sentinel")
    val bodies = mutableListOf<String>()
    val metrics = StringBuilder()
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100").use { m ->
      m.placeSource.byId[OsmRef.parse("N990011")!!] = OsmPlace("node/990011", "Zq9Gasthaus", null, "info@zq9gasthaus.ch", place = "Bern")
      testApplication {
        install(m)
        suspend fun keep(response: HttpResponse): HttpResponse = response.also { bodies += it.bodyAsText() }
        val id = assertNotNull(lookupIdIn(keep(lookup(osm = "N990011")).bodyAsText()))
        assertEquals(HttpStatusCode.BadRequest, keep(request(id, email = "zq9visitor@@zq9sentinel.ch")).status)
        assertEquals(HttpStatusCode.OK, keep(request(id, email = visitor, reply = true, notify = true)).status)
        val again = assertNotNull(lookupIdIn(keep(lookup(osm = "N990011")).bodyAsText()))
        assertEquals(HttpStatusCode.OK, keep(request(again, email = "ZQ9VISITOR+other@zq9sentinel.ch")).status)
        val rows = (1L..2L).map { assertNotNull(m.requests.find(it)) }
        for (row in rows) secrets += listOfNotNull(row.visitorHash, row.rateHash, row.emailEnc)

        // The first confirm mail fails with an exception that names the address, the second is sent.
        m.mailer.thenThrow(leakyException(visitor)).thenSucceed()
        m.worker().processDue()
        m.clock.advance(Duration.ofMinutes(10))
        m.worker().processDue()
        val confirmMail = m.mailer.sent.single { "/request/confirm/" in it.textBody }
        assertEquals("zq9visitor+other@zq9sentinel.ch", confirmMail.to)
        assertTrue("Zq9Gasthaus" !in confirmMail.textBody, "no restaurant name in a confirm mail")
        val token = assertNotNull(Regex("/request/confirm/([A-Za-z0-9_-]{22})").find(confirmMail.textBody)).groupValues[1]
        secrets += token

        assertEquals(HttpStatusCode.OK, keep(client.get("/request/confirm/$token")).status)
        assertEquals(HttpStatusCode.OK, keep(confirmRequest(token)).status)
        assertEquals(HttpStatusCode.OK, keep(confirmRequest(token)).status) // repeat
        m.clock.advance(Duration.ofMinutes(10))
        m.worker().processDue()
        val restaurantMail = m.mailer.sent.single { it.to == "info@zq9gasthaus.ch" }
        assertEquals(null, restaurantMail.replyTo, "the confirming visitor gave no Reply-To consent")
        for (secret in secrets) {
          assertTrue(secret !in restaurantMail.textBody + restaurantMail.htmlBody + restaurantMail.subject, "the restaurant mail leaks a secret")
        }
        assertTrue("ich würde gern bei Ihnen essen" in restaurantMail.textBody.replace("\n", " "), restaurantMail.textBody)
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue("request_total" in metrics && "request_confirm_total" in metrics && "outbox_queued" in metrics, "counters and gauges exist")
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    for (body in bodies) for (secret in secrets) assertTrue(secret !in body, "a response body leaks a secret")
    assertNoneLogged(secrets)
  }

  /**
   * A two-item basket (submit, confirm mail, confirm-all, restaurant mails): the sentinel address, the
   * token and the stored secrets reach no log event, metric or response body.
   */
  @Test
  fun aBasketLeaksNoVisitorData() {
    val visitor = "zq9visitor+tag@zq9sentinel.ch"
    val secrets = mutableListOf(visitor, "zq9visitor", "zq9sentinel.ch", "zq9sentinel")
    val bodies = mutableListOf<String>()
    val metrics = StringBuilder()
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100").use { m ->
      m.placeSource.byId[OsmRef.parse("N990021")!!] = OsmPlace("node/990021", "Zq9Eins", null, "info@zq9eins.ch", place = "Bern")
      m.placeSource.byId[OsmRef.parse("N990022")!!] = OsmPlace("node/990022", "Zq9Zwei", null, "info@zq9zwei.ch", place = "Bern")
      testApplication {
        install(m)
        suspend fun keep(response: HttpResponse): HttpResponse = response.also { bodies += it.bodyAsText() }
        val ids = listOf("N990021", "N990022").map { assertNotNull(lookupIdIn(keep(lookup(osm = it)).bodyAsText())) }
        assertEquals(HttpStatusCode.BadRequest, keep(requestBasket(ids + "nope", email = visitor)).status)
        assertEquals(HttpStatusCode.OK, keep(requestBasket(ids, email = visitor, reply = true, notify = true)).status)
        for (id in 1L..2L) assertNotNull(m.requests.find(id)).let { secrets += listOfNotNull(it.visitorHash, it.rateHash, it.emailEnc) }

        m.worker().processDue()
        val confirmMail = m.mailer.sent.single { "/request/confirm/" in it.textBody }
        assertTrue("Zq9" !in confirmMail.textBody, "no restaurant name in a confirm mail")
        val token = assertNotNull(Regex("/request/confirm/([A-Za-z0-9_-]{22})").find(confirmMail.textBody)).groupValues[1]
        secrets += token

        assertEquals(HttpStatusCode.OK, keep(client.get("/request/confirm/$token")).status)
        assertEquals(HttpStatusCode.OK, keep(confirmRequest(token)).status)
        m.clock.advance(Duration.ofMinutes(10))
        m.worker().processDue()
        assertEquals(2, m.mailer.sent.count { it.to == "info@zq9eins.ch" || it.to == "info@zq9zwei.ch" })
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak a secret")
    for (body in bodies) for (secret in secrets) assertTrue(secret !in body, "a response body leaks a secret")
    assertNoneLogged(secrets)
  }

  /**
   * The visitor flow with `MAIL_REDIRECT_TO`: every mail goes to the redirect address, a confirm mail
   * that fails with an exception naming it included; the address, its local part and its domain appear
   * in no log event, no metric and no response body, and the fixed startup warning is logged.
   */
  @Test
  fun noRedirectAddressInAnyLogEventMetricOrResponseBody() {
    val redirect = "zq9redirect@zq9sink.ch"
    val secrets = listOf(redirect, "zq9redirect", "zq9sink")
    val bodies = mutableListOf<String>()
    val metrics = StringBuilder()
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "MAIL_REDIRECT_TO" to redirect).use { m ->
      m.placeSource.byId[OsmRef.parse("N990013")!!] = OsmPlace("node/990013", "Zq9Stube", null, "info@zq9stube.ch", place = "Bern")
      testApplication {
        install(m)
        suspend fun keep(response: HttpResponse): HttpResponse = response.also { bodies += it.bodyAsText() }
        val id = assertNotNull(lookupIdIn(keep(lookup(osm = "N990013")).bodyAsText()))
        assertEquals(HttpStatusCode.OK, keep(request(id, email = "v@mailbox.ch", reply = true, notify = true)).status)
        m.mailer.thenThrow(leakyException(redirect)).thenSucceed()
        m.worker().processDue()
        m.clock.advance(Duration.ofMinutes(10))
        m.worker().processDue()
        val token = assertNotNull(m.lastConfirmToken())
        assertEquals(HttpStatusCode.OK, keep(client.get("/request/confirm/$token")).status)
        assertEquals(HttpStatusCode.OK, keep(confirmRequest(token)).status)
        m.clock.advance(Duration.ofMinutes(10))
        m.worker().processDue()
        val restaurant = assertNotNull(m.repo.findByAddress("info@zq9stube.ch"))
        assertEquals("sent", m.outbox.restaurantMails(restaurant.id).single().status)
        assertTrue(m.mailer.attempts.size >= 2 && m.mailer.attempts.all { it.to == redirect })
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
    }
    assertTrue(logs.list.any { it.formattedMessage == "MAIL_REDIRECT_TO is set: every outgoing mail goes to the redirect address" })
    for (secret in secrets) assertTrue(secret !in metrics, "metrics leak the redirect address")
    for (body in bodies) for (secret in secrets) assertTrue(secret !in body, "a response body leaks the redirect address")
    assertNoneLogged(secrets)
  }

  /**
   * With the map enabled, the confirmed business's OSM ref is published in `/map/counts.json` (the body
   * may carry it) and appears in no log event and no metric.
   */
  @Test
  fun noOsmRefOfAConfirmedBusinessInLogsOrMetricsWithTheMapEnabled() {
    val ref = "node/990077"
    TestModule(
      "RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      "TILES_BASE_URL" to "https://tiles.example.org",
    ).use { m ->
      m.placeSource.byId[OsmRef.parse("N990077")!!] = OsmPlace(ref, "Zq9Karte", null, "info@zq9karte.ch", place = "Bern")
      val metrics = StringBuilder()
      testApplication {
        install(m)
        val id = assertNotNull(lookupIdIn(lookup(osm = "N990077").bodyAsText()))
        assertEquals(HttpStatusCode.OK, requestAndConfirm(m, id).status)
        val body = client.get("/map/counts.json").bodyAsText()
        assertTrue(ref in body && "\"n\":1" in body, body)
        metrics.append(client.get("/metrics-micrometer").bodyAsText())
      }
      for (secret in listOf(ref, "990077", "N990077")) assertTrue(secret !in metrics, "metrics leak the ref")
      assertNoneLogged(listOf(ref, "990077", "N990077"))
    }
  }

  /**
   * A restaurant mail whose visitor consented to Reply-To: the address is the Reply-To header and in
   * no body or subject; nothing about it is logged.
   */
  @Test
  fun aReplyToConsentPutsTheAddressOnlyInTheReplyToHeader() {
    val visitor = "zq9visitor+tag@zq9sentinel.ch"
    TestModule("RATE_LIMIT_PER_HOUR" to "100").use { m ->
      m.placeSource.byId[OsmRef.parse("N990012")!!] = OsmPlace("node/990012", "Zq9Bistro", null, "info@zq9bistro.ch", place = "Bern")
      testApplication {
        install(m)
        val id = assertNotNull(lookupIdIn(lookup(osm = "N990012").bodyAsText()))
        assertEquals(HttpStatusCode.OK, requestAndConfirm(m, id, email = visitor, reply = true).status)
        m.worker().processDue()
        val mail = m.mailer.sent.single { it.to == "info@zq9bistro.ch" }
        assertEquals(visitor, mail.replyTo)
        assertTrue("zq9" !in (mail.textBody + mail.htmlBody + mail.subject).replace("zq9bistro", ""), "the address only as Reply-To")
        assertTrue("/optout/" in mail.textBody, mail.textBody)
      }
    }
    assertNoneLogged(listOf(visitor, "zq9visitor", "zq9sentinel"))
  }

  /**
   * An unhandled throwable on a route whose path carries a token (here a broken table): the response is
   * the "temporarily unavailable" page, and the only log line names the exception class and the route
   * template, never the path, the token or the exception message.
   */
  @Test
  fun anUnhandledErrorOnATokenRouteLogsNeitherPathNorToken() {
    var token = ""
    TestModule("RATE_LIMIT_PER_HOUR" to "100").use { m ->
      testApplication {
        install(m)
        token = m.sentBusiness("zq8info@zq8.ch", "Zq8Name").upload_token
        client.get("/")
        m.db.driver.execute(null, "DROP VIEW mail_stopped", 0)
        m.db.driver.execute(null, "ALTER TABLE submission RENAME TO submission_gone", 0)
        m.db.driver.execute(null, "ALTER TABLE recipient RENAME TO recipient_gone", 0)
        logs.list.clear()
        val responses = listOf(
          client.get("/upload/$token"),
          client.submitUpload("/upload/$token", listOf("offer_confirmed" to "yes", "menu_url" to "https://zq8.ch/menu")),
          client.get("/optout/$token"),
          client.submitForm("/optout/$token", parameters { }),
        )
        for (response in responses) {
          assertEquals(HttpStatusCode.InternalServerError, response.status)
          assertTrue("Temporarily unavailable" in response.bodyAsText())
          assertTrue(token !in response.bodyAsText())
        }
        val lines = logs.list.filter { it.level == ch.qos.logback.classic.Level.ERROR }.map { it.formattedMessage }
        assertEquals(4, lines.size, lines.toString())
        assertTrue(lines.all { Regex("""unhandled [\w.$]+ on /(upload|optout)/\{token}""").matches(it) }, lines.toString())
        assertTrue(logs.list.none { it.throwableProxy != null }, "no stack trace with a message")
      }
    }
    assertNoneLogged(listOf(token, "zq8info", "Zq8Name", "submission_gone", "recipient_gone"))
  }

  private fun assertNoneLogged(secrets: List<String>) {
    assertTrue(logs.list.isNotEmpty())
    for (event in logs.list) {
      val texts = buildList {
        add(event.formattedMessage ?: "")
        add(event.message ?: "")
        event.argumentArray?.forEach { add(it?.toString() ?: "") }
        event.mdcPropertyMap.forEach { (k, v) -> add("$k=$v") }
        event.throwableProxy?.let { addThrowable(it, this) }
      }
      for (secret in secrets) {
        for (text in texts) assertTrue(secret !in text, "log event leaks a secret: ${event.loggerName} ${event.level}")
      }
    }
  }

  @Test
  fun rootAndKtorLoggersAreAtInfo() {
    assertEquals(Level.INFO, root.level)
    assertEquals(Level.INFO, (LoggerFactory.getLogger("io.ktor") as Logger).level)
  }

  private fun addThrowable(proxy: IThrowableProxy, out: MutableList<String>, seen: MutableSet<IThrowableProxy> = mutableSetOf()) {
    if (!seen.add(proxy)) return
    out += proxy.className
    out += proxy.message ?: ""
    proxy.cause?.let { addThrowable(it, out, seen) }
    proxy.suppressed?.forEach { addThrowable(it, out, seen) }
  }
}
