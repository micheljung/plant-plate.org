package com.vegangastro.plugins

import com.vegangastro.discovery.Country
import com.vegangastro.discovery.OsmPlace
import com.vegangastro.support.CookieJar
import com.vegangastro.support.TestModule
import com.vegangastro.support.getWith
import com.vegangastro.support.install
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * AC 9: no page loads anything from another origin: no script, no stylesheet link except the app's own
 * `/static/` stylesheets (`rel="stylesheet"`, relative `/static/` href), no CSS import or `url(`, no
 * absolute `src`. Absolute links are allowed only as plain navigation: the OSM copyright
 * page and outgoing candidate websites (marked `nofollow`, admin pages only).
 */
class NoThirdPartyAssetsTest {
  private val t = TestModule(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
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

  private fun assertSelfContained(path: String, body: String, admin: Boolean) {
    for (forbidden in listOf("<script", "<iframe", "<object", "<embed", "@import", "url(")) {
      assertFalse(forbidden in body.lowercase(), "$path contains $forbidden")
    }
    for (link in linkTag.findAll(body)) {
      val value = link.value
      assertTrue("rel=\"stylesheet\"" in value && ownStylesheet.containsMatchIn(value), "$path: $value")
      assertFalse("href=\"//" in value || "href=\"http" in value.lowercase(), "$path: $value")
    }
    for (match in tag.findAll(body)) {
      val element = match.groupValues[1].lowercase()
      for (attribute in url.findAll(match.value)) {
        val (name, value) = attribute.destructured
        if (!isAbsolute(value)) continue
        val allowed = element == "a" && name == "href" &&
          (value == "https://www.openstreetmap.org/copyright" || (admin && "rel=\"noopener noreferrer nofollow\"" in match.value))
        assertTrue(allowed, "$path: ${match.value}")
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
      assertSelfContained(path, response.bodyAsText(), admin = false)
    }

    val jar = CookieJar()
    client.getWith(jar, "/admin/login")
    client.getWith(jar, "/admin/callback?code=the-code&state=${t.oidc.begun.last().state}")
    val jobId = t.discoveryRepo.insertJob(Country.CH, "Bern", null)
    t.discoveryRepo.insertCandidate(jobId, OsmPlace("node/1", "Linked", "https://restaurant.example/", null), "info@restaurant.ch", "de", looksSafe = true, scraped = true)
    val adminPages = listOf("/admin", "/admin/jobs/$jobId")
    for (path in adminPages) {
      val response = client.getWith(jar, path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertSelfContained(path, response.bodyAsText(), admin = true)
    }
    assertTrue("href=\"https://restaurant.example/\"" in client.getWith(jar, "/admin/jobs/$jobId").bodyAsText())
  }
}
