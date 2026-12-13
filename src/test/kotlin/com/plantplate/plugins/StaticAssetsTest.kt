package com.plantplate.plugins

import com.plantplate.support.PUBLIC_CSP
import com.plantplate.support.TestModule
import com.plantplate.support.install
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
 * The self-hosted stylesheets, fonts, logo and the suggestion script: served from `/static` with the public headers and no
 * cookie, the vendored Bootstrap and the fonts byte-identical to their sources, nothing loaded from another origin, and
 * no app class name that Bootstrap also styles.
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
    for (path in listOf("/static/css/bootstrap.min.css", "/static/css/app.css", "/static/css/fonts.css")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertEquals(ContentType.Text.CSS, ContentType.parse(response.headers[HttpHeaders.ContentType]!!).withoutParameters(), path)
      assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), path)
      assertNull(response.headers[HttpHeaders.SetCookie], path)
    }
  }

  /** Each asset URL carries the file's content hash, so a deploy changes the URL; the versioned URL serves the file. */
  @Test
  fun assetUrlsAreVersionedByContentAndServeTheFile() = testApplication {
    install(t)
    for (path in listOf("css/bootstrap.min.css", "css/app.css", "css/fonts.css", "img/logo.svg", "js/suggest.js")) {
      val bytes = resource("static/$path")
      val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(10)
      val url = StaticAssets.url(path)
      assertEquals("/static/$path?v=$hash", url)
      val response = client.get(url)
      assertEquals(HttpStatusCode.OK, response.status, url)
      assertTrue(bytes.contentEquals(response.readRawBytes()), url)
    }
    assertEquals("/static/css/none.css", StaticAssets.url("css/none.css"))
  }

  @Test
  fun fontsAndLogoAreServedWithThePublicHeadersAndNoCookie() = testApplication {
    install(t)
    val types = FONTS.keys.associate { "/static/fonts/$it" to ContentType("font", "woff2") } +
      ("/static/img/logo.svg" to ContentType.Image.SVG)
    for ((path, type) in types) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      assertEquals(type, ContentType.parse(response.headers[HttpHeaders.ContentType]!!).withoutParameters(), path)
      assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), path)
      assertNull(response.headers[HttpHeaders.SetCookie], path)
    }
  }

  /** The four shipped woff2 files and their licence text, byte-identical to the design export (Google Fonts). */
  @Test
  fun fontsAreThePinnedFilesWithTheirLicence() {
    for ((name, pin) in FONTS + ("LICENSES.txt" to FONT_LICENSES_SHA384)) {
      val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(resource("static/fonts/$name")))
      assertEquals(pin, sri, name)
    }
    val licences = String(resource("static/fonts/LICENSES.txt"), Charsets.UTF_8)
    assertTrue("Open Font License" in licences)
    val css = String(resource("static/css/fonts.css"), Charsets.UTF_8)
    val sources = Regex("""url\(([^)]*)\)""").findAll(css).map { it.groupValues[1] }.toList()
    assertEquals(FONTS.keys.map { "../fonts/$it" }.toSet(), sources.toSet(), "fonts.css uses exactly the shipped files")
  }

  /** The logo is self-contained: no link, image or stylesheet of its own; the only URL is the SVG namespace. */
  @Test
  fun logoReferencesNothing() {
    val svg = String(resource("static/img/logo.svg"), Charsets.UTF_8)
    val rest = svg.replace("xmlns=\"http://www.w3.org/2000/svg\"", "")
    for (forbidden in listOf("http", "href", "url(", "<script", "<style", "@import")) assertFalse(forbidden in rest, forbidden)
  }

  @Test
  fun suggestScriptIsServedAsJavaScriptWithThePublicHeadersAndNoCookie() = testApplication {
    install(t)
    val response = client.get("/static/js/suggest.js")
    assertEquals(HttpStatusCode.OK, response.status)
    // Pinned as Ktor sends it; under nosniff the browser runs only a JavaScript MIME type.
    assertEquals(SUGGEST_JS_CONTENT_TYPE, response.headers[HttpHeaders.ContentType])
    assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"))
    assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"))
    assertNull(response.headers[HttpHeaders.SetCookie])
  }

  @Test
  fun suggestScriptIsPinnedAndTalksOnlyToItsOwnOrigin() {
    val bytes = resource("static/js/suggest.js")
    val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(bytes))
    assertEquals(SUGGEST_JS_SHA384, sri, "suggest.js changed: review it, then update the pin")
    val js = String(bytes, Charsets.UTF_8)
    for (forbidden in listOf("http", "//", "eval", "innerHTML", "outerHTML", "insertAdjacentHTML", "document.write")) {
      assertFalse(forbidden in js, forbidden)
    }
  }

  /** The pick flow adopts server fragments through `DOMParser` only; no HTML string ever reaches the DOM otherwise. */
  @Test
  fun suggestScriptNeverWritesHtmlStrings() {
    val js = String(resource("static/js/suggest.js"), Charsets.UTF_8)
    for (forbidden in listOf("innerHTML", "insertAdjacentHTML", "eval(", "://")) {
      assertFalse(forbidden in js, forbidden)
    }
    assertTrue("DOMParser" in js && "replaceChildren" in js, "fragments are adopted through DOMParser")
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
    for (path in listOf("static/css/bootstrap.min.css", "static/css/app.css", "static/css/fonts.css")) {
      val css = String(resource(path), Charsets.UTF_8)
      assertFalse(remoteUrl.containsMatchIn(css), path)
      assertFalse("@import" in css, path)
    }
  }

  @Test
  fun appClassNamesAreNotBootstrapSelectors() {
    val bootstrap = String(resource("static/css/bootstrap.min.css"), Charsets.UTF_8)
    for (name in listOf("vg-placeholder", "vg-actions", "vg-progress", "vg-nav", "vg-hero", "vg-form", "vg-steps", "vg-vision", "vg-points", "vg-status", "vg-prose", "vg-narrow", "vg-skip", "vg-stats", "vg-stat", "vg-stat-value", "vg-stat-label", "vg-stat-link", "vg-listing", "vg-note", "vg-status-icon", "vg-status-ok", "vg-status-warn", "vg-status-error", "vg-suggest", "vg-suggest-list", "vg-suggest-item", "vg-suggest-active", "vg-suggest-name", "vg-suggest-meta", "vg-pick-stage", "vg-pick-step", "vg-match", "vg-empty", "vg-brand", "vg-brand-tld", "vg-mainnav", "vg-footer", "vg-footer-links", "vg-display", "vg-eyebrow", "vg-lead", "vg-accent", "vg-how", "vg-step", "vg-step-num", "vg-numbers", "vg-numbers-head", "vg-numbers-note", "vg-bar-block", "vg-bar-label", "vg-bar", "vg-bar-seg", "vg-bar-replied", "vg-bar-open", "vg-bar-none", "vg-bar-legend", "vg-bar-dot", "vg-vision-card", "vg-invitation", "vg-businesses", "vg-business-card", "vg-business-text", "vg-business-links", "vg-pill", "vg-pill-dark", "vg-pill-light", "hp", "token", "mail-preview") + (0..100).map { "vg-pct-$it" }) {
      assertFalse(Regex("""\.${Regex.escape(name)}(?![\w-])""").containsMatchIn(bootstrap), name)
    }
  }

  private companion object {

    /** Bootstrap 5.3.9 `dist/css/bootstrap.min.css`, the SRI hash published on getbootstrap.com. */
    const val SUGGEST_JS_SHA384 = "sha384-rmEFCWLFvOjGzVLhD2W/LdNKXlUeR3a6HSWVe4rdM3EQ3tDNkMaIOpW+g4br7t5b"

    const val SUGGEST_JS_CONTENT_TYPE = "text/javascript; charset=UTF-8"

    /** `static/fonts/` file to SHA-384 (copied unchanged from the design export, 2026-12-13). */
    val FONTS = mapOf(
      "inter-latin.woff2" to "sha384-l57jLPkGd3NyrviZfa0flgJ+2U+e5QocS3pzEll5tZqumAbiTgpehL+8a2mj4s8N",
      "inter-latin-ext.woff2" to "sha384-1P2LB+1YOiPlBo/f9/KSBdM9tQaJgAooIaXSOa7A/laQ07u/fkQXt017Joa5W1DF",
      "space-grotesk-latin.woff2" to "sha384-5ka7uUYPauypOmSZPVarzvR5rwi2fhVFebWoid3t7KFp1spGccF6F27Y9otL2HtL",
      "space-grotesk-latin-ext.woff2" to "sha384-3dO7ELEaxeKMBOnE1pET4Oy8S/ObE7XB48OIVBeb9XiT4W7X8U5jYUyYs5nFw2Cf",
    )

    const val FONT_LICENSES_SHA384 = "sha384-R/9J5iut6blZ/XwVBK3OlJMpCRSEYA/6hReLi3J0RqQxlT6ucMRa0cM2UMC3wG7A"

    const val BOOTSTRAP_SRI = "sha384-yEPZ7jP9S0QKiUQ0m3jjsO4ProIW7wvR9gXkI7JOGa2XVsw53Yke2bsdkBbjmmiX"
  }
}
