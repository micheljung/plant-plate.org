package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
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

/** AC 14: the tips pages `{{Website-URL}}` links to when `WEBSITE_URL` is unset. */
class TipsTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  @Test
  fun tipsPagesAreSelfContainedPlaceholdersInTheirLanguage() = testApplication {
    install(t)
    for (language in listOf("de", "en")) {
      val response = client.get("/tips/$language")
      assertEquals(HttpStatusCode.OK, response.status, language)
      assertNull(response.headers[HttpHeaders.SetCookie], language)
      val body = response.bodyAsText()
      assertTrue("<html lang=\"$language\">" in body, language)
      assertTrue("PLATZHALTER / PLACEHOLDER" in body, language)
      assertTrue("href=\"/privacy\"" in body, language)
      for (external in listOf("<script", "src=\"http")) assertFalse(external in body, "$language: $external")
      // Only the app's own /static/ stylesheets may be linked.
      for (link in Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(body).map { it.value }) {
        assertTrue("rel=\"stylesheet\"" in link && Regex("\\bhref=\"/static/[^\"/][^\"]*\"").containsMatchIn(link), "$language: $link")
        assertFalse("href=\"//" in link || "href=\"http" in link.lowercase(), "$language: $link")
      }
    }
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
