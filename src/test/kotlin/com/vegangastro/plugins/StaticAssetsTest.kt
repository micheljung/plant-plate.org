package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The self-hosted stylesheets: served from `/static` with the public headers and no cookie, the
 * vendored Bootstrap byte-identical to upstream, nothing loaded from another origin, and no app
 * class name that Bootstrap also styles.
 */
class StaticAssetsTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  private fun resource(path: String): ByteArray =
    assertNotNull(javaClass.classLoader.getResourceAsStream(path), path).use { it.readBytes() }

  @Test
  fun stylesheetsAreServedAsCssWithThePublicHeadersAndNoCookie() = testApplication {
    install(t)
    for (path in listOf("/static/css/bootstrap.min.css", "/static/css/app.css")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertEquals(ContentType.Text.CSS, ContentType.parse(response.headers[HttpHeaders.ContentType]!!).withoutParameters(), path)
      assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), path)
      assertNull(response.headers[HttpHeaders.SetCookie], path)
    }
    val caret = client.get("/static/img/select-caret.svg")
    assertEquals(HttpStatusCode.OK, caret.status)
    assertEquals(ContentType.Image.SVG, ContentType.parse(caret.headers[HttpHeaders.ContentType]!!).withoutParameters())
  }

  @Test
  fun bootstrapIsTheUnmodifiedUpstreamFile() {
    val bytes = resource("static/css/bootstrap.min.css")
    val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(bytes))
    assertEquals(BOOTSTRAP_SRI, sri)
    val banner = String(bytes, Charsets.UTF_8).substringAfter("/*!").substringBefore("*/")
    assertTrue(Regex("""Bootstrap\s+v5\.3\.\d+""").containsMatchIn(banner), banner)
  }

  @Test
  fun stylesheetsLoadNothingFromOtherOrigins() {
    val remoteUrl = Regex("""url\(\s*["']?\s*(https?:|//)""", RegexOption.IGNORE_CASE)
    for (path in listOf("static/css/bootstrap.min.css", "static/css/app.css")) {
      val css = String(resource(path), Charsets.UTF_8)
      assertFalse(remoteUrl.containsMatchIn(css), path)
      assertFalse("@import" in css, path)
    }
  }

  @Test
  fun appCssReplacesTheSelectCaretWithoutADataUri() {
    val app = String(resource("static/css/app.css"), Charsets.UTF_8)
    val bootstrap = String(resource("static/css/bootstrap.min.css"), Charsets.UTF_8)
    assertTrue("--bs-form-select-bg-img" in app)
    assertFalse("data:" in app)
    // Fails if a Bootstrap update renames the variable and the override silently stops working.
    assertTrue("--bs-form-select-bg-img" in bootstrap)
  }

  @Test
  fun appClassNamesAreNotBootstrapSelectors() {
    val bootstrap = String(resource("static/css/bootstrap.min.css"), Charsets.UTF_8)
    for (name in listOf("vg-placeholder", "hp", "token", "mail-preview")) {
      assertFalse(Regex("""\.${Regex.escape(name)}(?![\w-])""").containsMatchIn(bootstrap), name)
    }
  }

  private companion object {
    const val PUBLIC_CSP = "frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

    /** Bootstrap 5.3.9 `dist/css/bootstrap.min.css`, the SRI hash published on getbootstrap.com. */
    const val BOOTSTRAP_SRI = "sha384-yEPZ7jP9S0QKiUQ0m3jjsO4ProIW7wvR9gXkI7JOGa2XVsw53Yke2bsdkBbjmmiX"
  }
}
