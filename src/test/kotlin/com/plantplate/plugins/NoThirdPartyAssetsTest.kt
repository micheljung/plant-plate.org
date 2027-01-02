package com.plantplate.plugins

import com.plantplate.support.approve
import com.plantplate.discovery.Country
import com.plantplate.discovery.OsmPlace
import com.plantplate.discovery.OsmRef
import com.plantplate.support.submitUpload
import com.plantplate.support.CookieJar
import com.plantplate.support.MAP_SCRIPT_TAGS
import com.plantplate.support.SUGGEST_SCRIPT_TAG
import com.plantplate.support.TestModule
import com.plantplate.support.confirmRequest
import com.plantplate.support.request
import com.plantplate.support.getWith
import com.plantplate.support.install
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * AC 9: no page loads anything from another origin: no script (except the one pinned first-party
 * suggestion script on the landing form, `/` only), no inline handler, no stylesheet link except the app's own
 * `/static/` stylesheets (`rel="stylesheet"`, relative `/static/` href), no CSS import or `url(`, no
 * absolute `src` (relative ones, like the shell's `/static/img/logo.svg`, are fine). Absolute links are allowed only as plain navigation: the OSM copyright
 * page, outgoing candidate and submission websites (marked `nofollow`, admin pages only), the restaurant websites on the
 * lookup's not-found page (`rel="noopener noreferrer"`) and the business websites and menu links on
 * `/catalogue` and `/no-reaction` (`rel="nofollow noopener noreferrer"`).
 */
class NoThirdPartyAssetsTest {
  private val t = TestModule(
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  @AfterTest
  fun tearDown() = t.close()

  private val tag = Regex("<([a-zA-Z]+)\\b[^>]*>")
  private val url = Regex("\\b(src|href|action)=\"([^\"]*)\"")
  private val linkTag = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
  private val ownStylesheet = Regex("\\bhref=\"/static/[^\"/][^\"]*\"")

  private fun isAbsolute(value: String): Boolean =
    value.startsWith("//") || value.startsWith("http:", ignoreCase = true) || value.startsWith("https:", ignoreCase = true)

  private val eventHandler = Regex("""\son[a-z]+\s*=""", RegexOption.IGNORE_CASE)

  /**
   * With [allowSuggestScript] (the landing form only) the one pinned suggestion script tag must be
   * present exactly once; it is removed and the rest is checked by the same rules as every page.
   */
  private fun assertSelfContained(path: String, page: String, admin: Boolean, allowSuggestScript: Boolean = false, allowMapScripts: Boolean = false) {
    var body = if (allowSuggestScript) {
      assertEquals(1, page.split(SUGGEST_SCRIPT_TAG).size - 1, "$path: the pinned suggestion script exactly once")
      page.replace(SUGGEST_SCRIPT_TAG, "")
    } else {
      page
    }
    if (allowMapScripts) {
      for (tag in MAP_SCRIPT_TAGS) {
        assertEquals(1, body.split(tag).size - 1, "$path: $tag exactly once")
        body = body.replace(tag, "")
      }
    }
    for (forbidden in listOf("<script", "<iframe", "<object", "<embed", "@import", "url(")) {
      assertFalse(forbidden in body.lowercase(), "$path contains $forbidden")
    }
    for (link in linkTag.findAll(body)) {
      val value = link.value
      assertTrue("rel=\"stylesheet\"" in value && ownStylesheet.containsMatchIn(value), "$path: $value")
      assertFalse("href=\"//" in value || "href=\"http" in value.lowercase(), "$path: $value")
    }
    for (match in tag.findAll(body)) {
      assertFalse(eventHandler.containsMatchIn(match.value), "$path: inline handler in ${match.value}")
      val element = match.groupValues[1].lowercase()
      for (attribute in url.findAll(match.value)) {
        val (name, value) = attribute.destructured
        if (!isAbsolute(value)) continue
        val allowed = element == "a" && name == "href" &&
          (value == "https://www.openstreetmap.org/copyright" || value == "https://protomaps.com" || (admin && "rel=\"noopener noreferrer nofollow\"" in match.value) ||
            (!admin && ("rel=\"noopener noreferrer\"" in match.value || "rel=\"nofollow noopener noreferrer\"" in match.value)))
        assertTrue(allowed, "$path: ${match.value}")
      }
    }
  }

  /**
   * With `TILES_BASE_URL`: `/` alone carries the map scripts (vendored, from `/static`) and names one
   * other origin, the tile host, as data for the script (the browser fetches tiles from it; the CSP
   * allows it on `/` only); the attribution links are plain navigation. Every other page is unchanged.
   */
  @Test
  fun mapLoadsOnlyItsVendoredScriptsAndNamesOnlyTheTileOrigin() {
    TestModule("TILES_BASE_URL" to "https://tiles.example.org/plant-plate").use { tiles ->
      testApplication {
        install(tiles)
        for (path in listOf("/", "/?lang=de", "/?lang=en")) {
          val body = client.get(path).bodyAsText()
          assertSelfContained(path, body, admin = false, allowSuggestScript = true, allowMapScripts = true)
          val absolute = Regex("""\s([a-z-]+)="((?:https?:)?//[^"]*)"""").findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList()
          assertEquals(
            listOf(
              "data-vg-tiles" to "https://tiles.example.org/plant-plate",
              "href" to "https://www.openstreetmap.org/copyright",
              "href" to "https://protomaps.com",
            ),
            absolute,
            path,
          )
        }
        for (path in listOf("/impressum", "/privacy", "/tips/de", "/catalogue", "/no-reaction")) {
          val body = client.get(path).bodyAsText()
          assertSelfContained(path, body, admin = false)
          // /privacy names the tile host as plain text (no link, no URL); no other page mentions it.
          assertEquals(path == "/privacy", "tiles.example.org" in body, path)
          assertFalse("https://tiles.example.org" in body, path)
        }
      }
    }
  }

  @Test
  fun publicAndAdminPagesLoadNothingFromOtherOrigins() = testApplication {
    install(t)
    val client = createClient { followRedirects = false }
    for (path in listOf("/", "/impressum", "/privacy", "/tips/de", "/tips/en")) {
      val response = client.getWith(CookieJar(), path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertSelfContained(path, response.bodyAsText(), admin = false, allowSuggestScript = path == "/")
    }

    // The lookup, request and confirm pages, every outcome that renders a body.
    t.placeSource.byId[OsmRef.parse("N1")!!] = OsmPlace("node/1", "Hiltl", null, "zq7tag@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich")
    t.placeSource.byId[OsmRef.parse("N2")!!] = OsmPlace("node/2", "Linked Place", "https://restaurant.example/", null, place = "Zürich")
    val bodies = linkedMapOf<String, String>()
    bodies["language"] = lookup(osm = "N1").bodyAsText()
    bodies["not-found-with-website"] = lookup(osm = "N2").bodyAsText()
    bodies["not-found"] = lookup(osm = "N9").bodyAsText()
    bodies["no-pick"] = lookup(osm = null).bodyAsText()
    bodies["invalid"] = lookup(osm = "x").bodyAsText()
    bodies["forbidden"] = lookup(osm = "N1", headers = mapOf("Origin" to "https://evil.ch")).bodyAsText()
    bodies["check-inbox"] = request(assertNotNull(lookupIdIn(bodies.getValue("language")))).bodyAsText()
    val token = assertNotNull(t.lastConfirmToken())
    bodies["confirm-page"] = client.get("/request/confirm/$token").bodyAsText()
    bodies["confirmed"] = confirmRequest(token).bodyAsText()
    bodies["confirm-invalid"] = client.get("/request/confirm/bogus").bodyAsText()
    bodies["expired"] = request("nope").bodyAsText()
    // A picked suggestion that cannot be resolved: a 503 status page, no script.
    t.placeSource.lockHeld = true
    val resolveFailed = lookup(osm = "N1")
    t.placeSource.lockHeld = false
    assertEquals(HttpStatusCode.ServiceUnavailable, resolveFailed.status)
    assertFalse("<script" in resolveFailed.bodyAsText())
    bodies["resolve-failed"] = resolveFailed.bodyAsText()
    // The upload pages: form, invalid form (400), neutral, thanks.
    val row = assertNotNull(t.repo.findByAddress("zq7tag@hiltl.ch"))
    t.seed.send("zq7tag@hiltl.ch")
    bodies["upload-form"] = client.get("/upload/${row.upload_token}").bodyAsText()
    bodies["upload-invalid"] = client.submitUpload("/upload/${row.upload_token}", listOf("menu_url" to "javascript:x")).bodyAsText()
    bodies["upload-neutral"] = client.get("/upload/bogus").bodyAsText()
    bodies["upload-thanks"] = client.submitUpload("/upload/${row.upload_token}", listOf("offer_confirmed" to "yes", "menu_url" to "https://hiltl.example/menu")).bodyAsText()
    bodies["upload-pending"] = client.get("/upload/${row.upload_token}").bodyAsText()
    assertTrue("name=\"offer_confirmed\"" in bodies.getValue("upload-form"))
    assertTrue("alert-danger" in bodies.getValue("upload-invalid"))
    // The public lists, with outgoing website and menu links.
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    val listed = t.sentBusiness("owner@listed.ch", "Listed", website = "https://listed.example/")
    assertTrue(t.submissions.submit(listed.upload_token, "https://listed.example/menu", null))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    t.sentBusiness("owner@silent.ch", "Silent", website = "https://silent.example/")
    t.clock.advance(Duration.ofDays(30))
    bodies["catalogue"] = client.get("/catalogue").bodyAsText()
    bodies["no-reaction"] = client.get("/no-reaction").bodyAsText()
    assertTrue("href=\"https://listed.example/menu\"" in bodies.getValue("catalogue"))
    assertTrue("href=\"https://silent.example/\"" in bodies.getValue("no-reaction"))
    // The pick flow's HTML fragments (`X-VG-Fragment: 1`): resolve found and not found, 503, confirm outcomes.
    val fragment = mapOf("X-VG-Fragment" to "1")
    t.placeSource.byId[OsmRef.parse("N1")!!] =
      OsmPlace("node/1", "Hiltl", "https://hiltl.ch/", "zq7tag@hiltl.ch", street = "Sihlstrasse 28", place = "Zürich")
    val pickFound = lookup(osm = "N1", headers = fragment).bodyAsText()
    bodies["fragment-found"] = pickFound
    bodies["fragment-not-found"] = lookup(osm = "N2", headers = fragment).bodyAsText()
    t.placeSource.lockHeld = true
    bodies["fragment-503"] = lookup(osm = "N1", headers = fragment).bodyAsText()
    t.placeSource.lockHeld = false
    val pickId = assertNotNull(lookupIdIn(pickFound))
    bodies["fragment-request-invalid-language"] = request(pickId, language = "fr", headers = fragment).bodyAsText()
    bodies["fragment-request-check-inbox"] = request(pickId, language = "de", headers = fragment).bodyAsText()
    bodies["fragment-request-expired"] = request("nope", headers = fragment).bodyAsText()
    for (name in bodies.keys.filter { it.startsWith("fragment-") }) assertTrue("vg-pick-step" in bodies.getValue(name), name)
    for ((name, body) in bodies) assertSelfContained("lookup page $name", body, admin = false)
    assertTrue("href=\"https://restaurant.example/\"" in bodies.getValue("not-found-with-website"))

    val jar = CookieJar()
    client.getWith(jar, "/admin/login")
    client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
    val jobId = t.discoveryRepo.insertJob(Country.CH, "Bern", null)
    t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/1", "Linked", "https://restaurant.example/", null), "info@restaurant.ch", "de", looksSafe = true, scraped = true)
    val pending = t.sentBusiness("owner@pending.ch", "Pending", website = "https://pending.example/")
    assertTrue(t.submissions.submit(pending.upload_token, "https://pending.example/menu", "note"))
    val adminPages = listOf("/admin", "/admin/jobs/$jobId", "/admin/listings")
    for (path in adminPages) {
      val response = client.getWith(jar, path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertSelfContained(path, response.bodyAsText(), admin = true)
    }
    assertTrue("href=\"https://restaurant.example/\"" in client.getWith(jar, "/admin/jobs/$jobId").bodyAsText())
    assertTrue("href=\"https://pending.example/menu\"" in client.getWith(jar, "/admin").bodyAsText())
  }
}
