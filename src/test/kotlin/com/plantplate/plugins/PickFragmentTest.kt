package com.plantplate.plugins

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.plantplate.db.Database
import com.plantplate.discovery.DiscoveryException
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.outreach.Business
import com.plantplate.module
import com.plantplate.support.CHECK_INBOX_TEXT
import com.plantplate.support.PAUSED_TEXT
import com.plantplate.support.TestModule
import com.plantplate.support.request
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.io.File
import java.sql.SQLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Step 3 of the pick-to-request flow: `POST /lookup` and `POST /request` (and the 429 / DB `StatusPages`
 * handlers) answer an HTML fragment for `X-VG-Fragment: 1`, the full page otherwise.
 */
class PickFragmentTest {
  private val modules = mutableListOf<TestModule>()

  private val roomy = arrayOf(
    "RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
    "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
  )

  private val n1 = OsmRef.parse("N1")!!
  private val fragment = mapOf("X-VG-Fragment" to "1")
  private val hostile = "<img src=x onerror=alert(1)>\"'"

  private fun module(vararg overrides: Pair<String, String>, limits: Array<Pair<String, String>> = roomy): TestModule =
    TestModule(*limits, *overrides).also { t ->
      modules += t
      t.placeSource.byId[n1] = OsmPlace(
        "node/1", "Hiltl", "https://hiltl.ch/", "zq7tag@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich", postcode = "8001",
      )
    }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  /** A pick as the script posts it: `osm`, the picked name, the fragment header. */
  private suspend fun ApplicationTestBuilder.pick(
    osm: String? = "N1",
    headers: Map<String, String> = fragment,
    path: String = "/lookup",
    website: String? = null,
  ) = lookup(osm = osm, name = "Hiltl", headers = headers, path = path, website = website)

  private fun vary(response: HttpResponse): List<String> =
    response.headers.getAll(HttpHeaders.Vary).orEmpty().flatMap { it.split(',') }.map { it.trim() }

  /** A fragment: no shell, no script, no address; the fragment response headers. */
  private suspend fun assertFragment(response: HttpResponse, status: HttpStatusCode = HttpStatusCode.OK): String {
    assertEquals(status, response.status)
    assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters())
    assertEquals("1", response.headers["X-VG-Fragment"])
    assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
    assertTrue("X-VG-Fragment" in vary(response), vary(response).toString())
    assertNull(response.headers[HttpHeaders.SetCookie])
    val body = response.bodyAsText()
    assertTrue(body.trimStart().startsWith("<div class=\"vg-pick-step\">"), body)
    for (forbidden in listOf("<html", "<nav", "<script", "@", "zq7tag", "<footer", ">Back</a>")) assertFalse(forbidden in body, "$forbidden in $body")
    return body
  }

  /** A full page: the shell, `Vary: X-VG-Fragment`, no fragment response header. */
  private suspend fun assertFullPage(response: HttpResponse): String {
    assertNull(response.headers["X-VG-Fragment"])
    assertTrue("X-VG-Fragment" in vary(response), vary(response).toString())
    val body = response.bodyAsText()
    assertTrue("<html" in body && "<nav" in body, body)
    return body
  }

  /** The way back is the stage's one static arrow, never a button inside a fragment. */
  private fun assertRetry(body: String) = assertFalse("data-vg-retry" in body, body)

  // --- POST /lookup ---

  @Test
  fun theFormShownAgainAfterAnInvalidAddressKeepsTheWebsiteLink() = testApplication {
    val t = module()
    install(t)
    val lookupId = assertNotNull(lookupIdIn(assertFragment(pick())))
    val body = assertFragment(request(lookupId, email = "nope", headers = fragment), HttpStatusCode.BadRequest)
    assertTrue(Regex("""<a href="https?://[^"]*hiltl\.ch[^"]*" rel="noopener noreferrer" target="_blank">""").containsMatchIn(body), body)
  }

  @Test
  fun theRequestFormLinksTheWebsiteInANewTab() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(pick())
    assertTrue(Regex("""<a href="https?://[^"]*hiltl\.ch[^"]*" rel="noopener noreferrer" target="_blank">[^<]*hiltl\.ch</a>""").containsMatchIn(body), body)
  }

  @Test
  fun aFoundPickWithoutALanguageSignalIsTheRequestFormFragmentWithTheLanguageQuestion() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(pick())
    assertTrue("Which language should we write in?" in body, body)
    assertFalse("Is this the right place?" in body || "<select" in body, body)
    assertTrue("Hiltl" in body && "Sihlstrasse 28, Zürich" in body && "hiltl.ch" in body, body)
    assertTrue("No requests yet – be the first." in body, body)
    assertTrue(body.indexOf("No requests yet") < body.indexOf("name=\"email\""), "the count before the form")
    assertEquals(1, Regex("""action="/request"""").findAll(body).count(), body)
    // One submit button per language, endonyms, the UI language (default en) first.
    val buttons = Regex("""<button name="language" type="submit" class="btn btn-primary btn-lg flex-fill" value="(de|en)" lang="\1">\s*(\S+)\s*</button>""")
      .findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList()
    assertEquals(listOf("en" to "English", "de" to "Deutsch"), buttons, body)
    assertNotNull(lookupIdIn(body))
    assertTrue(Regex("""<input[^>]*name="website"""").containsMatchIn(body), "the honeypot")
    assertRetry(body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun withTheIntakeOffThePickFragmentShowsTheCountAndPausedButNoForm() = testApplication {
    val t = module("VISITOR_MAIL_ENABLED" to "false")
    install(t)
    t.seed.sent("zq7tag@hiltl.ch", business = Business("node/1", "Hiltl", null, null))
    val body = assertFragment(pick())
    assertTrue("1 person has asked." in body && PAUSED_TEXT in body, body)
    assertFalse("<form" in body || "name=\"email\"" in body, body)
    assertRetry(body)
  }

  @Test
  fun aGermanPostcodeCarriesGermanInTheFormWhileTheUiLanguageIsEnglish() = testApplication {
    val t = module()
    val n2 = OsmRef.parse("N2")!!
    t.placeSource.byId[n2] = OsmPlace("node/2", "Cafe Berlin", null, "zq7tag@cafe-berlin.de", place = "Berlin", postcode = "10115")
    install(t)
    val body = assertFragment(pick(osm = "N2", headers = fragment + ("Sec-Fetch-Site" to "same-origin")))
    assertTrue("name=\"language\" value=\"de\"" in body && "Send the confirmation link" in body, body)
    assertFalse("Which language should we write in?" in body, body)
    assertNotNull(lookupIdIn(body), body)
    assertRetry(body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun theLanguageQuestionKeepsAnExplicitLanguageInItsFormAndPutsItFirst() = testApplication {
    install(module())
    val response = pick(path = "/lookup?lang=de")
    val body = assertFragment(response)
    assertTrue("In welcher Sprache sollen wir schreiben?" in body && "Zurück" !in body, body)
    assertTrue("action=\"/request?lang=de\"" in body, body)
    assertTrue(body.indexOf("value=\"de\" lang=\"de\"") in 0 until body.indexOf("value=\"en\" lang=\"en\""), body)
    // ?lang chosen: Accept-Language was not consulted.
    assertEquals(listOf("X-VG-Fragment"), vary(response))
  }

  @Test
  fun notFoundIsAFragmentWithRetry() = testApplication {
    install(module())
    val body = assertFragment(pick(osm = "R999"))
    assertTrue("Nothing found" in body, body)
    assertRetry(body)
  }

  @Test
  fun everyResolveFailureIsA503FragmentWithTheRetry() {
    val cases = listOf(
      Triple("lock_busy", emptyArray<Pair<String, String>>()) { t: TestModule -> t.placeSource.lockHeld = true },
      Triple("unavailable", emptyArray()) { t: TestModule -> t.placeSource.byIdBehaviour = { throw DiscoveryException("Overpass returned HTTP 500") } },
      Triple("paused", arrayOf("LOOKUP_GLOBAL_PER_HOUR" to "0")) { _: TestModule -> },
    )
    for ((label, env, arrange) in cases) {
      val t = module(*env)
      testApplication {
        install(t)
        arrange(t)
        val body = assertFragment(pick(), HttpStatusCode.ServiceUnavailable)
        assertTrue("We couldn't look up this place just now. Please try again in a few minutes." in body, label)
        assertRetry(body)
        assertFalse("name=\"name\"" in body, "not the landing form: $label")
        assertEquals(0, t.rowCount())
      }
    }
  }

  @Test
  fun anInvalidRefIsA400Fragment() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(pick(osm = "N1<b>"), HttpStatusCode.BadRequest)
    assertTrue("Please pick a suggestion" in body, body)
    assertRetry(body)
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun theHoneypotIsTheNotFoundFragment() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(pick(website = "bot"))
    assertTrue("Nothing found" in body, body)
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun aForeignOriginIsA403Fragment() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(pick(headers = fragment + (HttpHeaders.Origin to "https://evil.example")), HttpStatusCode.Forbidden)
    assertTrue("Not allowed" in body, body)
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun aCrossSiteFetchGetsNoFragmentButA403() = testApplication {
    val t = module()
    install(t)
    for (site in listOf("cross-site", "same-site", "none")) {
      val body = assertFragment(pick(headers = fragment + ("Sec-Fetch-Site" to site)), HttpStatusCode.Forbidden)
      assertTrue("Not allowed" in body, site)
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
    assertEquals(HttpStatusCode.OK, pick(headers = fragment + ("Sec-Fetch-Site" to "same-origin")).status)
    // The check is for fragment mode only: a classic form post is judged by Origin/Referer as before.
    assertEquals(HttpStatusCode.OK, pick(headers = mapOf("Sec-Fetch-Site" to "cross-site")).status)
  }

  @Test
  fun aSubmitWithoutAPickWithTheHeaderIsA400Fragment() = testApplication {
    val t = module()
    install(t)
    for (osm in listOf(null, "")) {
      val body = assertFragment(pick(osm = osm), HttpStatusCode.BadRequest)
      assertTrue("Please pick a suggestion" in body, body)
      assertNull(lookupIdIn(body))
      assertRetry(body)
    }
    assertEquals(0, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun withoutTheHeaderTheResponsesAreFullPagesThatVaryOnIt() = testApplication {
    val t = module()
    install(t)
    val found = pick(headers = emptyMap())
    assertEquals(listOf("no-store"), found.headers.getAll(HttpHeaders.CacheControl))
    assertTrue("Accept-Language" in vary(found) && "X-VG-Fragment" in vary(found), vary(found).toString())
    val body = assertFullPage(found)
    assertTrue("Which language should we write in?" in body && "data-vg-retry" !in body && "Back</a>" in body, body)
    assertTrue(">Back<" in assertFullPage(pick(osm = "R999", headers = emptyMap())).replace(Regex("\\s+"), ""), "the Back link")
    t.placeSource.lockHeld = true
    val failed = pick(headers = emptyMap())
    assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
    val failedPage = assertFullPage(failed)
    assertTrue("Temporarily unavailable" in failedPage && ">Back<" in failedPage.replace(Regex("\\s+"), ""), "the status page")
    assertFalse("name=\"name\"" in failedPage, "not the landing form")
  }

  @Test
  fun aFragmentVariesOnAcceptLanguageWhenItWasConsulted() = testApplication {
    install(module())
    val response = pick(headers = fragment + (HttpHeaders.AcceptLanguage to "de"))
    val body = assertFragment(response)
    assertTrue("In welcher Sprache sollen wir schreiben?" in body, body)
    assertTrue("Accept-Language" in vary(response) && "X-VG-Fragment" in vary(response), vary(response).toString())
  }

  // --- POST /request ---

  private suspend fun ApplicationTestBuilder.pickedId(): String = assertNotNull(lookupIdIn(assertFragment(pick())))

  @Test
  fun aRequestIsTheCheckInboxFragmentAndStoresThePostedLanguage() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(request(pickedId(), language = "de", headers = fragment))
    assertTrue(CHECK_INBOX_TEXT in body, body)
    assertRetry(body)
    assertEquals(1L, t.requestCount())
    assertEquals(0L, t.rowCount(), "no recipient before the confirm")
  }

  @Test
  fun aRepeatedRequestOfTheSameVisitorIsTheSameFragment() = testApplication {
    val t = module()
    install(t)
    val first = assertFragment(request(pickedId(), email = "zq7same@mailbox.ch", headers = fragment))
    val second = assertFragment(request(pickedId(), email = "zq7same@mailbox.ch", headers = fragment))
    assertEquals(first, second)
  }

  @Test
  fun requestQueueFullIsA503Fragment() = testApplication {
    val t = module("VISITOR_MAIL_DAILY_CAP" to "1")
    install(t)
    request(pickedId(), headers = fragment)
    val body = assertFragment(request(pickedId(), headers = fragment), HttpStatusCode.ServiceUnavailable)
    assertTrue("Daily limit reached" in body, body)
  }

  @Test
  fun requestWithTheIntakeOffIsA503PausedFragment() = testApplication {
    val t = module("VISITOR_MAIL_ENABLED" to "false")
    install(t)
    val body = assertFragment(request("A".repeat(22), headers = fragment), HttpStatusCode.ServiceUnavailable)
    assertTrue("Requests paused" in body, body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun requestExpiredIsA400Fragment() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(request("nope", headers = fragment), HttpStatusCode.BadRequest)
    assertTrue("Search expired" in body, body)
    assertRetry(body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun requestWithAnInvalidLanguageOrAddressIsA400FragmentAndDoesNotSpendTheLookup() = testApplication {
    val t = module()
    install(t)
    val id = pickedId()
    // The form comes back with the place, an inline message and the same, unspent lookup id: no re-pick.
    fun assertFormAgain(body: String, message: String) {
      assertTrue("<h1" in body && "Hiltl" in body && "Sihlstrasse 28, Zürich" in body, body)
      assertTrue(Regex("""<p class="alert alert-danger" id="vg-request-error" role="alert">\s*${Regex.escape(message)}""").containsMatchIn(body), body)
      assertTrue("""name="lookup" value="$id"""" in body, body)
      assertTrue("""name="email"""" in body, body)
      assertFalse("zq7tag" in body, "the address is never shown")
    }
    for (language in listOf("fr", null)) {
      val body = assertFragment(request(id, language = language, headers = fragment), HttpStatusCode.BadRequest)
      assertFormAgain(body, "Please choose the language of the e-mail and send the request again.")
      assertTrue(listOf("de", "en").all { Regex("""<button name="language" type="submit"[^>]* value="$it"""").containsMatchIn(body) }, "both language buttons: $body")
    }
    val body = assertFragment(request(id, email = "not-an-address", language = "en", headers = fragment), HttpStatusCode.BadRequest)
    assertFormAgain(body, "We can't use this address: it doesn't look like a valid e-mail address")
    assertTrue("not-an-address" !in body, body)
    assertTrue("""type="hidden" name="language" value="en"""" in body, "the valid language is kept: $body")
    // Without the header the status page stays (no script: the browser's back button keeps the form).
    assertTrue("Check the e-mail address" in request(id, email = "not-an-address").bodyAsText())
    assertEquals(0L, t.requestCount())
    assertTrue(CHECK_INBOX_TEXT in assertFragment(request(id, language = "en", headers = fragment)))
    assertEquals(1, t.placeSource.findByIdCalls.get())
  }

  @Test
  fun requestHoneypotIsTheCheckInboxFragmentAndStoresNothing() = testApplication {
    val t = module()
    install(t)
    val body = assertFragment(request(pickedId(), website = "bot", headers = fragment))
    assertTrue(CHECK_INBOX_TEXT in body, body)
    assertEquals(0L, t.requestCount())
  }

  @Test
  fun requestFromAForeignOriginOrCrossSiteIsA403FragmentAndDoesNotSpendTheLookup() = testApplication {
    val t = module()
    install(t)
    val id = pickedId()
    for (extra in listOf(HttpHeaders.Origin to "https://evil.example", "Sec-Fetch-Site" to "cross-site")) {
      val body = assertFragment(request(id, headers = fragment + extra), HttpStatusCode.Forbidden)
      assertTrue("Not allowed" in body, extra.first)
    }
    assertEquals(0L, t.requestCount())
    assertTrue(CHECK_INBOX_TEXT in assertFragment(request(id, headers = fragment)))
  }

  @Test
  fun requestWithoutTheHeaderIsTheFullPageVaryingOnIt() = testApplication {
    val t = module()
    install(t)
    val response = request(assertNotNull(lookupIdIn(pick(headers = emptyMap()).bodyAsText())))
    assertTrue(CHECK_INBOX_TEXT in assertFullPage(response))
    assertTrue("Accept-Language" in vary(response), vary(response).toString())
  }

  // --- StatusPages: 429, DB closed, DB busy ---

  @Test
  fun tooManyRequestsIsANoStoreFragmentWithTheHeaderAndTheFullPageWithout() = testApplication {
    install(module(limits = arrayOf("RATE_LIMIT_PER_HOUR" to "1", "LOOKUP_RATE_LIMIT_PER_HOUR" to "1", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100")))
    assertEquals(HttpStatusCode.OK, pick(website = "bot").status)
    assertEquals(HttpStatusCode.OK, request("x", website = "bot").status)
    for (response in listOf(pick(), request("x", website = "bot", headers = fragment))) {
      val body = assertFragment(response, HttpStatusCode.TooManyRequests)
      assertTrue("Too many requests" in body, body)
      assertRetry(body)
    }
    val full = pick(headers = emptyMap())
    assertEquals(HttpStatusCode.TooManyRequests, full.status)
    assertTrue("Too many requests" in assertFullPage(full))
  }

  @Test
  fun aClosedDatabaseIsA503Fragment() = testApplication {
    val t = module()
    install(t)
    startApplication()
    t.db.close()
    val body = assertFragment(pick(), HttpStatusCode.ServiceUnavailable)
    assertTrue("Temporarily unavailable" in body, body)
    val full = pick(headers = emptyMap())
    assertEquals(HttpStatusCode.ServiceUnavailable, full.status)
    assertTrue("Temporarily unavailable" in assertFullPage(full))
  }

  /** Delegates to [delegate]; while [busy], every query fails with SQLITE_BUSY. */
  private class BusyDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    @Volatile var busy = false

    override fun <R> executeQuery(
      identifier: Int?,
      sql: String,
      mapper: (SqlCursor) -> QueryResult<R>,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> =
      if (busy) throw SQLException("database is locked", null, 5) else delegate.executeQuery(identifier, sql, mapper, parameters, binders)
  }

  @Test
  fun aBusyDatabaseIsA503Fragment() = testApplication {
    val t = module()
    val driver = BusyDriver(t.db.driver)
    application {
      module(
        t.config, t.mailer, Database(driver), t.clock, startWorker = false, safeHttp = null, placeSource = t.placeSource,
        scraper = t.scraper, lookupScraper = t.lookupScraper, oidcClient = t.oidc, suggestionSource = t.suggestions,
      )
    }
    startApplication()
    driver.busy = true
    val body = assertFragment(pick(), HttpStatusCode.ServiceUnavailable)
    assertTrue("Temporarily unavailable" in body, body)
    val full = pick(headers = emptyMap())
    assertEquals(HttpStatusCode.ServiceUnavailable, full.status)
    assertTrue("Temporarily unavailable" in assertFullPage(full))
    driver.busy = false
  }

  // --- Hostile data (AC 12) ---

  private fun assertOnlyEscaped(body: String, what: String) {
    assertTrue("&lt;img" in body, "$what: escaped name")
    // The shell's own logo is the one image tag a full page may carry.
    val withoutLogo = body.replace(Regex("""<img alt="" src="/static/img/logo\.svg\?v=[0-9a-f]{10}" width="34" height="34">"""), "")
    assertFalse("<img" in withoutLogo, "$what: raw tag")
    assertFalse("<script" in body, "$what: script")
    assertFalse(Regex("""<[^>]*\son[a-z]+\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(body), "$what: an on*= attribute")
    assertFalse(hostile in body, "$what: unescaped")
  }

  @Test
  fun hostilePlaceDataAppearsOnlyEscapedInTheFragmentAndTheRequestPage() = testApplication {
    val t = module()
    install(t)
    val place = OsmPlace(
      "node/1", "Hiltl $hostile", "https://hiltl.ch/$hostile", "zq7tag@hiltl.ch", street = "Strasse $hostile", place = "Zürich $hostile",
    )
    t.placeSource.byId[n1] = place
    val fragmentBody = assertFragment(pick())
    assertTrue("Hiltl" in fragmentBody, fragmentBody)
    assertOnlyEscaped(fragmentBody, "fragment")
    val language = pick(headers = emptyMap())
    assertEquals(HttpStatusCode.OK, language.status)
    val page = assertFullPage(language)
    assertTrue("Which language should we write in?" in page, page)
    assertOnlyEscaped(page, "language page")
  }

  @Test
  fun theFragmentBuildersUseNoUnsafeBlock() {
    for (path in listOf("Fragment.kt", "Lookup.kt", "RequestConfirm.kt", "Templating.kt")) {
      val source = File("src/main/kotlin/com/plantplate/plugins/$path").readText()
      assertFalse(Regex("""\bunsafe\s*\{""").containsMatchIn(source), path)
    }
  }
}
