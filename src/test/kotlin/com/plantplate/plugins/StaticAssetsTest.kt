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
    for (path in listOf("css/bootstrap.min.css", "css/app.css", "css/fonts.css", "img/logo.svg", "js/suggest.js", "js/map.js", "map/style.json", "map/style.en.json")) {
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
    for (path in listOf("/static/js/suggest.js", "/static/js/map.js")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      // Pinned as Ktor sends it; under nosniff the browser runs only a JavaScript MIME type.
      assertEquals(SUGGEST_JS_CONTENT_TYPE, response.headers[HttpHeaders.ContentType], path)
      assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertEquals(listOf("nosniff"), response.headers.getAll("X-Content-Type-Options"), path)
      assertNull(response.headers[HttpHeaders.SetCookie], path)
    }
  }

  /**
   * The hero map script: pinned, builds no HTML from strings and names no absolute URL (no `//` at all;
   * the tile base comes from the page). Unlike suggest.js it may say `http`: it checks a website's scheme.
   */
  @Test
  fun mapScriptIsPinnedAndNamesNoOtherOrigin() {
    val bytes = resource("static/js/map.js")
    val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(bytes))
    assertEquals(MAP_JS_SHA384, sri, "map.js changed: review it, then update the pin")
    val js = String(bytes, Charsets.UTF_8)
    for (forbidden in listOf("//", "eval", "innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "DOMParser", "new Function")) {
      assertFalse(forbidden in js, forbidden)
    }
    assertTrue("textContent" in js && "\"vg:pick\"" in js, "builds text nodes and hands picks to suggest.js")
    // The selection contract with suggest.js: its events, the runtime layers and the dimmed pin strokes.
    for (name in listOf("vg:focus", "vg:clear", "vg-places-selected", "vg-pick-point", "circle-stroke-opacity")) {
      assertTrue("\"$name\"" in js, name)
    }
  }

  /** The basemap style, its glyphs and their licence are the pinned files (see `static/map/README.txt`), served from `/static`. */
  @Test
  fun mapStyleAndGlyphsAreThePinnedFiles() = testApplication {
    for ((name, pin) in MAP_FILES) {
      val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(resource("static/map/$name")))
      assertEquals(pin, sri, "$name changed: review it, then update the pin")
    }
    assertTrue("Open Font License" in String(resource("static/map/fonts/OFL.txt"), Charsets.UTF_8))
    val fonts = setOf("Noto Sans Regular", "Noto Sans Medium")
    for ((file, lang) in listOf("style.json" to "de", "style.en.json" to "en")) {
      val style = String(resource("static/map/$file"), Charsets.UTF_8)
      // No sprite, glyphs from this site only, all three sources from the tile base; only the shipped fonts.
      assertFalse("\"sprite\"" in style || "icon-image" in style, "no sprite")
      assertTrue("\"glyphs\":\"PP_ORIGIN/static/map/fonts/{fontstack}/{range}.pbf\"" in style, "glyphs")
      for (source in listOf("overview", "basemap", "places")) assertTrue("pmtiles://PP_TILES/$source.pmtiles" in style, "source $source")
      assertEquals(3, Regex("://").findAll(style).count(), "no other URL")
      // The overview layers sit right above the background and below every detail layer, so detail wins.
      val ids = Regex("\"id\":\"([^\"]+)\"").findAll(style).map { it.groupValues[1] }.toList()
      val overview = ids.drop(1).takeWhile { it.startsWith("ov_") }
      assertEquals("background", ids.first(), "$file background first")
      assertTrue(overview.isNotEmpty() && ids.count { it.startsWith("ov_") } == overview.size, "$file ov_ layers directly after background")
      assertEquals(overview.size, Regex("\"source\":\"overview\"").findAll(style).count(), "$file only ov_ layers read the overview")
      assertEquals(fonts, Regex("\"(Noto Sans [A-Za-z ]+)\"").findAll(style).map { it.groupValues[1] }.toSet())
      assertTrue("\"name:$lang\"" in style, "$file labels in $lang")
      if (lang == "en") assertFalse("\"name:de\"" in style, "$file has no German names")
    }
    install(t)
    for (font in fonts) {
      for (range in listOf("0-255", "256-511")) {
        val path = "/static/map/fonts/${font.replace(" ", "%20")}/$range.pbf"
        val response = client.get(path)
        assertEquals(HttpStatusCode.OK, response.status, path)
        assertTrue(resource("static/map/fonts/$font/$range.pbf").contentEquals(response.readRawBytes()), path)
        assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      }
    }
    val json = client.get("/static/map/style.json")
    assertEquals(ContentType.Application.Json, ContentType.parse(json.headers[HttpHeaders.ContentType]!!).withoutParameters())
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
    // It moves the hero map on a pick and resets it on an edit, "Back" or a bfcache restore.
    for (name in listOf("vg:focus", "vg:clear")) {
      assertTrue("\"$name\"" in js, name)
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
  fun vendoredLibrariesAreServedWithTheRightTypeAndHeaders() = testApplication {
    install(t)
    for (name in VENDOR.keys) {
      val path = "/static/vendor/$name"
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      val type = ContentType.parse(response.headers[HttpHeaders.ContentType]!!).withoutParameters()
      assertEquals(if (name.endsWith(".css")) ContentType.Text.CSS else ContentType.Text.JavaScript, type, path)
      assertEquals(listOf(PUBLIC_CSP), response.headers.getAll("Content-Security-Policy"), path)
      assertNull(response.headers[HttpHeaders.SetCookie], path)
    }
  }

  /** MapLibre GL JS 6.22.0 (ES modules) and PMTiles 4.5.0, copied unchanged from npm, with their licences. */
  @Test
  fun vendoredLibrariesAreThePinnedFiles() {
    for ((name, pin) in VENDOR + ("LICENSES.txt" to VENDOR_LICENSES_SHA384)) {
      val sri = "sha384-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-384").digest(resource("static/vendor/$name")))
      assertEquals(pin, sri, "$name changed: review it, then update the pin")
    }
  }

  @Test
  fun vendoredScriptsNeverEvaluateStrings() {
    for (name in VENDOR.keys.filter { it.endsWith(".js") || it.endsWith(".mjs") }) {
      /* The worker's fallback for classic workers (importScripts) calls globalThis.eval; the module worker
         never reaches it and the CSP has no 'unsafe-eval'. It is the only occurrence allowed. */
      val text = resource("static/vendor/$name").decodeToString().replace("globalThis.eval(n)", "")
      assertFalse(text.contains("eval("), "$name uses eval(")
      assertFalse(text.contains("new Function("), "$name uses new Function(")
    }
  }

  @Test
  fun stylesheetsLoadNothingFromOtherOrigins() {
    val remoteUrl = Regex("""url\(\s*["']?\s*(https?:|//)""", RegexOption.IGNORE_CASE)
    for (path in listOf("static/css/bootstrap.min.css", "static/css/app.css", "static/css/fonts.css", "static/vendor/maplibre-gl.css")) {
      val css = String(resource(path), Charsets.UTF_8)
      assertFalse(remoteUrl.containsMatchIn(css), path)
      assertFalse("@import" in css, path)
    }
  }

  @Test
  fun appClassNamesAreNotBootstrapSelectors() {
    val bootstrap = String(resource("static/css/bootstrap.min.css"), Charsets.UTF_8)
    for (name in listOf("vg-placeholder", "vg-actions", "vg-progress", "vg-nav", "vg-hero", "vg-hero-card", "vg-form", "vg-steps", "vg-vision", "vg-points", "vg-status", "vg-prose", "vg-narrow", "vg-skip", "vg-stats", "vg-stat", "vg-stat-value", "vg-stat-label", "vg-stat-link", "vg-listing", "vg-note", "vg-status-icon", "vg-status-ok", "vg-status-warn", "vg-status-error", "vg-suggest", "vg-suggest-list", "vg-suggest-item", "vg-suggest-active", "vg-suggest-name", "vg-suggest-meta", "vg-suggest-none", "vg-pick-stage", "vg-pick-step", "vg-basket", "vg-basket-items", "vg-basket-add", "vg-basket-next", "vg-back", "vg-picked", "vg-sheet", "vg-details", "vg-match", "vg-empty", "vg-brand", "vg-brand-tld", "vg-mainnav", "vg-footer", "vg-footer-links", "vg-display", "vg-eyebrow", "vg-lead", "vg-accent", "vg-how", "vg-step", "vg-step-num", "vg-numbers", "vg-numbers-head", "vg-numbers-note", "vg-bar-block", "vg-bar-label", "vg-bar", "vg-bar-seg", "vg-bar-replied", "vg-bar-open", "vg-bar-none", "vg-bar-legend", "vg-bar-dot", "vg-vision-card", "vg-invitation", "vg-businesses", "vg-business-card", "vg-business-text", "vg-business-links", "vg-pill", "vg-pill-dark", "vg-pill-light", "vg-map", "vg-map-frame", "vg-map-canvas", "vg-map-hover", "vg-map-legend", "vg-map-dot", "vg-map-dot-none", "vg-map-dot-asked", "vg-map-dot-listed", "vg-map-status", "vg-map-off", "vg-map-attrib", "hp", "token", "mail-preview") + (0..100).map { "vg-pct-$it" }) {
      assertFalse(Regex("""\.${Regex.escape(name)}(?![\w-])""").containsMatchIn(bootstrap), name)
    }
  }

  private companion object {

    /** Bootstrap 5.3.9 `dist/css/bootstrap.min.css`, the SRI hash published on getbootstrap.com. */
    const val SUGGEST_JS_SHA384 = "sha384-RdxeVW2CpcsjM9e75u1RHxBsVbZ287F5ts9wno+cVWeTeh+aP47Yt9RdCpTDk0PO"

    const val MAP_JS_SHA384 = "sha384-ZtevFQly3EVElUgKuc54+HveAwmoZCQWzTb1qyzMlZRj8YyvYJmxWOUQQlU0a5bt"

    /** `static/map/` file to SHA-384: the generated style, the glyph ranges (protomaps/basemaps-assets) and their licence. */
    val MAP_FILES = mapOf(
      "style.json" to "sha384-JRnBr23MNKcJfjk8lgaIybSasqNh8FNfidsIGVaiySLbtpZHAb4ddL2j0XK0mkor",
      "style.en.json" to "sha384-yqt9vQQcLgcOBPkkraQpaMvIMWar4yNqq17uass42yCK4a/QEiOiY3i7DgutrfaO",
      "fonts/Noto Sans Regular/0-255.pbf" to "sha384-FjHEFFH28lL/4wsb1N0ZTA15vKVKx+ANN9uUp95x5T+P/imyj0cC7KRXl7UzIBRH",
      "fonts/Noto Sans Regular/256-511.pbf" to "sha384-Hv/Jc7siGSKYD2Kk7GZLMd8P22Xd5jB77RMll124ZhyWHFHQmHHqVTvQyMhjg7eA",
      "fonts/Noto Sans Medium/0-255.pbf" to "sha384-tmFjGdd1KAy/rADxcSPG19LR8mc8yR3lWeGt+Z6pPhfRP6j/sPEbj4n3BVpC6iP5",
      "fonts/Noto Sans Medium/256-511.pbf" to "sha384-ZpSHzOkBb00RcTZWCZJa27qy9f/eTy1eLynywcQcLAilwU87vqAOVU+wAUJr4mOW",
      "fonts/OFL.txt" to "sha384-wymZC7wopvna5OncYBmtaHQUX5E8t+fQZGzbYNUuXejbUFl0vxNU+YQIExhoJRC/",
    )

    const val SUGGEST_JS_CONTENT_TYPE = "text/javascript; charset=UTF-8"

    /** `static/fonts/` file to SHA-384 (copied unchanged from the design export, 2026-12-13). */
    val FONTS = mapOf(
      "inter-latin.woff2" to "sha384-l57jLPkGd3NyrviZfa0flgJ+2U+e5QocS3pzEll5tZqumAbiTgpehL+8a2mj4s8N",
      "inter-latin-ext.woff2" to "sha384-1P2LB+1YOiPlBo/f9/KSBdM9tQaJgAooIaXSOa7A/laQ07u/fkQXt017Joa5W1DF",
      "space-grotesk-latin.woff2" to "sha384-5ka7uUYPauypOmSZPVarzvR5rwi2fhVFebWoid3t7KFp1spGccF6F27Y9otL2HtL",
      "space-grotesk-latin-ext.woff2" to "sha384-3dO7ELEaxeKMBOnE1pET4Oy8S/ObE7XB48OIVBeb9XiT4W7X8U5jYUyYs5nFw2Cf",
    )

    const val FONT_LICENSES_SHA384 = "sha384-R/9J5iut6blZ/XwVBK3OlJMpCRSEYA/6hReLi3J0RqQxlT6ucMRa0cM2UMC3wG7A"

    /** `static/vendor/` file to SHA-384. */
    val VENDOR = mapOf(
      "maplibre-gl.mjs" to "sha384-b/+WndgAfRx18rL8sxDgBQxaX8wwW5DoPPgbnWVjMsnTEEEIQYduyRhrDkAJRZmj",
      "maplibre-gl-worker.mjs" to "sha384-Tn2t8J83he9JYuGmgZ+EfG2zKMMSR4G0aeEly77McqDiUiAlhUKOBvJM0lGKy7bj",
      "maplibre-gl.css" to "sha384-JF+nm1xJ1Wse+O5mj+7zpKoPWmNhYx6UJf/zX+dqkO6GfbdjW/xnduVFSSPStPdA",
      "pmtiles.js" to "sha384-pbKNZbDshUsLnZMIVsn/t+j3xEY9PGfuX5Z22l5rcy/obXz3EwaMx1F5d9sRsJMn",
    )

    const val VENDOR_LICENSES_SHA384 = "sha384-2Bl9OzYlBN/PrYYF2ryv4s80r+gzQxuObFOe68OLcdjCMcmD31+PbJ+aST2DCFEU"

    const val BOOTSTRAP_SRI = "sha384-yEPZ7jP9S0QKiUQ0m3jjsO4ProIW7wvR9gXkI7JOGa2XVsw53Yke2bsdkBbjmmiX"
  }
}
