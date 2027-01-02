package com.plantplate.plugins

import com.plantplate.support.CookieJar
import com.plantplate.support.TestModule
import com.plantplate.support.csrfOf
import com.plantplate.support.getWith
import com.plantplate.support.install
import com.plantplate.support.postWith
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every page is in one UI language: `?lang=` beats `Accept-Language`, which beats the English
 * default. The nav switcher links to the same page; an explicit choice is carried on to links,
 * form actions and redirects, a header-only one is not.
 */
class UiLanguageTest {
  private val modules = mutableListOf<TestModule>()

  private fun module(vararg overrides: Pair<String, String>): TestModule =
    TestModule(
      "RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_RATE_LIMIT_PER_HOUR" to "100",
      "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100",
      *overrides,
    ).also { modules += it }

  /** Makes the lookup find one place whose OSM tag address is [address]. */
  /** `N1` picks a place tagged with [address], without a language signal (the language question). */
  private fun TestModule.finds(address: String) {
    seedPick(address = address)
  }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  /** Words only the other language's UI text uses. */
  private val germanWords = listOf(
    "Bitte", "Danke", "Zurück", "Datenschutz", "Impressum", "Sprache", "Vorschau", "Anfrage", "Adresse", " und ", "wird",
    "nicht", "Suche", "Freigabe", "Abmelden", "Angemeldet", "Daten von",
  )
  private val englishWords = listOf(
    "Please", "Thank", "Back", "Privacy", "Legal notice", "Language", "Preview", "request", " the ", " and ", "Submit",
    "Search", "Approv", "Log out", "Logged in", "Data by",
  )

  /**
   * The visible text: without tags, without the other language's mail preview (`<details>`) and without
   * the preview's `{{…}}` placeholder names (fixed German identifiers, not UI text).
   */
  private fun text(body: String): String =
    body.replace(Regex("<details\\b.*?</details>", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("<[^>]*>"), " ")
      .replace(Regex("\\{\\{[^}]*}}"), " ")

  private suspend fun assertOnly(lang: String, response: HttpResponse, id: String) {
    val body = response.bodyAsText()
    assertTrue("<html lang=\"$lang\">" in body, "$id: <html lang>")
    val text = text(body)
    for (word in if (lang == "en") germanWords else englishWords) assertFalse(word in text, "$id ($lang) contains \"$word\"")
    assertNull(response.headers[HttpHeaders.SetCookie], id)
  }

  private fun nav(body: String) = body.substringAfter("<nav").substringBefore("</nav>")

  private fun switchHrefs(body: String): Map<String, String> =
    Regex("<a href=\"([^\"]*)\"[^>]*hreflang=\"(de|en)\"").findAll(nav(body)).associate { it.groupValues[2] to it.groupValues[1] }

  private fun activeLang(body: String): String? =
    Regex("<a [^>]*class=\"btn btn-secondary active\"[^>]*hreflang=\"(de|en)\"").find(nav(body))?.groupValues?.get(1)

  @Test
  fun resolutionQueryBeatsHeaderBeatsDefault() {
    val t = module()
    testApplication {
      install(t)
      suspend fun lang(path: String, acceptLanguage: String? = null): String {
        val body = client.get(path) { acceptLanguage?.let { header(HttpHeaders.AcceptLanguage, it) } }.bodyAsText()
        return Regex("<html lang=\"(\\w+)\">").find(body)!!.groupValues[1]
      }
      assertEquals("en", lang("/"))
      assertEquals("de", lang("/", "de-CH"))
      assertEquals("de", lang("/", "fr-CH, fr;q=0.9, de;q=0.8, en;q=0.7"))
      assertEquals("en", lang("/", "de;q=0.3, en;q=0.6"))
      assertEquals("en", lang("/", "fr, it"))
      assertEquals("en", lang("/?lang=en", "de"))
      assertEquals("de", lang("/?lang=de", "en"))
      assertEquals("de", lang("/?lang=fr", "de"), "an unsupported ?lang is ignored")
      assertEquals("en", lang("/?lang=DE"))
    }
  }

  @Test
  fun varyOnlyWhenTheHeaderDecides() {
    val t = module()
    testApplication {
      install(t)
      assertEquals(HttpHeaders.AcceptLanguage, client.get("/").headers[HttpHeaders.Vary])
      assertEquals(HttpHeaders.AcceptLanguage, client.get("/privacy") { header(HttpHeaders.AcceptLanguage, "de") }.headers[HttpHeaders.Vary])
      assertNull(client.get("/?lang=de").headers[HttpHeaders.Vary])
      assertNull(client.get("/tips/de").headers[HttpHeaders.Vary], "the tips pages have a fixed language")
    }
  }

  @Test
  fun everyPublicPageIsInOneLanguage() {
    val t = module()
    testApplication {
      install(t)
      for (lang in listOf("de", "en")) {
        for ((how, query, headers) in listOf(
          Triple("query", "?lang=$lang", emptyMap()),
          Triple("header", "", mapOf(HttpHeaders.AcceptLanguage to "$lang-CH")),
        )) {
          suspend fun get(path: String) = client.get(path + query) { headers.forEach { (k, v) -> header(k, v) } }
          suspend fun search(extra: Map<String, String> = emptyMap(), osm: String? = "N1") =
            lookup(osm = osm, headers = headers + extra, path = "/lookup$query")
          suspend fun requestIn(id: String?, extra: Map<String, String> = emptyMap()) =
            request(id, headers = headers + extra, path = "/request$query")
          suspend fun confirmIn(extra: Map<String, String> = emptyMap()) =
            confirmRequest(assertNotNull(t.lastConfirmToken()), headers = headers + extra, query = query)
          val id = "$how $lang"
          for (path in listOf("/", "/impressum", "/privacy", "/catalogue", "/no-reaction")) assertOnly(lang, get(path), "$id $path")
          t.finds("$lang-$how@restaurant.ch")
          val matches = search()
          assertOnly(lang, matches, "$id matches")
          val lookupId = assertNotNull(lookupIdIn(matches.bodyAsText()))
          val requested = requestIn(lookupId)
          assertTrue(CHECK_INBOX_PAGES.getValue(lang) in requested.bodyAsText(), "$id requested")
          assertOnly(lang, requested, "$id requested")
          assertOnly(lang, requestIn(lookupId).also { assertEquals(HttpStatusCode.BadRequest, it.status) }, "$id expired")
          assertOnly(lang, get("/request/confirm/${assertNotNull(t.lastConfirmToken())}"), "$id confirm page")
          val confirmed = confirmIn()
          assertTrue(CONFIRMED_PAGES.getValue(lang) in confirmed.bodyAsText(), "$id confirmed")
          assertOnly(lang, confirmed, "$id confirmed")
          assertOnly(lang, get("/request/confirm/" + "A".repeat(22)).also { assertEquals(HttpStatusCode.NotFound, it.status) }, "$id invalid link")
          val again = assertNotNull(lookupIdIn(search().bodyAsText()))
          assertOnly(lang, requestIn(again, mapOf(HttpHeaders.Origin to "https://evil.ch")), "$id request forbidden")
          assertOnly(lang, requestIn(again), "$id requested again")
          assertOnly(lang, search(osm = null).also { assertEquals(HttpStatusCode.BadRequest, it.status) }, "$id no pick")
          assertOnly(lang, search(osm = "x").also { assertEquals(HttpStatusCode.BadRequest, it.status) }, "$id invalid")
          val forbidden = search(mapOf(HttpHeaders.Origin to "https://evil.ch"))
          assertEquals(HttpStatusCode.Forbidden, forbidden.status)
          assertOnly(lang, forbidden, "$id forbidden")
          assertOnly(lang, confirmIn(mapOf(HttpHeaders.Origin to "https://evil.ch")), "$id confirm forbidden")
        }
      }
    }
  }

  @Test
  fun queueFullPageIsInOneLanguage() {
    val t = module("DAILY_QUEUE_CAP" to "1")
    testApplication {
      install(t)
      t.finds("a@restaurant.ch")
      request(assertNotNull(lookupIdIn(lookup(osm = "N1").bodyAsText())))
      val first = assertNotNull(t.lastConfirmToken())
      t.finds("b@restaurant.ch")
      val others = listOf("de", "en").associateWith {
        request(assertNotNull(lookupIdIn(lookup(osm = "N1").bodyAsText())))
        assertNotNull(t.lastConfirmToken())
      }
      confirmRequest(first)
      for (lang in listOf("de", "en")) {
        val atConfirm = confirmRequest(others.getValue(lang), query = "?lang=$lang")
        assertEquals(HttpStatusCode.ServiceUnavailable, atConfirm.status)
        assertOnly(lang, atConfirm, "queue full at confirm $lang")
      }
    }
  }

  @Test
  fun errorPagesFromStatusPagesFollowTheLanguage() {
    val limited = module("RATE_LIMIT_PER_HOUR" to "1", "LOOKUP_RATE_LIMIT_PER_HOUR" to "1")
    testApplication {
      install(limited)
      request(null, website = "bot")
      val tooMany = request(null, website = "bot", path = "/request?lang=de", language = "en")
      assertEquals(HttpStatusCode.TooManyRequests, tooMany.status)
      assertOnly("de", tooMany, "429 de")
      val tooManyEn = request(null, website = "bot")
      assertOnly("en", tooManyEn, "429 en")
      lookup(osm = "N1", website = "bot")
      val lookupTooMany = lookup(osm = "N1", website = "bot", path = "/lookup?lang=de")
      assertEquals(HttpStatusCode.TooManyRequests, lookupTooMany.status)
      assertOnly("de", lookupTooMany, "lookup 429 de")
    }
    val closed = module()
    testApplication {
      install(closed)
      startApplication()
      closed.db.close()
      val de = client.get("/") { header(HttpHeaders.AcceptLanguage, "de") }
      assertEquals(HttpStatusCode.ServiceUnavailable, de.status)
      assertOnly("de", de, "503 de")
      assertOnly("en", client.get("/?lang=en"), "503 en")
    }
  }

  @Test
  fun switcherLinksToTheSamePageOrTheStartPage() {
    val t = module()
    testApplication {
      install(t)
      val landing = client.get("/").bodyAsText()
      assertEquals(mapOf("de" to "?lang=de", "en" to "?lang=en"), switchHrefs(landing))
      assertEquals("en", activeLang(landing))
      val privacy = client.get("/privacy?lang=de").bodyAsText()
      assertEquals(mapOf("de" to "?lang=de", "en" to "?lang=en"), switchHrefs(privacy))
      assertEquals("de", activeLang(privacy))
      assertTrue(Regex("<a href=\"\\?lang=de\"[^>]*lang=\"de\"[^>]*>DE</a>").containsMatchIn(nav(privacy)))
      // A POST result switches on the landing page (GET /lookup and /request do not exist).
      t.finds("a@restaurant.ch")
      val matches = lookup(osm = "N1", path = "/lookup?lang=de").bodyAsText()
      assertEquals(mapOf("de" to "/?lang=de", "en" to "/?lang=en"), switchHrefs(matches))
      val queued = request(assertNotNull(lookupIdIn(matches)), path = "/request?lang=de", language = "en").bodyAsText()
      assertEquals(mapOf("de" to "/?lang=de", "en" to "/?lang=en"), switchHrefs(queued))
      for (path in switchHrefs(landing).values + switchHrefs(queued).values) {
        assertEquals(HttpStatusCode.OK, client.get(if (path.startsWith("?")) "/$path" else path).status, path)
      }
    }
  }

  @Test
  fun anExplicitChoiceIsCarriedOnAndAHeaderChoiceIsNot() {
    val t = module()
    testApplication {
      install(t)
      val explicit = client.get("/?lang=de").bodyAsText()
      assertTrue("action=\"/lookup?lang=de\"" in explicit)
      assertTrue("<a href=\"/?lang=de\" class=\"navbar-brand vg-brand\"" in explicit)
      assertTrue("href=\"/impressum?lang=de\"" in explicit && "href=\"/privacy?lang=de\"" in explicit)
      assertTrue("Die E-Mail auf Englisch anzeigen" in explicit && "Ein pflanzliches Gericht für meinen Besuch?" in text(explicit))

      t.finds("a@restaurant.ch")
      val explicitMatches = lookup(osm = "N1", path = "/lookup?lang=de").bodyAsText()
      assertTrue("action=\"/request?lang=de\"" in explicitMatches)
      val buttons = Regex("""<button name="language" type="submit"[^>]*value="(de|en)"""").findAll(explicitMatches).map { it.groupValues[1] }.toList()
      assertEquals(listOf("de", "en"), buttons, "the UI language first")
      request(assertNotNull(lookupIdIn(explicitMatches)), path = "/request?lang=de", language = "en")
      val result = confirmRequest(assertNotNull(t.lastConfirmToken()), query = "?lang=de").bodyAsText()
      assertTrue("Danke, deine Anfrage ist bestätigt!" in result && "href=\"/?lang=de\"" in result)
      assertEquals("en", t.repo.findByAddress("a@restaurant.ch")!!.language, "UI and mail language are independent")

      val header = client.get("/") { header(HttpHeaders.AcceptLanguage, "de") }.bodyAsText()
      assertTrue("<html lang=\"de\">" in header)
      assertTrue("action=\"/lookup\"" in header && "<a href=\"/\" class=\"navbar-brand vg-brand\"" in header)
      assertTrue("href=\"/impressum\"" in header && "href=\"/privacy\"" in header)
      t.finds("b@restaurant.ch")
      val headerMatches = lookup(osm = "N1", headers = mapOf(HttpHeaders.AcceptLanguage to "de")).bodyAsText()
      assertTrue("action=\"/request\"" in headerMatches)
      val headerResult = request(assertNotNull(lookupIdIn(headerMatches)), headers = mapOf(HttpHeaders.AcceptLanguage to "de")).bodyAsText()
      assertTrue("Bitte prüfe dein Postfach" in headerResult && "<a href=\"/\" class=\"btn" in headerResult)
    }
  }

  @Test
  fun adminPagesAreLocalizedAndCarryAnExplicitChoice() {
    val t = module(*adminEnv)
    testApplication {
      install(t)
      val client = createClient { followRedirects = false }
      val jar = CookieJar()
      client.getWith(jar, "/admin/login")
      client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
      val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())

      suspend fun HttpClient.getDe(path: String) =
        get(path) {
          header(HttpHeaders.Cookie, jar.header())
          header(HttpHeaders.AcceptLanguage, "de-DE")
        }

      val en = client.getWith(jar, "/admin")
      assertOnly("en", en, "admin en")
      val enBody = en.bodyAsText()
      assertTrue("New search" in enBody && "Log out" in enBody && "action=\"/admin/jobs\"" in enBody)

      val de = client.getDe("/admin")
      assertOnly("de", de, "admin de (header)")
      assertOnly("en", client.getWith(jar, "/admin/listings"), "listings en")
      assertOnly("de", client.getDe("/admin/listings"), "listings de")
      val deBody = de.bodyAsText()
      assertTrue("Neue Suche" in deBody && "Abmelden" in deBody && "Angemeldet als" in deBody)
      assertTrue("action=\"/admin/jobs\"" in deBody && "action=\"/admin/logout\"" in deBody, "a header choice leaves actions clean")

      val explicit = client.getWith(jar, "/admin?lang=de")
      assertOnly("de", explicit, "admin de (query)")
      val explicitBody = explicit.bodyAsText()
      assertTrue("action=\"/admin/jobs?lang=de\"" in explicitBody && "action=\"/admin/logout?lang=de\"" in explicitBody)
      assertEquals(mapOf("de" to "?lang=de", "en" to "?lang=en"), switchHrefs(explicitBody))

      // The redirect after a POST keeps the language; the job page and its forms follow it.
      t.placeSource.places = emptyList()
      val started = client.postWith(jar, "/admin/jobs?lang=de", csrf, fields = listOf("country" to "CH", "city" to "Bern"))
      assertEquals(HttpStatusCode.SeeOther, started.status)
      val location = started.headers[HttpHeaders.Location]!!
      assertTrue(Regex("^/admin/jobs/\\d+\\?lang=de$").matches(location), location)
      val job = client.getWith(jar, location)
      assertOnly("de", job, "job de")
      assertTrue("Wartet" in job.bodyAsText())

      // POST results switch on the dashboard; CSRF and origin checks are unchanged.
      val invalid = client.postWith(jar, "/admin/jobs?lang=de", csrf, fields = listOf("country" to "FR", "city" to "Bern"))
      assertEquals(HttpStatusCode.BadRequest, invalid.status)
      assertOnly("de", invalid, "invalid search de")
      assertEquals(mapOf("de" to "/admin?lang=de", "en" to "/admin?lang=en"), switchHrefs(invalid.bodyAsText()))
      val forbidden = client.postWith(jar, "/admin/jobs?lang=de", csrf = null, fields = listOf("country" to "CH", "city" to "Bern"))
      assertEquals(HttpStatusCode.Forbidden, forbidden.status)
      assertOnly("de", forbidden, "admin forbidden de")

      // Without a session the guard keeps the language on the way to the login.
      val anonymous = client.get("/admin/jobs/1?lang=de")
      assertEquals("/admin/login?lang=de", anonymous.headers[HttpHeaders.Location])
    }
  }

  private companion object {
    val CHECK_INBOX_PAGES = mapOf("de" to "Bitte prüfe dein Postfach", "en" to "Please check your inbox")
    val CONFIRMED_PAGES = mapOf("de" to "Danke, deine Anfrage ist bestätigt!", "en" to "Thank you, your request is confirmed!")
  }
}
