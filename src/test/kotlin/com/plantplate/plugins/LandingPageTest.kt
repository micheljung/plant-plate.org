package com.plantplate.plugins

import com.plantplate.support.PROOF_PHOTO
import com.plantplate.support.approve
import com.plantplate.discovery.Country
import com.plantplate.outreach.TerminalFailure
import com.plantplate.support.MAP_SCRIPT_TAGS
import com.plantplate.support.SUGGEST_SCRIPT_TAG
import com.plantplate.support.TestModule
import com.plantplate.support.install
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
  fun formHasNameOsmAndHoneypot() = formFields(t)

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
    val osm = tag(body, "input", "osm")
    assertTrue("type=\"hidden\"" in osm, osm)
    // Name only: no town, no country, no fallback fields.
    assertFalse("name=\"city\"" in body || "id=\"city\"" in body, body)
    assertFalse("name=\"country\"" in body || "id=\"country\"" in body || "<select" in body, body)
    assertFalse("vg-place-fields" in body || "data-vg-reveal" in body || "data-vg-msg-fallback" in body, body)
    assertFalse("emailAddress" in body, "no e-mail input")
    assertFalse("type=\"email\"" in body, "no e-mail input type")
    // The mail language is asked after a pick, not here.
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
    assertTrue("data-vg-details=\"/details\"" in body && "data-vg-details=\"/details?lang=de\"" in german, body)
    assertTrue(Regex("""<button type="button" class="vg-back" data-vg-retry="" data-vg-label-place=" Back to the place"><span aria-hidden="true">←</span> Back to search</button>""").containsMatchIn(body), body)
    assertTrue("</span> Zurück zur Suche</button>" in german, german)
    assertTrue("data-vg-suggest=\"/suggest?lang=de\"" in german, german)
    assertTrue("data-vg-country-ch=\"Schweiz\"" in german, german)
    // The messages for a submit without a pick and for failed suggestions, in the UI language.
    assertTrue("data-vg-msg-pick=\"Type the name and choose the place from the suggestion list.\"" in body, body)
    assertTrue("data-vg-msg-unavailable=\"Suggestions are unavailable right now. Please try again later.\"" in body, body)
    assertTrue("data-vg-msg-pick=\"Tippe den Namen und wähle den Betrieb aus der Vorschlagsliste.\"" in german, german)
    assertTrue("data-vg-msg-busy=\"One moment, the previous pick is still loading.\"" in body, body)
    assertTrue("data-vg-msg-busy=\"Bitte einen Moment warten, die Auswahl wird noch geladen.\"" in german, german)
    assertFalse("JavaScript" in body || "JavaScript" in german, "only the no-script page says it")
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
    assertTrue("data-vg-suggest" in keys && "data-vg-country-ch" in keys && "data-vg-msg-results" in keys && "data-vg-msg-error" in keys && "data-vg-msg-busy" in keys, keys.toString())
    val stageKeys = Regex("""stage\.getAttribute\("(data-vg-[a-z-]*[a-z])"\)""").findAll(js).map { it.groupValues[1] }.toSet()
    assertEquals(setOf("data-vg-pick-timeout-ms", "data-vg-label-details"), stageKeys)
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
      Triple("/?lang=en", "Looking up the contact address …", "The search failed. Please try again."),
      Triple("/?lang=de", "Wir suchen die Kontaktadresse …", "Die Suche ist fehlgeschlagen. Bitte versuche es erneut."),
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
      assertTrue("<label class=\"form-label mb-2\" for=\"vg-pick-bar\">$label</label>" in inside, "$path: $inside")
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
  fun scriptAndStageAreAlwaysThere() {
    for (env in listOf(emptyArray(), arrayOf("SUGGEST_GLOBAL_PER_HOUR" to "0"), arrayOf("LOOKUP_GLOBAL_PER_HOUR" to "0"))) {
      TestModule(*env).use { module ->
        testApplication {
          install(module)
          val body = client.get("/").bodyAsText()
          assertEquals(1, Regex("<script\\b").findAll(body).count(), env.toList().toString())
          assertTrue(SUGGEST_SCRIPT_TAG in body, body)
          assertTrue("id=\"vg-pick-stage\"" in body, env.toList().toString())
          tag(body, "input", "osm")
          // Without TILES_BASE_URL the hero has no map: no container, no map script or stylesheet.
          for (absent in listOf("vg-map", "vg-hero-card", "maplibre", "pmtiles", "js/map.js", "data-vg-tiles")) assertFalse(absent in body, absent)
        }
      }
    }
  }

  /**
   * With `TILES_BASE_URL` the hero carries the map after the form and the pick stage: hidden until the
   * script runs, a labelled region with the tile base, the counts and style URLs and every string
   * `map.js` reads, in the UI language; the legend and the attribution as plain HTML; the map
   * stylesheet and, after `suggest.js`, the three map scripts in order.
   */
  @Test
  fun heroMapRendersOnlyWithTilesBaseUrlInBothLanguages() {
    TestModule("TILES_BASE_URL" to "https://tiles.example.org/plant-plate").use { module ->
      testApplication {
        install(module)
        val js = assertNotNull(javaClass.classLoader.getResourceAsStream("static/js/map.js")).use { String(it.readBytes(), Charsets.UTF_8) }
        val keys = Regex("""\btext\("([a-z0-9-]+)"\)""").findAll(js).map { "data-vg-msg-" + it.groupValues[1] }.toSet() +
          Regex("""root\.getAttribute\("(data-vg-[a-z-]*[a-z])"\)""").findAll(js).map { it.groupValues[1] }.toSet()
        assertTrue(keys.containsAll(listOf("data-vg-tiles", "data-vg-counts", "data-vg-style", "data-vg-worker", "data-vg-msg-loading")), keys.toString())
        for ((path, strings) in listOf(
          "/?lang=en" to listOf(
            "aria-label=\"Map of places\"",
          ),
          "/?lang=de" to listOf(
            "aria-label=\"Karte der Betriebe\"",
          ),
        )) {
          val body = client.get(path).bodyAsText()
          val map = assertNotNull(Regex("<div\\b[^>]*id=\"vg-map\"[^>]*>").find(body), path).value
          for (attribute in listOf(
            "class=\"vg-map\"", "hidden", "role=\"region\"", "data-vg-tiles=\"https://tiles.example.org/plant-plate\"",
            "data-vg-counts=\"/map/counts.json\"", "data-vg-style=\"${StaticAssets.url(if (path.endsWith("en")) "map/style.en.json" else "map/style.json")}\"",
            "data-vg-lib=\"${StaticAssets.url("vendor/maplibre-gl.mjs")}\"",
            "data-vg-worker=\"${StaticAssets.url("vendor/maplibre-gl-worker.mjs")}\"",
          ) + strings) {
            assertTrue(attribute in map, "$path: $attribute in $map")
          }
          for (key in keys) assertTrue(Regex("\\s${Regex.escape(key)}=\"[^\"]+\"").containsMatchIn(map), "$path: $key missing on $map")
          for (text in Regex("\\sdata-vg-msg-[a-z0-9-]+=\"([^\"]*)\"").findAll(map).map { it.groupValues[1] }) {
            for (forbidden in listOf("estaurant", "@", "null", "/tips/", "<", "vegan")) assertFalse(forbidden in text.lowercase(), "$path: $forbidden in $text")
          }
          // In the hero, after the form and the pick stage; the canvas, legend and status inside.
          val hero = body.substringAfter("id=\"vg-hero\"").substringBefore("id=\"how\"")
          assertTrue(hero.indexOf("id=\"vg-map\"") > hero.indexOf("id=\"vg-pick-stage\""), path)
          val card = hero.indexOf("class=\"vg-hero-card\"")
          assertTrue(card in 0 until hero.indexOf("id=\"vg-pick-stage\""), path)
          assertTrue(hero.indexOf("id=\"vg-pick-stage\"") < hero.indexOf("id=\"vg-map\""), path)
          val inside = body.substringAfter(map).substringBefore("</section>")
          for (part in listOf("id=\"vg-map-canvas\"", "class=\"vg-map-legend\"", "id=\"vg-map-status\"")) assertTrue(part in inside, "$path: $part")
          assertTrue(Regex("<a href=\"https://www.openstreetmap.org/copyright\" rel=\"noopener noreferrer\">[^<]+</a> \\(ODbL\\) · <a href=\"https://protomaps.com\" rel=\"noopener noreferrer\">Protomaps</a>").containsMatchIn(inside), "$path: attribution")
          // The scripts: suggest.js, then PMTiles and map.js (MapLibre is imported by map.js), nothing else; the map stylesheet once.
          assertEquals(3, Regex("<script\\b").findAll(body).count(), path)
          val positions = (listOf(SUGGEST_SCRIPT_TAG) + MAP_SCRIPT_TAGS).map { tag -> body.indexOf(tag).also { assertTrue(it >= 0, "$path: $tag") } }
          assertEquals(positions.sorted(), positions, "$path: script order")
          assertEquals(1, Regex("<link href=\"${Regex.escape(StaticAssets.url("vendor/maplibre-gl.css"))}\" rel=\"stylesheet\">").findAll(body).count(), path)
          val styles = Regex("<[^>]*\\sstyle=").findAll(body).map { it.value }.toList()
          assertEquals(1, styles.size, "$path: $styles")
        }
      }
    }
  }

  @Test
  fun previewsShowSampleValuesInBothLanguages() = testApplication {
    install(t)
    val body = client.get("/").bodyAsText()
    // The UI language's mail first, the other one folded into <details>; labels in the UI language.
    assertEquals(2, Regex("<h2>Preview</h2>").findAll(body).count())
    val details = body.substringAfter("<details", "").substringBefore("</details>")
    assertTrue("A plant-based dish for my visit?" in body.substringBefore("<details"))
    assertTrue("Ein pflanzliches Gericht für meinen Besuch?" in details && "Show the e-mail in German" in details)
    assertTrue("lang=\"de\"" in details && "lang=\"en\"" in body)
    assertTrue("{{" !in body, "raw token in the preview")
    assertTrue("plant-plate.org/upload/" in body && "plant-plate.org/optout/" in body)
    // The sample count line (3 guests) and the disclosed guest voice, in both languages.
    assertTrue("not alone: 3 guests have already asked." in body.substringBefore("<details") && "a guest" in body.substringBefore("<details"))
    assertTrue("Ich bin nicht allein: 3 Gäste haben schon gefragt." in details && "ein Gast" in details)
    for (value in listOfNotNull(t.config.websiteUrl, t.config.senderName)) {
      assertTrue(value !in body, value)
    }
    // The sample for {{Website-URL}} is not the tips page path the shell tests ban.
    assertTrue("/tips/" !in body, "tips URL in the preview")
  }

  @Test
  fun counterEqualsSentRows() = testApplication {
    install(t)
    suspend fun counter() = assertNotNull(Regex("id=\"sent-count\">(\\d+)<").find(client.get("/").bodyAsText())).groupValues[1]
    assertEquals("0", counter())

    t.seed.sent("a@r1.ch")
    t.seed.sent("b@r2.ch")
    t.seed.sending("c@r3.ch") // sending: not counted
    t.seed.failed("d@r4.ch", TerminalFailure.PostData) // failed: not counted
    assertEquals("2", counter())
    // A pixel load changes neither the status nor the counter.
    assertTrue(t.repo.markOpened(assertNotNull(t.repo.findByAddress("a@r1.ch")?.pixel_token)))
    assertTrue(t.repo.markOpened(assertNotNull(t.repo.findByAddress("c@r3.ch")?.pixel_token)))
    assertEquals("2", counter())
  }
  /** The three stat tiles of [body]: id to (count, the label text, the link or null). */
  private fun counters(body: String): Map<String, Triple<Long, String, String?>> =
    Regex("""<(?:a href="([^"]*)" class="vg-stat vg-stat-link"|div class="vg-stat")>\s*<span class="vg-stat-value" id="([a-z-]+)">(\d+)</span>\s*<span class="vg-stat-label">([^<]*)</span>""")
      .findAll(body)
      .associate { it.groupValues[2] to Triple(it.groupValues[3].toLong(), it.groupValues[4], it.groupValues[1].ifEmpty { null }) }

  @Test
  fun countersShowSentCatalogueAndNoReactionAndLinkTheLists() = testApplication {
    install(t)
    val approved = t.sentBusiness("a@zq8-approved.ch", "Approved")
    assertTrue(t.submissions.submit(approved.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    t.sentBusiness("b@zq8-silent.ch", "Silent")
    t.sentBusiness("c@zq8-legacy.ch", name = null)
    t.clock.advance(Duration.ofDays(30))

    val en = counters(client.get("/").bodyAsText())
    assertEquals(listOf("sent-count", "catalogue-count", "no-reaction-count"), en.keys.toList())
    assertEquals(Triple(3L, "restaurants contacted", null), en["sent-count"])
    assertEquals(Triple(1L, "business in the directory", "/catalogue"), en["catalogue-count"])
    assertEquals(Triple(1L, "business with no reply after 30+ days", "/no-reaction"), en["no-reaction-count"])
    val de = counters(client.get("/?lang=de").bodyAsText())
    assertEquals(Triple(1L, "Betrieb im Verzeichnis", "/catalogue?lang=de"), de["catalogue-count"])
    assertEquals(Triple(1L, "Betrieb ohne Rückmeldung nach 30+ Tagen", "/no-reaction?lang=de"), de["no-reaction-count"])
    for (label in listOf(en, de).flatMap { it.values }.filter { it.third != null }.map { it.second }) {
      assertFalse("estaurant" in label, label)
    }
    // The counts equal the list totals.
    for ((path, id) in listOf("/catalogue" to "catalogue-count", "/no-reaction" to "no-reaction-count")) {
      val rows = Regex("<li class=\"list-group-item\">").findAll(client.get(path).bodyAsText()).count()
      assertEquals(en.getValue(id).first, rows.toLong(), path)
    }
  }

  /** AC 1: the sections in the agreed order, each id once; the main nav anchors land on them. */
  @Test
  fun sectionsComeInTheAgreedOrder() = testApplication {
    install(t)
    val ids = listOf("vg-hero", "how", "numbers", "vg-vision", "vg-invitation", "businesses")
    for (path in listOf("/", "/?lang=en", "/?lang=de")) {
      val body = client.get(path).bodyAsText()
      val positions = ids.map { id ->
        assertEquals(1, Regex("\\sid=\"${Regex.escape(id)}\"").findAll(body).count(), "$path: $id")
        body.indexOf("id=\"$id\"")
      }
      assertEquals(positions.sorted(), positions, "$path: order of $ids")
      assertTrue(body.indexOf("id=\"vg-pick-stage\"") in positions[0]..positions[1], "$path: the pick stage is in the hero")
      for (anchor in listOf("how", "numbers", "businesses")) assertTrue("#$anchor\"" in body, "$path: nav anchor $anchor")
    }
  }

  /** The business band links only to existing pages and offers no login. */
  @Test
  fun businessBandLinksOnlyTheDirectoryAndTheImprint() = testApplication {
    install(t)
    for ((path, q) in listOf("/" to "", "/?lang=de" to "?lang=de", "/?lang=en" to "?lang=en")) {
      val band = client.get(path).bodyAsText().substringAfter("id=\"businesses\"").substringBefore("</section>")
      val hrefs = Regex("href=\"([^\"]*)\"").findAll(band).map { it.groupValues[1] }.toList()
      assertEquals(listOf("/catalogue$q", "/impressum$q"), hrefs, path)
      assertFalse("login" in band.lowercase() || "<form" in band, "$path: $band")
    }
  }

  @Test
  fun noInlineStyleButTheHoneypots() = testApplication {
    install(t)
    for (path in listOf("/?lang=en", "/?lang=de")) {
      val body = client.get(path).bodyAsText()
      val styles = Regex("<[^>]*\\sstyle=").findAll(body).map { it.value }.toList()
      assertEquals(1, styles.size, "$path: $styles")
      assertTrue(styles.single().startsWith("<div class=\"hp\""), styles.single())
    }
  }

  /** AC 8: the bar's segments and the legend's counts; the segments add up to the sent tile. */
  @Test
  fun barSplitsTheSentCount() = testApplication {
    install(t)
    val empty = client.get("/").bodyAsText()
    assertTrue(Regex("<div class=\"vg-bar\" aria-hidden=\"true\">\\s*</div>").containsMatchIn(empty), "no segment without sent rows")
    assertEquals(listOf(0L, 0L, 0L), legend(empty).map { it.first })

    val approved = t.sentBusiness("a@zq8-approved.ch", "Approved")
    assertTrue(t.submissions.submit(approved.upload_token, null, null, photo = PROOF_PHOTO))
    assertTrue(t.submissions.approve(t.submissions.listPending(1).single()))
    t.sentBusiness("b@zq8-silent.ch", "Silent")
    t.sentBusiness("c@zq8-legacy.ch", name = null)
    t.clock.advance(Duration.ofDays(30))
    t.sentBusiness("d@zq8-young.ch", "Young")

    val en = client.get("/").bodyAsText()
    assertEquals(
      listOf(1L to "in the directory", 2L to "still open", 1L to "no reaction (30+ days)"),
      legend(en),
    )
    val sent = assertNotNull(Regex("id=\"sent-count\">(\\d+)<").find(en)).groupValues[1].toLong()
    assertEquals(sent, legend(en).sumOf { it.first })
    val segments = Regex("<span class=\"vg-bar-seg (vg-bar-[a-z]+) vg-pct-(\\d+)\"></span>").findAll(en)
      .map { it.groupValues[1] to it.groupValues[2].toInt() }.toList()
    assertEquals(listOf("vg-bar-replied" to 25, "vg-bar-open" to 50, "vg-bar-none" to 25), segments)
    val de = client.get("/?lang=de").bodyAsText()
    assertEquals(listOf(1L to "im Verzeichnis", 2L to "noch offen", 1L to "keine Reaktion (30+ Tage)"), legend(de))
  }

  /** The legend of [body]: each count and its label. */
  private fun legend(body: String): List<Pair<Long, String>> {
    val list = assertNotNull(Regex("<ul class=\"vg-bar-legend\">(.*?)</ul>", RegexOption.DOT_MATCHES_ALL).find(body)).groupValues[1]
    return Regex("<li>\\s*<span class=\"vg-bar-dot [a-z-]+\" aria-hidden=\"true\"></span>\\s*<b>(\\d+)</b>\\s*([^<]*?)\\s*</li>").findAll(list)
      .map { it.groupValues[1].toLong() to it.groupValues[2] }.toList()
  }

  /** The script's messages and the band's labels never carry strings other tests ban from page bodies. */
  @Test
  fun landingTextsAvoidTheBannedSubstrings() = testApplication {
    install(t)
    for (path in listOf("/?lang=en", "/?lang=de")) {
      val body = client.get(path).bodyAsText()
      val texts = Regex("\\sdata-vg-msg-[a-z]+=\"([^\"]*)\"").findAll(body).map { it.groupValues[1] }.toList() +
        legend(body).map { it.second } +
        counters(body).values.filter { it.third != null }.map { it.second }
      assertTrue(texts.size >= 10, "$path: $texts")
      for (text in texts) {
        for (forbidden in listOf("estaurant", "@", "null", "/tips/")) assertFalse(forbidden in text, "$path: $forbidden in $text")
      }
    }
  }
}
