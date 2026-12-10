package com.vegangastro.plugins

import com.vegangastro.support.CookieJar
import com.vegangastro.support.TestModule
import com.vegangastro.support.csrfOf
import com.vegangastro.support.getWith
import com.vegangastro.support.install
import com.vegangastro.support.postWith
import com.vegangastro.support.submit
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    TestModule("RATE_LIMIT_PER_HOUR" to "100", *overrides).also { modules += it }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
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

  /** The visible text: without tags and without the other language's mail preview (`<details>`). */
  private fun text(body: String): String =
    body.replace(Regex("<details\\b.*?</details>", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("<[^>]*>"), " ")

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
          suspend fun post(address: String, extra: Map<String, String> = emptyMap()) =
            submit(address, headers = headers + extra, path = "/submit$query")
          val id = "$how $lang"
          for (path in listOf("/", "/impressum", "/privacy")) assertOnly(lang, get(path), "$id $path")
          val queued = post("$lang-$how@restaurant.ch")
          assertTrue(QUEUED_PAGES.getValue(lang) in queued.bodyAsText(), "$id queued")
          assertOnly(lang, queued, "$id queued")
          assertOnly(lang, post("$lang-$how@restaurant.ch"), "$id already contacted")
          assertOnly(lang, post("not-an-address").also { assertEquals(HttpStatusCode.BadRequest, it.status) }, "$id invalid")
          val forbidden = post("x@restaurant.ch", mapOf(HttpHeaders.Origin to "https://evil.ch"))
          assertEquals(HttpStatusCode.Forbidden, forbidden.status)
          assertOnly(lang, forbidden, "$id forbidden")
        }
      }
    }
  }

  @Test
  fun queueFullPageIsInOneLanguage() {
    val t = module("DAILY_QUEUE_CAP" to "1")
    testApplication {
      install(t)
      submit("a@restaurant.ch")
      for (lang in listOf("de", "en")) {
        val full = submit("b@restaurant.ch", path = "/submit?lang=$lang")
        assertEquals(HttpStatusCode.ServiceUnavailable, full.status)
        assertOnly(lang, full, "queue full $lang")
      }
    }
  }

  @Test
  fun errorPagesFromStatusPagesFollowTheLanguage() {
    val limited = module("RATE_LIMIT_PER_HOUR" to "1")
    testApplication {
      install(limited)
      submit("a@restaurant.ch", website = "bot")
      val tooMany = submit("a@restaurant.ch", website = "bot", path = "/submit?lang=de")
      assertEquals(HttpStatusCode.TooManyRequests, tooMany.status)
      assertOnly("de", tooMany, "429 de")
      val tooManyEn = submit("a@restaurant.ch", website = "bot")
      assertOnly("en", tooManyEn, "429 en")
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
      // A POST result switches on the landing page (GET /submit does not exist).
      val queued = submit("a@restaurant.ch", path = "/submit?lang=de").bodyAsText()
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
      assertTrue("action=\"/submit?lang=de\"" in explicit)
      assertTrue("<a href=\"/?lang=de\" class=\"navbar-brand\"" in explicit)
      assertTrue("href=\"/impressum?lang=de\"" in explicit && "href=\"/privacy?lang=de\"" in explicit)
      assertTrue("<option value=\"de\" selected=\"selected\">Deutsch</option>" in explicit, "mail language preselected")
      assertTrue("Die E-Mail auf Englisch anzeigen" in explicit && "Eine Idee für Ihre Speisekarte" in text(explicit))

      val result = submit("a@restaurant.ch", "en", path = "/submit?lang=de").bodyAsText()
      assertTrue("Die Anfrage ist vorgemerkt" in result && "href=\"/?lang=de\"" in result)
      assertEquals("en", t.repo.findByAddress("a@restaurant.ch")!!.language, "UI and mail language are independent")

      val header = client.get("/") { header(HttpHeaders.AcceptLanguage, "de") }.bodyAsText()
      assertTrue("<html lang=\"de\">" in header)
      assertTrue("action=\"/submit\"" in header && "<a href=\"/\" class=\"navbar-brand\"" in header)
      assertTrue("href=\"/impressum\"" in header && "href=\"/privacy\"" in header)
      val headerResult = submit("b@restaurant.ch", headers = mapOf(HttpHeaders.AcceptLanguage to "de")).bodyAsText()
      assertTrue("Die Anfrage ist vorgemerkt" in headerResult && "<a href=\"/\" class=\"btn" in headerResult)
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
    val QUEUED_PAGES = mapOf("de" to "Die Anfrage ist vorgemerkt", "en" to "The request is queued")
  }
}
