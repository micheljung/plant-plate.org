package com.plantplate.plugins

import com.plantplate.discovery.Country
import com.plantplate.outreach.SubmitResult
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.SUGGEST_SCRIPT_TAG
import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.lookup
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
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
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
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
    // The mail language is chosen per match on the matches page, not here.
    assertFalse("name=\"language\"" in body, body)

    val honeypot = tag(body, "input", "website")
    assertTrue("tabindex=\"-1\"" in honeypot, honeypot)
    assertTrue("autocomplete=\"off\"" in honeypot, honeypot)
    val wrapper = assertNotNull(Regex("<div[^>]*>\\s*<label>[^<]*<input[^>]*name=\"website\"").find(body)).value
    assertTrue("aria-hidden=\"true\"" in wrapper && "left: -10000px" in wrapper, wrapper)

    assertTrue("action=\"/lookup\"" in body && "method=\"post\"" in body)
    assertTrue("href=\"/impressum\"" in body && "href=\"/privacy\"" in body)
  }

  @Test
  fun nameFieldIsAComboboxWithAnEmptyPickField() = testApplication {
    install(t)
    val body = client.get("/").bodyAsText()
    val name = tag(body, "input", "name")
    for (attribute in listOf("role=\"combobox\"", "aria-autocomplete=\"list\"", "aria-expanded=\"false\"", "aria-controls=\"vg-suggest-list\"", "autocomplete=\"off\"")) {
      assertTrue(attribute in name, "$attribute in $name")
    }
    val osm = tag(body, "input", "osm")
    assertTrue("type=\"hidden\"" in osm && "autocomplete=\"off\"" in osm, osm)
    assertFalse("value=" in osm, osm)
    val list = assertNotNull(Regex("<ul\\b[^>]*id=\"vg-suggest-list\"[^>]*>").find(body)).value
    assertTrue("role=\"listbox\"" in list && "hidden" in list, list)
    assertTrue(Regex("<div\\b[^>]*id=\"vg-suggest-status\"[^>]*aria-live=\"polite\"").containsMatchIn(body), "live region")
    // The endpoint and the dropdown's strings come from the server, in the UI language.
    assertTrue("data-vg-suggest=\"/suggest\"" in body, body)
    assertTrue("data-vg-msg-results=\"{n} suggestions" in body, body)
    val german = client.get("/?lang=de").bodyAsText()
    assertTrue("data-vg-suggest=\"/suggest?lang=de\"" in german, german)
    assertTrue("data-vg-country-ch=\"Schweiz\"" in german, german)
    // Without the script the old form is complete: town still required, no data-vg-reveal.
    assertTrue("required" in tag(body, "input", "city"))
    assertFalse("data-vg-reveal" in body, "reveal only in the resolve fallback")
  }

  /**
   * Every `data-vg-*` key that `suggest.js` reads from the form exists on the rendered form, in both
   * UI languages: literal keys, `text("x")` (`data-vg-msg-x`) and the per-country prefix.
   */
  @Test
  fun everyDataKeyTheScriptReadsIsOnTheForm() = testApplication {
    install(t)
    val js = assertNotNull(javaClass.classLoader.getResourceAsStream("static/js/suggest.js")).use { String(it.readBytes(), Charsets.UTF_8) }
    val keys = buildSet {
      Regex("""form\.getAttribute\("(data-vg-[a-z-]*[a-z])"\)""").findAll(js).forEach { add(it.groupValues[1]) }
      Regex("""text\("([a-z-]+)"\)""").findAll(js).forEach { add("data-vg-msg-" + it.groupValues[1]) }
      val prefixes = Regex("""form\.getAttribute\("(data-vg-[a-z-]*-)" \+""").findAll(js).map { it.groupValues[1] }.toList()
      for (prefix in prefixes) {
        if (prefix == "data-vg-msg-") continue // the text() helper, covered above
        Country.entries.forEach { add(prefix + it.iso.lowercase()) }
      }
    }
    assertTrue("data-vg-suggest" in keys && "data-vg-country-ch" in keys && "data-vg-msg-results" in keys && "data-vg-msg-error" in keys, keys.toString())
    val stageKeys = Regex("""stage\.getAttribute\("(data-vg-[a-z-]*[a-z])"\)""").findAll(js).map { it.groupValues[1] }.toSet()
    assertEquals(setOf("data-vg-pick-timeout-ms"), stageKeys)
    for (path in listOf("/?lang=en", "/?lang=de")) {
      val body = client.get(path).bodyAsText()
      val form = assertNotNull(Regex("<form\\b[^>]*>").find(body)).value
      for (key in keys) assertTrue(Regex("\\s${Regex.escape(key)}=\"[^\"]+\"").containsMatchIn(form), "$path: $key missing on $form")
      val stage = assertNotNull(Regex("<div\\b[^>]*id=\"vg-pick-stage\"[^>]*>").find(body)).value
      for (key in stageKeys) assertTrue(Regex("\\s${Regex.escape(key)}=\"[^\"]+\"").containsMatchIn(stage), "$path: $key missing on $stage")
    }
  }

  /** The pick stage: hidden, focusable, the client timeout, the progress, its own live region and an empty result. */
  @Test
  fun pickStageFollowsTheFormInBothLanguages() = testApplication {
    install(t)
    for ((path, label, error) in listOf(
      Triple("/?lang=en", "Looking up the contact address …", "The search did not work. Please search again."),
      Triple("/?lang=de", "Wir suchen die Kontaktadresse …", "Die Suche hat nicht geklappt. Bitte erneut suchen."),
    )) {
      val body = client.get(path).bodyAsText()
      val stage = assertNotNull(Regex("<div\\b[^>]*id=\"vg-pick-stage\"[^>]*>").find(body), path).value
      for (attribute in listOf("class=\"vg-pick-stage vg-narrow", "hidden", "tabindex=\"-1\"")) assertTrue(attribute in stage, "$path: $attribute in $stage")
      // LOOKUP_TIMEOUT_SECONDS (default 25) plus 5 s.
      assertEquals(t.config.lookupTimeout.plusSeconds(5).toMillis(), 30_000L)
      assertTrue("data-vg-pick-timeout-ms=\"30000\"" in stage, stage)
      assertTrue(body.indexOf("id=\"vg-pick-stage\"") > body.indexOf("</form>"), "the stage is a sibling after the form")
      val inside = body.substringAfter(stage).substringBefore("<script")
      assertTrue(Regex("<div\\b[^>]*id=\"vg-pick-progress\"").containsMatchIn(inside), path)
      assertTrue("<label class=\"form-label\" for=\"vg-pick-bar\">$label</label>" in inside, "$path: $inside")
      val progress = assertNotNull(Regex("<progress\\b[^>]*>").find(inside), path).value
      for (attribute in listOf("class=\"vg-progress\"", "id=\"vg-pick-bar\"", "max=\"100\"", "value=\"0\"")) assertTrue(attribute in progress, "$attribute in $progress")
      assertFalse("style=" in progress, progress)
      val status = assertNotNull(Regex("<div\\b[^>]*id=\"vg-pick-status\"[^>]*>").find(inside), path).value
      for (attribute in listOf("visually-hidden", "role=\"status\"", "aria-live=\"polite\"")) assertTrue(attribute in status, "$attribute in $status")
      assertTrue(Regex("<div\\b[^>]*id=\"vg-pick-result\"[^>]*hidden[^>]*></div>").containsMatchIn(inside), "$path: empty result in $inside")
      val form = assertNotNull(Regex("<form\\b[^>]*>").find(body)).value
      assertTrue("data-vg-msg-error=\"$error\"" in form, "$path: $form")
      for (text in listOf(label, error)) {
        for (forbidden in listOf("estaurant", "@", "null", "/tips/", "<script", "url(", "@import")) assertFalse(forbidden in text, "$forbidden in $text")
      }
    }
  }

  @Test
  fun scriptOnlyWhenSuggestionsAreEnabled() {
    testApplication {
      install(t)
      val body = client.get("/").bodyAsText()
      assertEquals(1, Regex("<script\\b").findAll(body).count(), body)
      assertTrue(SUGGEST_SCRIPT_TAG in body, body)
    }
    for (off in listOf("SUGGEST_GLOBAL_PER_HOUR", "LOOKUP_GLOBAL_PER_HOUR")) {
      TestModule(off to "0").use { module ->
        testApplication {
          install(module)
          val body = client.get("/").bodyAsText()
          assertFalse("<script" in body, off)
          assertFalse("vg-pick-stage" in body, "no stage without the script: $off")
          // The form itself does not change shape.
          tag(body, "input", "osm")
          tag(body, "input", "city")
        }
      }
    }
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
    for (value in listOfNotNull(t.config.websiteUrl, t.config.senderName)) {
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
  /** The three counter pills of [body]: id to (count, the label text after the badge, the link or null). */
  private fun counters(body: String): Map<String, Triple<Long, String, String?>> =
    Regex("""<span class="vg-counter">(?:<a href="([^"]*)">)?<span class="badge text-bg-success" id="([a-z-]+)">(\d+)</span> ([^<]*)""")
      .findAll(body)
      .associate { it.groupValues[2] to Triple(it.groupValues[3].toLong(), it.groupValues[4], it.groupValues[1].ifEmpty { null }) }

  @Test
  fun countersShowSentCatalogueAndNoReactionAndLinkTheLists() = testApplication {
    install(t)
    val approved = t.sentBusiness("a@zq8-approved.ch", "Approved")
    assertTrue(t.submissions.submit(approved.upload_token, null, null))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single().id))
    t.sentBusiness("b@zq8-silent.ch", "Silent")
    t.sentBusiness("c@zq8-legacy.ch", name = null)
    t.clock.advance(Duration.ofDays(30))

    val en = counters(client.get("/").bodyAsText())
    assertEquals(listOf("sent-count", "catalogue-count", "no-reaction-count"), en.keys.toList())
    assertEquals(Triple(3L, "restaurants have been contacted", null), en["sent-count"])
    assertEquals(Triple(1L, "businesses with vegan options in the directory", "/catalogue"), en["catalogue-count"])
    assertEquals(Triple(1L, "businesses with no reply received", "/no-reaction"), en["no-reaction-count"])
    val de = counters(client.get("/?lang=de").bodyAsText())
    assertEquals(Triple(1L, "Betriebe mit veganem Angebot im Verzeichnis", "/catalogue?lang=de"), de["catalogue-count"])
    assertEquals(Triple(1L, "Betriebe ohne Rückmeldung", "/no-reaction?lang=de"), de["no-reaction-count"])
    for (label in listOf(en, de).flatMap { it.values }.filter { it.third != null }.map { it.second }) {
      assertFalse("estaurant" in label, label)
    }
    // The counts equal the list totals.
    for ((path, id) in listOf("/catalogue" to "catalogue-count", "/no-reaction" to "no-reaction-count")) {
      val rows = Regex("<li class=\"list-group-item\">").findAll(client.get(path).bodyAsText()).count()
      assertEquals(en.getValue(id).first, rows.toLong(), path)
    }
  }

  @Test
  fun resolveFallbackShowsTheSameCounters() = testApplication {
    install(t)
    t.sentBusiness("b@zq8-silent.ch", "Silent")
    t.clock.advance(Duration.ofDays(30))
    t.placeSource.lockHeld = true
    val fallback = lookup(city = null, country = null, osm = "N1")
    assertEquals(HttpStatusCode.ServiceUnavailable, fallback.status)
    val shown = counters(fallback.bodyAsText())
    assertEquals(listOf(1L, 0L, 1L), shown.values.map { it.first })
    assertEquals(counters(client.get("/").bodyAsText()), shown)
  }
}
