package com.vegangastro.admin

import com.vegangastro.module
import com.vegangastro.support.CookieJar
import com.vegangastro.support.FakeOidcProvider
import com.vegangastro.support.TestModule
import com.vegangastro.support.csrfOf
import com.vegangastro.support.getWith
import com.vegangastro.support.install
import com.vegangastro.support.postWith
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 6: admin login (state, nonce, PKCE through the cookie), group check, session, CSRF, 404 when unset. */
class AdminAuthTest {
  private val adminEnv = arrayOf(
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )
  private val t = TestModule(*adminEnv)

  @AfterTest
  fun tearDown() = t.close()

  private fun ApplicationTestBuilder.browser(): HttpClient = createClient { followRedirects = false }

  /** Login through the fake client: `/admin/login`, then the callback with the login's state. */
  private suspend fun HttpClient.logIn(jar: CookieJar, state: (String) -> String = { it }): HttpResponse {
    getWith(jar, "/admin/login")
    return getWith(jar, "/admin/callback?code=the-code&state=${state(t.oidc.begun.last().state)}")
  }

  private fun HttpResponse.setCookie(name: String): String? =
    headers.getAll(HttpHeaders.SetCookie).orEmpty().firstOrNull { it.startsWith("$name=") }

  @Test
  fun withoutAdminConfigEveryAdminRouteIs404AndNoCookieIsSet() {
    TestModule().use { plain ->
      testApplication {
        install(plain)
        val client = browser()
        val responses = listOf("/admin", "/admin/", "/admin/login", "/admin/callback?code=c&state=s", "/admin/jobs/1")
          .map { client.get(it) } + client.submitForm("/admin/logout", parameters { append("csrf", "x") })
        for (response in responses) {
          assertEquals(HttpStatusCode.NotFound, response.status, response.request.url.toString())
          assertNull(response.headers[HttpHeaders.SetCookie], response.request.url.toString())
        }
      }
    }
  }

  @Test
  fun notLoggedInRedirectsToLoginWithoutACookie() = testApplication {
    install(t)
    val response = browser().get("/admin")
    assertEquals(HttpStatusCode.Found, response.status)
    assertEquals("/admin/login", response.headers[HttpHeaders.Location])
    assertNull(response.headers[HttpHeaders.SetCookie])
  }

  @Test
  fun loginRedirectsToTheProviderWithAnEncryptedShortLivedCookie() = testApplication {
    install(t)
    val response = browser().get("/admin/login")
    val start = t.oidc.begun.single()
    assertEquals(HttpStatusCode.Found, response.status)
    assertEquals(start.url, response.headers[HttpHeaders.Location])
    val cookie = response.setCookie(LOGIN_COOKIE)!!
    for (attribute in listOf("Path=/admin", "HttpOnly", "Secure", "SameSite=Lax", "Max-Age=600")) assertTrue(attribute in cookie, cookie)
    for (secret in listOf(start.state, start.nonce, start.verifier)) assertTrue(secret !in cookie, "the login cookie is encrypted")
    assertNull(response.setCookie(ADMIN_COOKIE))
    assertTrue("default-src 'none'" in response.headers["Content-Security-Policy"]!!)
  }

  @Test
  fun memberOfTheGroupGetsASessionAndTheAdminPage() = testApplication {
    install(t)
    val client = browser()
    val jar = CookieJar()
    val callback = client.logIn(jar)
    assertEquals(HttpStatusCode.Found, callback.status)
    assertEquals("/admin", callback.headers[HttpHeaders.Location])
    val cookie = callback.setCookie(ADMIN_COOKIE)!!
    for (attribute in listOf("Path=/admin", "HttpOnly", "Secure", "SameSite=Lax", "Max-Age=28800")) assertTrue(attribute in cookie, cookie)
    assertTrue("admin-subject-1" !in cookie, "the session cookie is encrypted")
    assertTrue("Max-Age=0" in callback.setCookie(LOGIN_COOKIE)!!, "the login cookie is single use")
    val start = t.oidc.begun.single()
    assertEquals(Triple("the-code", start.verifier, start.nonce), t.oidc.completed.single())

    val page = client.getWith(jar, "/admin")
    assertEquals(HttpStatusCode.OK, page.status)
    val body = page.bodyAsText()
    assertTrue("admin-subject-1" in body)
    assertTrue("action=\"/admin/logout\"" in body)
    assertEquals(
      "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
      page.headers["Content-Security-Policy"],
    )
    assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
    assertEquals("same-origin", page.headers["Referrer-Policy"])
    assertTrue("<script" !in body)
  }

  @Test
  fun missingGroupIs403WithoutASession() = testApplication {
    install(t)
    for (groups in listOf(listOf("other-group"), emptyList())) {
      t.oidc.groups = groups
      val jar = CookieJar()
      val client = browser()
      val callback = client.logIn(jar)
      assertEquals(HttpStatusCode.Forbidden, callback.status, "groups=$groups")
      assertNull(callback.setCookie(ADMIN_COOKIE))
      assertEquals(HttpStatusCode.Found, client.getWith(jar, "/admin").status)
    }
  }

  @Test
  fun badMissingOrExpiredStateIs400AndNoCodeIsRedeemed() = testApplication {
    install(t)
    val client = browser()
    assertEquals(HttpStatusCode.BadRequest, client.logIn(CookieJar()) { "$it-tampered" }.status)
    assertEquals(HttpStatusCode.BadRequest, client.logIn(CookieJar()) { "" }.status)
    // No login cookie at all (a callback the browser did not start).
    client.get("/admin/login")
    val noCookie = client.get("/admin/callback?code=c&state=${t.oidc.begun.last().state}")
    assertEquals(HttpStatusCode.BadRequest, noCookie.status)
    // The login cookie expires after 10 minutes.
    val jar = CookieJar()
    client.getWith(jar, "/admin/login")
    t.clock.advance(Duration.ofMinutes(11))
    val late = client.getWith(jar, "/admin/callback?code=c&state=${t.oidc.begun.last().state}")
    assertEquals(HttpStatusCode.BadRequest, late.status)
    assertTrue(t.oidc.completed.isEmpty())
    assertNull(late.setCookie(ADMIN_COOKIE))
  }

  @Test
  fun refusedTokenOrProviderErrorGivesNoSession() = testApplication {
    install(t)
    val client = browser()
    t.oidc.failure = OidcException("invalid ID token")
    val refused = client.logIn(CookieJar())
    assertEquals(HttpStatusCode.Forbidden, refused.status)
    assertNull(refused.setCookie(ADMIN_COOKIE))
    t.oidc.failure = IOException("connection reset")
    assertEquals(HttpStatusCode.BadGateway, client.logIn(CookieJar()).status)
    t.oidc.failure = null
    // The provider redirects back with an error instead of a code.
    val jar = CookieJar()
    client.getWith(jar, "/admin/login")
    val denied = client.getWith(jar, "/admin/callback?error=access_denied&state=${t.oidc.begun.last().state}")
    assertEquals(HttpStatusCode.Forbidden, denied.status)
    assertNull(denied.setCookie(ADMIN_COOKIE))
    t.oidc.beginFailure = IOException("unreachable")
    assertEquals(HttpStatusCode.BadGateway, client.get("/admin/login").status)
  }

  @Test
  fun expiredTamperedOrForeignSessionRedirectsToLogin() = testApplication {
    install(t)
    val client = browser()
    val jar = CookieJar()
    client.logIn(jar)
    assertEquals(HttpStatusCode.OK, client.getWith(jar, "/admin").status)

    val valid = jar.cookies.getValue(ADMIN_COOKIE)
    val tampered = CookieJar().apply { cookies[ADMIN_COOKIE] = valid.dropLast(2) + if (valid.endsWith("00")) "11" else "00" }
    assertEquals("/admin/login", client.getWith(tampered, "/admin").headers[HttpHeaders.Location])
    val garbage = CookieJar().apply { cookies[ADMIN_COOKIE] = "sub=admin-subject-1&csrf=x&exp=99999999999" }
    assertEquals("/admin/login", client.getWith(garbage, "/admin").headers[HttpHeaders.Location])

    t.clock.advance(Duration.ofHours(8))
    val expired = client.getWith(jar, "/admin")
    assertEquals(HttpStatusCode.Found, expired.status)
    assertEquals("/admin/login", expired.headers[HttpHeaders.Location])
    assertTrue("Max-Age=0" in expired.setCookie(ADMIN_COOKIE)!!, "the expired session is cleared")
  }

  @Test
  fun sessionFromAnotherProcessIsNotAccepted() {
    val jar = CookieJar()
    testApplication {
      install(t)
      browser().logIn(jar)
    }
    TestModule(*adminEnv).use { restarted ->
      testApplication {
        install(restarted)
        assertEquals(HttpStatusCode.Found, browser().getWith(jar, "/admin").status)
      }
    }
  }

  @Test
  fun adminPostNeedsTheSessionsCsrfTokenAndOurOrigin() = testApplication {
    install(t)
    val client = browser()
    val jar = CookieJar()
    client.logIn(jar)
    val csrf = csrfOf(client.getWith(jar, "/admin").bodyAsText())

    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = null).status)
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = csrf.reversed()).status)
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = csrf, origin = "https://evil.example").status)
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = csrf, origin = "null").status)
    // Another session's token does not fit this session.
    val other = CookieJar()
    client.logIn(other)
    val otherCsrf = csrfOf(client.getWith(other, "/admin").bodyAsText())
    assertEquals(HttpStatusCode.Forbidden, client.postWith(jar, "/admin/logout", csrf = otherCsrf).status)
    // Still logged in after all refusals.
    assertEquals(HttpStatusCode.OK, client.getWith(jar, "/admin").status)

    // No session: back to the login, nothing done.
    assertEquals("/admin/login", client.postWith(CookieJar(), "/admin/logout", csrf = csrf).headers[HttpHeaders.Location])

    val logout = client.postWith(jar, "/admin/logout", csrf = csrf)
    assertEquals(HttpStatusCode.OK, logout.status)
    assertTrue("Max-Age=0" in logout.setCookie(ADMIN_COOKIE)!!)
    assertEquals(HttpStatusCode.Found, client.getWith(jar, "/admin").status)
  }

  @Test
  fun fullFlowWithTheNimbusClientAgainstTheFakeProvider() {
    FakeOidcProvider().use { provider ->
      TestModule(*provider.env()).use { m ->
        testApplication {
          application {
            module(
              m.config, m.mailer, m.db, m.clock, startWorker = false, safeHttp = null, placeSource = m.placeSource, scraper = m.scraper,
              oidcClient = NimbusOidcClient(provider.adminConfig(), "${m.config.publicBaseUrl}/admin/callback", provider.http()),
            )
          }
          val client = browser()

          suspend fun login(jar: CookieJar): HttpResponse {
            val authorize = client.getWith(jar, "/admin/login").headers[HttpHeaders.Location]!!
            val callback = provider.authorize(authorize).toHttpUrl()
            return client.getWith(jar, "${callback.encodedPath}?${callback.encodedQuery}")
          }

          val jar = CookieJar()
          assertEquals("/admin", login(jar).headers[HttpHeaders.Location])
          assertTrue("admin-subject-1" in client.getWith(jar, "/admin").bodyAsText())

          // A token for the wrong audience, or without the group, gives no session.
          provider.claims = { audience("someone-else") }
          val wrongAudience = CookieJar()
          assertEquals(HttpStatusCode.Forbidden, login(wrongAudience).status)
          assertNull(wrongAudience.cookies[ADMIN_COOKIE])
          provider.claims = { claim("groups", listOf("other-group")) }
          val noGroup = CookieJar()
          assertEquals(HttpStatusCode.Forbidden, login(noGroup).status)
          assertNull(noGroup.cookies[ADMIN_COOKIE])
        }
      }
    }
  }
}
