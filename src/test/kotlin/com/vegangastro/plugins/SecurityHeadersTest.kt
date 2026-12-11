package com.vegangastro.plugins

import com.vegangastro.discovery.OsmPlace
import com.vegangastro.support.QUEUED_TEXT
import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.confirm
import com.vegangastro.support.lookup
import com.vegangastro.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Public pages get the app-wide headers; `/admin` keeps only its own, stricter ones. */
class SecurityHeadersTest {
  private val t = TestModule(
    "READ_RECEIPT_ENABLED" to "true",
    "OIDC_ISSUER" to "https://id.vegan-gastro.test",
    "OIDC_CLIENT_ID" to "vegan-gastro",
    "OIDC_CLIENT_SECRET" to "secret",
    "OIDC_ADMIN_GROUP" to "vegan-admins",
  )

  @AfterTest
  fun tearDown() = t.close()

  private fun assertPublicHeaders(response: HttpResponse) {
    val what = response.request.url.encodedPath
    assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), what)
    assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), what)
  }

  @Test
  fun publicPagesCarryTheHeadersAndStillWork() = testApplication {
    install(t)
    for (path in listOf("/", "/tips/de", "/privacy", "/impressum")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertPublicHeaders(response)
    }
    t.placeSource.places = listOf(OsmPlace("node/1", "Hiltl", null, "info@restaurant.ch", place = "Zürich"))
    val matches = lookup(language = "de")
    assertEquals(HttpStatusCode.OK, matches.status)
    assertPublicHeaders(matches)
    val confirmed = confirm(assertNotNull(lookupIdIn(matches.bodyAsText())))
    assertEquals(HttpStatusCode.OK, confirmed.status)
    assertTrue(QUEUED_TEXT in confirmed.bodyAsText())
    assertPublicHeaders(confirmed)
    assertPublicHeaders(lookup(name = null))
    assertPublicHeaders(confirm("nope"))
  }

  @Test
  fun thePixelStillAnswersWithTheGif() = testApplication {
    install(t)
    val response = client.get("/o/${"0".repeat(32)}.gif")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals(ContentType.Image.GIF, response.contentType()?.withoutParameters())
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    assertContentEquals(TRANSPARENT_GIF, response.readRawBytes())
    assertPublicHeaders(response)
  }

  @Test
  fun adminKeepsItsOwnStricterPolicy() = testApplication {
    install(t)
    val client = createClient { followRedirects = false }
    for (path in listOf("/admin", "/admin/login")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.Found, response.status, path)
      assertEquals(listOf(ADMIN_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), path)
    }
  }

  private companion object {
    const val PUBLIC_CSP = "frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
    const val ADMIN_CSP =
      "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"
  }
}
