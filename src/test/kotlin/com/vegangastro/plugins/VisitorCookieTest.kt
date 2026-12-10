package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.Test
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
    TestModule("RATE_LIMIT_PER_HOUR" to "100", "READ_RECEIPT_ENABLED" to "true", *env).use { t ->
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
        responses += submit("info@sternen.ch", headers = mapOf(HttpHeaders.AcceptLanguage to "de"))
        responses += submit("info@roessli.ch")
        responses += submit("info@roessli.ch")
        responses += submit("not-an-address")
        responses += submit("info@baeren.ch", website = "bot")
        responses += submit("info@loewen.ch", headers = mapOf("Origin" to "https://evil.example"))
        val pixel = t.repo.findByAddress("info@roessli.ch")!!.pixel_token!!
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
