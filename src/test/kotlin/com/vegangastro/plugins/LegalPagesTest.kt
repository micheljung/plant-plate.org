package com.vegangastro.plugins

import com.vegangastro.support.TestModule
import com.vegangastro.support.install
import com.vegangastro.support.submit
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** AC 17: legal routes with a marked placeholder, linked from the footer of every page. */
class LegalPagesTest {
  private val t = TestModule("RATE_LIMIT_PER_HOUR" to "100")

  @AfterTest
  fun tearDown() = t.close()

  private fun assertFooter(body: String, label: String) {
    val footer = Regex("<footer>.*</footer>", RegexOption.DOT_MATCHES_ALL).find(body)?.value ?: ""
    assertTrue("href=\"/impressum\"" in footer && "href=\"/privacy\"" in footer, label)
  }

  @Test
  fun legalPagesHaveAPlaceholder() = testApplication {
    install(t)
    for ((path, title) in listOf("/impressum" to "Impressum", "/privacy" to "Datenschutz / Privacy")) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      val body = response.bodyAsText()
      assertTrue("<h1>$title</h1>" in body, path)
      assertTrue("PLATZHALTER / PLACEHOLDER" in body, path)
      assertFooter(body, path)
    }
  }

  @Test
  fun everyPageHasTheFooter() = testApplication {
    install(t)
    assertFooter(client.get("/").bodyAsText(), "landing")
    assertFooter(submit("a@restaurant.ch").bodyAsText(), "queued")
    assertFooter(submit("a@restaurant.ch").bodyAsText(), "already contacted")
    assertFooter(submit("bad").bodyAsText(), "invalid")
    assertFooter(submit("b@restaurant.ch", headers = mapOf("Origin" to "null")).bodyAsText(), "forbidden")
  }
}
