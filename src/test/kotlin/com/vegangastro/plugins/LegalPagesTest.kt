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
  fun privacyPageFollowsTheReadReceiptSwitch() {
    val off = "Wir erfassen nicht, ob eine E-Mail geöffnet wurde. / We do not record whether an e-mail was opened."
    val on = "The time the e-mail was first opened, recorded through an image in the e-mail."
    for ((module, enabled) in listOf(t to false, TestModule("READ_RECEIPT_ENABLED" to "true") to true)) {
      try {
        testApplication {
          install(module)
          val body = client.get("/privacy").bodyAsText()
          assertTrue("Gespeicherte Daten / Stored data" in body)
          assertTrue("No visitor IP address and no user agent." in body)
          assertEquals(enabled, on in body, "on line, enabled=$enabled")
          assertEquals(!enabled, off in body, "off line, enabled=$enabled")
        }
      } finally {
        if (module !== t) module.close()
      }
    }
  }

  @Test
  fun privacyPageListsCandidateDataOnlyWithAdmin() {
    val line = "To find restaurants we store publicly available details"
    val admin = arrayOf(
      "OIDC_ISSUER" to "https://id.vegan-gastro.test",
      "OIDC_CLIENT_ID" to "vegan-gastro",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    for ((module, enabled) in listOf(t to false, TestModule(*admin) to true)) {
      try {
        testApplication {
          install(module)
          val body = client.get("/privacy").bodyAsText()
          assertEquals(enabled, line in body, "candidate line, admin=$enabled")
          assertTrue("PLATZHALTER / PLACEHOLDER" in body)
        }
      } finally {
        if (module !== t) module.close()
      }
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
