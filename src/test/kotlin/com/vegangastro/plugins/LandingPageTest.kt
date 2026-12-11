package com.vegangastro.plugins

import com.vegangastro.outreach.SubmitResult
import com.vegangastro.outreach.TerminalFailure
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** AC 1 and AC 13. */
class LandingPageTest {
  private val t = TestModule()

  @AfterTest
  fun tearDown() = t.close()

  private fun tag(body: String, name: String, nameAttr: String): String =
    assertNotNull(Regex("<$name\\b[^>]*name=\"$nameAttr\"[^>]*>").find(body), "<$name name=$nameAttr>").value

  @Test
  fun formHasNameCityCountryLanguageAndHoneypot() = formFields(t)

  @Test
  fun formIsTheSameWithAdminConfigured() {
    TestModule(
      "OIDC_ISSUER" to "https://id.vegan-gastro.test",
      "OIDC_CLIENT_ID" to "vegan-gastro",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    ).use { admin -> formFields(admin) }
  }

  private fun formFields(module: TestModule) = testApplication {
    install(module)
    val response = client.get("/")
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.bodyAsText()

    tag(body, "input", "name")
    tag(body, "input", "city")
    assertTrue("<option value=\"CH\" selected=\"selected\">" in body, body)
    assertTrue("<option value=\"DE\">" in body, body)
    assertFalse("emailAddress" in body, "no e-mail input")
    assertFalse("type=\"email\"" in body, "no e-mail input type")
    tag(body, "select", "country")
    tag(body, "select", "language")
    // Endonyms; the UI language (English by default) is preselected.
    assertTrue("<option value=\"de\">Deutsch</option>" in body, body)
    assertTrue("<option value=\"en\" selected=\"selected\">English</option>" in body, body)

    val honeypot = tag(body, "input", "website")
    assertTrue("tabindex=\"-1\"" in honeypot, honeypot)
    assertTrue("autocomplete=\"off\"" in honeypot, honeypot)
    val wrapper = assertNotNull(Regex("<div[^>]*>\\s*<label>[^<]*<input[^>]*name=\"website\"").find(body)).value
    assertTrue("aria-hidden=\"true\"" in wrapper && "left: -10000px" in wrapper, wrapper)

    assertTrue("action=\"/lookup\"" in body && "method=\"post\"" in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
  }

  @Test
  fun previewsShowRawTokensInBothLanguages() = testApplication {
    install(t)
    val body = client.get("/").bodyAsText()
    // The UI language's mail first, the other one folded into <details>; labels in the UI language.
    assertEquals(2, Regex("<h2>Preview</h2>").findAll(body).count())
    val details = body.substringAfter("<details", "").substringBefore("</details>")
    assertTrue("An idea for your menu" in body.substringBefore("<details"))
    assertTrue("Eine Idee für Ihre Speisekarte" in details && "Show the e-mail in German" in details)
    assertTrue("lang=\"de\"" in details && "lang=\"en\"" in body)
    for (token in listOf("{{Website-URL}}", "{{Verzeichnis-URL}}", "{{Upload-URL}}", "{{Absendername}}", "{{Initiativenname}}")) {
      assertTrue(token in body, token)
    }
    for (value in listOfNotNull(t.config.websiteUrl, t.config.directoryUrl, t.config.uploadBaseUrl, t.config.senderName)) {
      assertTrue(value !in body, value)
    }
    // With WEBSITE_URL unset the mail links the tips page; the preview still shows the token.
    assertTrue("/tips/" !in body, "tips URL in place of {{Website-URL}}")
  }

  @Test
  fun counterEqualsSentRows() = testApplication {
    install(t)
    suspend fun counter() = assertNotNull(Regex("id=\"sent-count\">(\\d+)<").find(client.get("/").bodyAsText())).groupValues[1]
    assertEquals("0", counter())

    for (a in listOf("a@r1.ch", "b@r2.ch", "c@r3.ch", "d@r4.ch")) assertEquals(SubmitResult.Queued, t.repo.submit(a, "de"))
    suspend fun id(a: String) = assertNotNull(t.repo.findByAddress(a)).id
    t.repo.claim(id("a@r1.ch")); t.repo.markSent(id("a@r1.ch"))
    t.repo.claim(id("b@r2.ch")); t.repo.markSent(id("b@r2.ch"))
    t.repo.claim(id("c@r3.ch")) // sending: not counted
    t.repo.markFailed(id("d@r4.ch"), TerminalFailure.PostData) // failed: not counted
    assertEquals("2", counter())
    // A pixel load changes neither the status nor the counter.
    assertTrue(t.repo.markOpened(assertNotNull(t.repo.findByAddress("a@r1.ch")?.pixel_token)))
    assertTrue(t.repo.markOpened(assertNotNull(t.repo.findByAddress("c@r3.ch")?.pixel_token)))
    assertEquals("2", counter())
  }
}
