package com.plantplate.plugins

import com.plantplate.support.submitUpload
import com.plantplate.support.CONFIRMED_TEXT
import com.plantplate.support.PUBLIC_CSP
import com.plantplate.support.TestModule
import com.plantplate.support.mapCsp
import com.plantplate.support.install
import com.plantplate.support.request
import com.plantplate.support.requestAndConfirm
import com.plantplate.support.lookup
import com.plantplate.support.lookupIdIn
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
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
    "OIDC_ISSUER" to "https://id.plant-plate.test",
    "OIDC_CLIENT_ID" to "plant-plate",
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
    for (path in listOf("/", "/tips/de", "/privacy", "/impressum", "/catalogue", "/no-reaction", "/catalogue?page=1&lang=de")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertPublicHeaders(response)
    }
    t.seedPick(address = "info@restaurant.ch")
    val picked = lookup(osm = "N1")
    assertEquals(HttpStatusCode.OK, picked.status)
    assertPublicHeaders(picked)
    val confirmed = requestAndConfirm(t, assertNotNull(lookupIdIn(picked.bodyAsText())))
    assertEquals(HttpStatusCode.OK, confirmed.status)
    assertTrue(CONFIRMED_TEXT in confirmed.bodyAsText())
    assertPublicHeaders(confirmed)
    assertEquals("no-store", confirmed.headers[HttpHeaders.CacheControl])
    assertEquals("same-origin", confirmed.headers["Referrer-Policy"])
    val page = client.get("/request/confirm/" + "A".repeat(22))
    assertPublicHeaders(page)
    assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
    assertEquals("same-origin", page.headers["Referrer-Policy"])
    assertPublicHeaders(lookup(osm = null))
    assertPublicHeaders(request("nope"))
  }

  @Test
  fun uploadPagesCarryThePublicHeadersPlusNoStoreAndSameOriginReferrer() = testApplication {
    install(t)
    t.seedPick(address = "info@restaurant.ch")
    requestAndConfirm(t, assertNotNull(lookupIdIn(lookup(osm = "N1").bodyAsText())))
    val row = assertNotNull(t.repo.findByAddress("info@restaurant.ch"))
    t.seed.send("info@restaurant.ch")
    suspend fun post(vararg headers: Pair<String, String>) = client.submitUpload(
      "/upload/${row.upload_token}",
      listOf("offer_confirmed" to "yes", "menu_url" to "https://restaurant.example/menu"),
    ) { headers.forEach { (name, value) -> header(name, value) } }
    val responses = listOf(
      client.get("/upload/${row.upload_token}") to HttpStatusCode.OK,
      client.get("/upload/bogus") to HttpStatusCode.OK,
      post("Origin" to "null") to HttpStatusCode.Forbidden,
      post() to HttpStatusCode.OK,
      client.get("/optout/${row.upload_token}") to HttpStatusCode.OK,
      client.submitForm("/optout/${row.upload_token}", parameters { }) { header(HttpHeaders.Origin, "null") } to HttpStatusCode.Forbidden,
      client.submitForm("/optout/${row.upload_token}", parameters { }) to HttpStatusCode.OK,
    )
    for ((response, status) in responses) {
      assertEquals(status, response.status)
      assertPublicHeaders(response)
      // same-origin, not no-referrer: with no-referrer browsers post `Origin: null`, which is refused.
      assertEquals(listOf("same-origin"), response.headers.getAll("Referrer-Policy"))
      assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
    }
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
  fun tilesBaseUrlExtendsConnectSrcOnTheLandingPageOnly() = testApplication {
    val tiles = TestModule("TILES_BASE_URL" to "https://tiles.example.org/plant-plate/")
    try {
      install(tiles)
      assertEquals(listOf(mapCsp("https://tiles.example.org")), client.get("/").headers.getAll("Content-Security-Policy"))
      for (path in listOf("/tips/de", "/privacy", "/catalogue", "/no-reaction", "/static/css/app.css", "/nope")) {
        assertEquals(listOf(PUBLIC_CSP), client.get(path).headers.getAll("Content-Security-Policy"), path)
      }
      assertPublicHeaders(lookup(osm = null))
    } finally {
      tiles.close()
    }
  }

  @Test
  fun landingPageKeepsTheDefaultPolicyWithoutTilesBaseUrl() = testApplication {
    install(t)
    assertEquals(listOf(PUBLIC_CSP), client.get("/").headers.getAll("Content-Security-Policy"))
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
    const val ADMIN_CSP =
      "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"
  }
}
