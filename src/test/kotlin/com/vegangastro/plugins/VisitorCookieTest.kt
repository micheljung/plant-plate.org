package com.vegangastro.plugins

import com.vegangastro.discovery.DiscoveryException
import com.vegangastro.discovery.OsmPlace
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.confirm
import com.vegangastro.support.lookup
import com.vegangastro.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Visitors never receive a cookie, with or without admin configured; only `/admin` sets one. */
class VisitorCookieTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  private fun assertNoCookies(vararg env: Pair<String, String>) {
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_RATE_LIMIT_PER_HOUR" to "100", "LOOKUP_NET_RATE_LIMIT_PER_HOUR" to "100", "READ_RECEIPT_ENABLED" to "true", *env).use { t ->
      t.placeSource.places = listOf(OsmPlace("node/1", "Hiltl", null, "zq7tag@hiltl.ch", place = "Zürich"))
      testApplication {
        install(t)
        val client = createClient { followRedirects = false }
        val responses = mutableListOf<HttpResponse>()
        for (path in listOf("/", "/tips", "/tips/de", "/tips/en", "/impressum", "/privacy", "/health", "/metrics-micrometer", "/nope")) {
          responses += client.get(path)
        }
        // Choosing a language, by query or header, sets no cookie either.
        for (path in listOf("/?lang=de", "/?lang=en", "/privacy?lang=de", "/impressum?lang=fr")) responses += client.get(path)
        responses += client.get("/") { header(HttpHeaders.AcceptLanguage, "de-CH, de;q=0.9") }
        // Every lookup outcome.
        responses += lookup(headers = mapOf(HttpHeaders.AcceptLanguage to "de"))
        responses += lookup(name = "Nirgendwo")
        responses += lookup(name = "")
        responses += lookup(website = "bot")
        responses += lookup(headers = mapOf("Origin" to "https://evil.example"))
        t.placeSource.lockHeld = true
        responses += lookup() // lock busy: 503
        t.placeSource.lockHeld = false
        t.placeSource.then { throw DiscoveryException("down") }
        responses += lookup() // unavailable: 503
        // Every confirm outcome.
        val matches = lookup()
        responses += matches
        val id = assertNotNull(lookupIdIn(matches.bodyAsText()))
        responses += confirm(id, "9") // out of range: expired, spends the id
        responses += confirm(id) // spent
        val again = assertNotNull(lookupIdIn(lookup().also { responses += it }.bodyAsText()))
        responses += confirm(again, "0") // queued
        val last = assertNotNull(lookupIdIn(lookup().also { responses += it }.bodyAsText()))
        responses += confirm(last, "0") // already contacted
        responses += confirm("nope")
        responses += confirm("nope", website = "bot")
        responses += confirm("nope", headers = mapOf("Origin" to "https://evil.example"))
        val pixel = t.repo.findByAddress("zq7tag@hiltl.ch")!!.pixel_token!!
        responses += client.get("/o/$pixel.gif")
        responses += client.get("/o/${"0".repeat(32)}.gif")
        for (response in responses) {
          assertNull(response.headers[HttpHeaders.SetCookie], "${response.request.method.value} ${response.request.url.encodedPath}")
        }
      }
    }
  }

  @Test
  fun noVisitorRouteSetsACookieWithoutAdmin() = assertNoCookies()

  @Test
  fun noVisitorRouteSetsACookieWithAdminConfigured() = assertNoCookies(*adminEnv)

  @Test
  fun privacyPageMentionsTheAdminCookieOnlyWhenAdminIsConfigured() {
    val adminLine = "Only the login to the admin area sets a strictly necessary session cookie"
    val noCookies = "The website sets no cookies."
    for ((env, admin) in listOf(emptyArray<Pair<String, String>>() to false, adminEnv to true)) {
      TestModule(*env).use { t ->
        testApplication {
          install(t)
          val body = client.get("/privacy").bodyAsText()
          assertTrue((adminLine in body) == admin, "admin=$admin")
          assertTrue((noCookies in body) == !admin, "admin=$admin")
        }
      }
    }
  }
}
