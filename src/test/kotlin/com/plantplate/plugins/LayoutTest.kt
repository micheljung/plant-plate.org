package com.plantplate.plugins

import com.plantplate.support.approve
import com.plantplate.discovery.Country
import com.plantplate.discovery.OsmPlace
import com.plantplate.support.submitUpload
import com.plantplate.support.CookieJar
import com.plantplate.support.TestModule
import com.plantplate.support.csrfOf
import com.plantplate.support.getWith
import com.plantplate.support.install
import com.plantplate.support.postWith
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.lookup
import com.plantplate.support.pickForLanguage
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every page type renders through the shared `page()` shell (`Layout.kt`): the same-origin
 * stylesheets (public pages three with `fonts.css`, admin pages, through `adminPage`, the first two),
 * the navbar with the brand mark, the main nav on public pages only, the container, the legal footer,
 * the admin nav exactly on the admin pages with a session.
 *
 * With `VG_PAGE_DUMP_DIR` set, each body is also written to `<dir>/<page-id>.html` for screenshots.
 */
class LayoutTest {
  private val modules = mutableListOf<TestModule>()

  private fun module(vararg overrides: Pair<String, String>): TestModule = TestModule(*overrides).also { modules += it }

  @AfterTest
  fun tearDown() = modules.forEach { it.close() }

  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  private val linkTag = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
  private val ownStylesheet = Regex("\\bhref=\"(/static/[^\"/][^\"]*)\"")
  private val brand = Regex(
    "<a\\b[^>]*\\bhref=\"/(\\?lang=(de|en))?\"[^>]*\\bclass=\"[^\"]*\\bvg-brand\\b[^\"]*\"[^>]*>" +
      "<img\\b(?=[^>]*\\bsrc=\"/static/img/logo\\.svg\\?v=[0-9a-f]{10}\")(?=[^>]*\\balt=\"\")[^>]*>" +
      "plant-plate<span class=\"vg-brand-tld\">\\.org</span></a>",
  )
  private val mainNav = Regex("<ul class=\"vg-mainnav\">(.*?)</ul>", RegexOption.DOT_MATCHES_ALL)

  /** Strings that tests assert are absent from whole pages; the shell must never contain them (compared in lower case). */
  private val neverInShell = listOf("/tips/", "estaurant", "null", "@", "<script", "url(", "@import", "vegan")

  private enum class Nav { Public, AdminWithNav, AdminWithoutNav }

  private fun dump(id: String, body: String) {
    val dir = System.getenv("VG_PAGE_DUMP_DIR")?.takeIf { it.isNotBlank() } ?: return
    File(dir).apply { mkdirs() }.resolve("$id.html").writeText(body)
  }

  /** [extra] lists the further `/static` stylesheets the page links (the landing page with the hero map). */
  private suspend fun check(id: String, response: HttpResponse, status: HttpStatusCode, nav: Nav, extra: List<String> = emptyList()) {
    assertEquals(status, response.status, id)
    val body = response.bodyAsText()
    dump(if (nav == Nav.Public) id else "admin-$id", body)

    val public = nav == Nav.Public
    val links = linkTag.findAll(body).map { it.value }.toList()
    assertEquals((if (public) 3 else 2) + extra.size, links.size, "$id: $links")
    val hrefs = links.map { link ->
      assertTrue("rel=\"stylesheet\"" in link, "$id: $link")
      assertFalse("href=\"//" in link || "href=\"http" in link.lowercase(), "$id: $link")
      assertNotNull(ownStylesheet.find(link), "$id: $link").groupValues[1]
    }
    val stylesheets = listOf("css/bootstrap.min.css", "css/app.css") + (if (public) listOf("css/fonts.css") else emptyList()) + extra
    assertEquals(stylesheets.map { StaticAssets.url(it) }.toSet(), hrefs.toSet(), id)

    assertTrue("class=\"navbar" in body, id)
    // The landing page is wide: its sections bring their own containers.
    if (id.startsWith("landing")) {
      assertTrue("<main class=\"pb-5\"" in body, id)
    } else {
      assertTrue("<main class=\"container" in body, id)
    }
    val navSlice = body.substringAfter("<nav").substringBefore("</nav>")
    val brandLink = assertNotNull(brand.find(navSlice), "$id: brand")
    // The main nav: public pages only, a list inside the one navbar, carrying an explicit language like the brand.
    assertFalse("<nav" in navSlice, "$id: no nav nested in the navbar")
    if (public) {
      val q = brandLink.groupValues[1]
      val navLinks = Regex("href=\"([^\"]*)\"").findAll(assertNotNull(mainNav.find(navSlice), "$id: main nav").groupValues[1])
        .map { it.groupValues[1] }.toList()
      assertEquals(listOf("/$q#how", "/$q#numbers", "/catalogue$q", "/$q#businesses"), navLinks, id)
    } else {
      assertFalse("vg-mainnav" in body, "$id: no main nav on admin pages")
    }
    val footer = body.substringAfter("<footer>", "").substringBefore("</footer>")
    assertTrue(Regex("href=\"/impressum(\\?lang=(de|en))?\"").containsMatchIn(footer) && "href=\"/privacy" in footer, "$id: footer")
    // The language switcher: one link per language, the current one active.
    assertEquals(2, Regex("<a\\b[^>]*\\bhreflang=\"(de|en)\"").findAll(navSlice).count(), "$id: switcher")
    assertEquals(1, Regex("<a\\b[^>]*\\bclass=\"btn btn-secondary active\"").findAll(navSlice).count(), "$id: active language")
    // The CSRF token in the admin nav is random; only the shell's own text is checked. On the tips
    // pages, and only there, the switcher links to the other tips page.
    var shell = navSlice.replace(Regex("name=\"csrf\" value=\"[^\"]*\""), "") + footer
    if (id.startsWith("tips-")) shell = shell.replace(Regex("href=\"/tips/(de|en)\""), "")
    for (text in neverInShell) assertFalse(text in shell.lowercase(), "$id: shell contains $text")

    val withNav = nav == Nav.AdminWithNav
    assertEquals(withNav, "action=\"/admin/logout\"" in body, "$id: logout form")
    assertEquals(withNav, "name=\"csrf\"" in body, "$id: csrf field")
  }

  @Test
  fun publicPagesUseTheSharedLayout() {
    val t = module("DAILY_QUEUE_CAP" to "2", "RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100")
    t.seedPick("N1", address = "a@restaurant.ch")
    t.seedPick("N2", address = "b@restaurant.ch", name = "Hiltl Zwei")
    testApplication {
      install(t)
      check("landing", client.get("/"), HttpStatusCode.OK, Nav.Public)
      check("landing-de", client.get("/?lang=de"), HttpStatusCode.OK, Nav.Public)
      check("landing-en", client.get("/?lang=en"), HttpStatusCode.OK, Nav.Public)
      check("lookup-no-pick", lookup(osm = null), HttpStatusCode.BadRequest, Nav.Public)
      check("lookup-invalid", lookup(osm = "x"), HttpStatusCode.BadRequest, Nav.Public)
      check("lookup-forbidden", lookup(osm = "N1", headers = mapOf("Origin" to "https://evil.ch")), HttpStatusCode.Forbidden, Nav.Public)
      check("lookup-not-found", lookup(osm = "N9"), HttpStatusCode.OK, Nav.Public)
      val firstId = pickForLanguage("N1")
      check("lookup-request-form", lookup(osm = "N1"), HttpStatusCode.OK, Nav.Public)
      val second = pickForLanguage("N1")
      val third = pickForLanguage("N2")
      check("request-expired", request("nope"), HttpStatusCode.BadRequest, Nav.Public)
      check("request-forbidden", request(firstId, headers = mapOf("Origin" to "https://evil.ch")), HttpStatusCode.Forbidden, Nav.Public)
      check("request-check-inbox", request(firstId), HttpStatusCode.OK, Nav.Public)
      val firstToken = assertNotNull(t.lastConfirmToken())
      check("confirm-page", client.get("/request/confirm/$firstToken"), HttpStatusCode.OK, Nav.Public)
      check("confirm-invalid", client.get("/request/confirm/" + "A".repeat(22)), HttpStatusCode.NotFound, Nav.Public)
      check("confirm-forbidden", confirmRequest(firstToken, headers = mapOf("Origin" to "https://evil.ch")), HttpStatusCode.Forbidden, Nav.Public)
      check("confirmed", confirmRequest(firstToken), HttpStatusCode.OK, Nav.Public)
      check("confirmed-again", confirmRequest(firstToken), HttpStatusCode.OK, Nav.Public)
      request(second)
      confirmRequest(assertNotNull(t.lastConfirmToken()))
      request(third)
      val thirdToken = assertNotNull(t.lastConfirmToken())
      check("confirm-queue-full", confirmRequest(thirdToken), HttpStatusCode.ServiceUnavailable, Nav.Public)
      // The next UTC day has room again; the link is still valid.
      t.clock.now = java.time.Instant.parse("2026-12-09T00:00:01Z")
      assertEquals(HttpStatusCode.OK, confirmRequest(thirdToken).status)
      t.placeSource.lockHeld = true
      check("lookup-unavailable", lookup(osm = "N1"), HttpStatusCode.ServiceUnavailable, Nav.Public)
      // The upload pages (the first confirmed row, mailed): form, invalid form, thanks, neutral, forbidden.
      val row = assertNotNull(t.repo.findByAddress("a@restaurant.ch"))
      val firstMail = t.outbox.restaurantMails(row.id).first().id
      assertTrue(t.outbox.claim(firstMail) && t.outbox.markSent(firstMail))
      val upload = "/upload/${row.upload_token}"
      suspend fun uploadPost(vararg fields: Pair<String, String>, origin: String? = null) =
        client.submitUpload(upload, fields.toList()) { origin?.let { header(HttpHeaders.Origin, it) } }
      check("upload-form", client.get(upload), HttpStatusCode.OK, Nav.Public)
      check("upload-invalid", uploadPost("menu_url" to "javascript:x"), HttpStatusCode.BadRequest, Nav.Public)
      check("upload-forbidden", uploadPost("offer_confirmed" to "yes", origin = "null"), HttpStatusCode.Forbidden, Nav.Public)
      check("upload-thanks", uploadPost("offer_confirmed" to "yes", "menu_url" to "https://a.example/menu"), HttpStatusCode.OK, Nav.Public)
      check("upload-pending", client.get(upload), HttpStatusCode.OK, Nav.Public)
      check("upload-neutral", client.get("/upload/bogus"), HttpStatusCode.OK, Nav.Public)
      // The public lists, each with a row: the submission approved, the second row mailed 30 days ago.
      assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
      t.seed.send("b@restaurant.ch")
      t.clock.advance(java.time.Duration.ofDays(30))
      check("catalogue", client.get("/catalogue"), HttpStatusCode.OK, Nav.Public)
      check("no-reaction", client.get("/no-reaction"), HttpStatusCode.OK, Nav.Public)
      check("catalogue-empty-page", client.get("/catalogue?page=3"), HttpStatusCode.OK, Nav.Public)
      check("tips-de", client.get("/tips/de"), HttpStatusCode.OK, Nav.Public)
      check("tips-en", client.get("/tips/en"), HttpStatusCode.OK, Nav.Public)
      check("impressum", client.get("/impressum"), HttpStatusCode.OK, Nav.Public)
      check("privacy", client.get("/privacy"), HttpStatusCode.OK, Nav.Public)
    }
  }

  /**
   * With `TILES_BASE_URL` the landing page alone adds the map stylesheet (before `app.css`, so the app's
   * rules win); every other public page keeps the three stylesheets.
   */
  @Test
  fun mapStylesheetOnlyOnTheLandingPageWithTiles() {
    val t = module("TILES_BASE_URL" to "https://tiles.example.org/plant-plate")
    testApplication {
      install(t)
      val map = listOf("vendor/maplibre-gl.css")
      for (path in listOf("/", "/?lang=de", "/?lang=en")) {
        val response = client.get(path)
        check("landing-map${path.substringAfter("=", "").let { if (it.isEmpty()) "" else "-$it" }}", response, HttpStatusCode.OK, Nav.Public, extra = map)
        val body = response.bodyAsText()
        assertTrue(body.indexOf(StaticAssets.url("vendor/maplibre-gl.css")) < body.indexOf(StaticAssets.url("css/app.css")), path)
      }
      for ((id, path) in listOf("catalogue-map" to "/catalogue", "no-reaction-map" to "/no-reaction", "impressum-map" to "/impressum", "privacy-map" to "/privacy", "tips-en-map" to "/tips/en")) {
        check(id, client.get(path), HttpStatusCode.OK, Nav.Public)
      }
    }
  }

  @Test
  fun tooManyRequestsPageUsesTheSharedLayout() {
    val t = module("RATE_LIMIT_PER_HOUR" to "1")
    testApplication {
      install(t)
      request("nope", website = "bot")
      check("too-many-requests", request("nope", website = "bot"), HttpStatusCode.TooManyRequests, Nav.Public)
    }
  }

  @Test
  fun unavailablePageUsesTheSharedLayout() {
    val t = module()
    testApplication {
      install(t)
      startApplication()
      t.db.close()
      check("unavailable", client.get("/"), HttpStatusCode.ServiceUnavailable, Nav.Public)
    }
  }

  @Test
  fun adminPagesUseTheSharedLayoutAndTheAdminNavOnlyWithASession() {
    val t = module(*adminEnv)
    testApplication {
      install(t)
      val client = createClient { followRedirects = false }
      val jar = CookieJar()
      client.getWith(jar, "/admin/login")
      client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
      val dashboard = client.getWith(jar, "/admin")
      val csrf = csrfOf(dashboard.bodyAsText())
      suspend fun post(path: String, vararg fields: Pair<String, String>) = client.postWith(jar, path, csrf, fields = fields.toList())

      val jobId = t.discoveryRepo.insertJob(Country.CH, "Bern", null)
      val one = t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/1", "One", "https://one.ch/", null), "info@one.ch", "de", looksSafe = true, scraped = true)!!
      val two = t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/2", "Two", "https://two.ch/", null), "info@two.ch", "de", looksSafe = true, scraped = true)!!
      val three = t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/3", "Three", "https://three.ch/", null), null, "de", looksSafe = false, scraped = true)!!
      val four = t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/4", "Four", "https://four.ch/", null), "chef@gmail.com", "de", looksSafe = false, scraped = true)!!

      val business = t.sentBusiness("owner@business.ch", "Business")
      assertTrue(t.submissions.submit(business.upload_token, "https://business.ch/menu", "note"))
      val submission = t.submissions.listPending(1).single().id

      check("dashboard", client.getWith(jar, "/admin"), HttpStatusCode.OK, Nav.AdminWithNav)
      check("listings", client.getWith(jar, "/admin/listings?q=Bus"), HttpStatusCode.OK, Nav.AdminWithNav)
      post("/admin/submissions/$submission/approve", "revision" to "0")
      check("submission-not-pending", post("/admin/submissions/$submission/reject", "revision" to "0"), HttpStatusCode.Conflict, Nav.AdminWithNav)
      check("job", client.getWith(jar, "/admin/jobs/$jobId"), HttpStatusCode.OK, Nav.AdminWithNav)
      check("invalid-search", post("/admin/jobs", "country" to "FR", "city" to "Bern"), HttpStatusCode.BadRequest, Nav.AdminWithNav)
      check("not-found", client.getWith(jar, "/admin/jobs/999"), HttpStatusCode.NotFound, Nav.AdminWithNav)
      check("approve-result", post("/admin/candidates/$one/approve"), HttpStatusCode.OK, Nav.AdminWithNav)
      check("bulk-result", post("/admin/jobs/$jobId/approve-safe", "id" to two.toString()), HttpStatusCode.OK, Nav.AdminWithNav)
      check("no-address", post("/admin/candidates/$three/approve"), HttpStatusCode.BadRequest, Nav.AdminWithNav)
      check("invalid-edit", post("/admin/candidates/$three/edit", "address" to "x", "language" to "de"), HttpStatusCode.BadRequest, Nav.AdminWithNav)
      post("/admin/candidates/$four/ignore")
      check("not-pending", post("/admin/candidates/$four/edit", "address" to "info@four.ch", "language" to "de"), HttpStatusCode.Conflict, Nav.AdminWithNav)

      check("forbidden", client.postWith(jar, "/admin/logout", csrf = null), HttpStatusCode.Forbidden, Nav.AdminWithoutNav)
      check("logged-out", client.postWith(jar, "/admin/logout", csrf), HttpStatusCode.OK, Nav.AdminWithoutNav)

      val failed = CookieJar()
      client.getWith(failed, "/admin/login")
      check(
        "login-failed",
        client.getWith(failed, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}-tampered"),
        HttpStatusCode.BadRequest,
        Nav.AdminWithoutNav,
      )
      t.oidc.groups = listOf("other-group")
      val outsider = CookieJar()
      client.getWith(outsider, "/admin/login")
      check(
        "not-in-group",
        client.getWith(outsider, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}"),
        HttpStatusCode.Forbidden,
        Nav.AdminWithoutNav,
      )
      t.oidc.beginFailure = IOException("unreachable")
      check("provider-unavailable", client.get("/admin/login"), HttpStatusCode.BadGateway, Nav.AdminWithoutNav)
    }
  }
}
