package com.plantplate.plugins

import com.plantplate.support.TestModule
import com.plantplate.support.install
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC 14: the tips pages `{{Website-URL}}` links to when `WEBSITE_URL` is unset (German still a placeholder). */
class TipsTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun tipsPagesAreSelfContainedInTheirLanguage() = testApplication {
    install(t)
    for (language in listOf("de", "en")) {
      val response = client.get("/tips/$language")
      assertEquals(HttpStatusCode.OK, response.status, language)
      assertNull(response.headers[HttpHeaders.SetCookie], language)
      val body = response.bodyAsText()
      assertTrue("<html lang=\"$language\">" in body, language)
      // The German copy is still to come; the English page carries the article.
      assertEquals(language == "de", "PLATZHALTER" in body, language)
      // The page's own language drives the shell: links carry it on, the switcher leads to the other tips page.
      assertTrue("href=\"/privacy?lang=$language\"" in body, language)
      val other = if (language == "de") "en" else "de"
      val nav = body.substringAfter("<nav").substringBefore("</nav>")
      assertTrue(Regex("<a href=\"/tips/$other\"[^>]*hreflang=\"$other\"").containsMatchIn(nav), "$language: $nav")
      assertTrue(Regex("<a href=\"/tips/$language\"[^>]*active").containsMatchIn(nav), "$language: $nav")
      val switcher = Regex("<a\\b[^>]*\\bhreflang=\"(de|en)\"[^>]*>").findAll(nav).map { it.value }.toList()
      assertEquals(2, switcher.size, "$language: $nav")
      for (link in switcher) assertFalse("?lang=" in link, "$language: the switcher does not use ?lang on tips pages")
      for (external in listOf("<script", "src=\"http")) assertFalse(external in body, "$language: $external")
      // Only the app's own /static/ stylesheets may be linked.
      for (link in Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(body).map { it.value }) {
        assertTrue("rel=\"stylesheet\"" in link && Regex("\\bhref=\"/static/[^\"/][^\"]*\"").containsMatchIn(link), "$language: $link")
        assertFalse("href=\"//" in link || "href=\"http" in link.lowercase(), "$language: $link")
      }
    }
  }

  @Test
  fun englishTipsPageCarriesTheArticle() = testApplication {
    install(t)
    val body = client.get("/tips/en").bodyAsText()
    assertTrue("<title>7 Essential Tips for Adding Plant-Based and Vegetarian Options to Your Menu</title>" in body)
    assertTrue(Regex("<h1\\b[^>]*>7 Essential Tips for Adding Plant-Based and Vegetarian Options to Your Menu</h1>").containsMatchIn(body))
    assertTrue("The Benefits of Adding Plant-Based Dishes to Your Menu" in body)
    val tips = Regex(">#(\\d): [^<]+</h2>").findAll(body).map { it.groupValues[1] }.toList()
    assertEquals((1..7).map { it.toString() }, tips)
    assertFalse("<a href=\"http" in body, "no external links")
  }

  @Test
  fun tipsRedirectsToGermanAndUnknownLanguagesAreNotFound() = testApplication {
    install(t)
    val noRedirects = createClient { followRedirects = false }
    val redirect = noRedirects.get("/tips")
    assertEquals(HttpStatusCode.Found, redirect.status)
    assertEquals("/tips/de", redirect.headers[HttpHeaders.Location])
    assertEquals(HttpStatusCode.NotFound, client.get("/tips/fr").status)
  }
}
