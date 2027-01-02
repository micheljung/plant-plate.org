package com.plantplate.plugins

import com.plantplate.support.TestModule
import com.plantplate.support.install
import com.plantplate.support.request
import com.plantplate.support.lookup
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
    assertTrue(Regex("href=\"/impressum(\\?lang=de)?\"").containsMatchIn(footer) && Regex("href=\"/privacy(\\?lang=de)?\"").containsMatchIn(footer), label)
  }

  @Test
  fun legalPagesHaveAPlaceholder() = testApplication {
    install(t)
    val pages = listOf(
      "/impressum" to "Legal notice", "/privacy" to "Privacy",
      "/impressum?lang=de" to "Impressum", "/privacy?lang=de" to "Datenschutz",
    )
    for ((path, title) in pages) {
      val response = client.get(path)
      assertEquals(HttpStatusCode.OK, response.status, path)
      val body = response.bodyAsText()
      assertTrue("<h1>$title</h1>" in body, path)
      assertTrue((if ("lang=de" in path) "PLATZHALTER:" else "PLACEHOLDER:") in body, path)
      assertFooter(body, path)
    }
  }

  @Test
  fun privacyPageFollowsTheReadReceiptSwitch() {
    val off = "We do not record whether an e-mail was opened."
    val on = "The time the e-mail was first opened, recorded through an image in the e-mail."
    for ((module, enabled) in listOf(t to false, TestModule("READ_RECEIPT_ENABLED" to "true") to true)) {
      try {
        testApplication {
          install(module)
          val body = client.get("/privacy").bodyAsText()
          assertTrue("Stored data" in body)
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
  fun privacyPageDescribesImportedPlaces() = testApplication {
    install(t)
    val en = client.get("/privacy").bodyAsText()
    assertTrue("places that OpenStreetMap tags as plant-based" in en)
    assertTrue("OpenStreetMap id, name, city, website and the tag value" in en)
    assertTrue("© OpenStreetMap contributors, ODbL" in en)
    val de = client.get("/privacy?lang=de").bodyAsText()
    assertTrue("OpenStreetMap-Kennung, Name, Ort, Website und die Kennzeichnung" in de)
    assertTrue("ODbL" in de)
  }

  @Test
  fun privacyPageListsCandidateDataOnlyWithAdmin() {
    val line = "To find restaurants we store publicly available details"
    val admin = arrayOf(
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    for ((module, enabled) in listOf(t to false, TestModule(*admin) to true)) {
      try {
        testApplication {
          install(module)
          val body = client.get("/privacy").bodyAsText()
          assertEquals(enabled, line in body, "candidate line, admin=$enabled")
          assertTrue("PLACEHOLDER" in body)
        }
      } finally {
        if (module !== t) module.close()
      }
    }
  }

  @Test
  fun privacyPageNamesTheTileHostOnlyWithTilesBaseUrl() {
    val withTiles = TestModule("TILES_BASE_URL" to "https://tiles.zq9.example/plant-plate")
    try {
      for ((module, enabled) in listOf(t to false, withTiles to true)) {
        testApplication {
          install(module)
          val en = client.get("/privacy").bodyAsText()
          assertEquals(enabled, "directly from tiles.zq9.example. That server sees your IP address" in en, "en, tiles=$enabled")
          assertEquals(enabled, "/map/counts.json" in en && "No cookies are set." in en && "refreshed hourly" in en, "en counts, tiles=$enabled")
          val de = client.get("/privacy?lang=de").bodyAsText()
          assertEquals(enabled, "direkt von tiles.zq9.example. Dieser Server sieht dabei Ihre IP-Adresse" in de, "de, tiles=$enabled")
          assertEquals(enabled, "/map/counts.json" in de && "stündlich aktualisiert" in de, "de counts, tiles=$enabled")
          assertEquals(enabled, "the map also loads map data for the area around that place from this server." in en, "en pick, tiles=$enabled")
          assertEquals(enabled, "lädt die Karte auch die Kartendaten für die Umgebung dieses Orts von diesem Server." in de, "de pick, tiles=$enabled")
          assertEquals(false, "vegan" in en.lowercase() || "vegan" in de.lowercase())
        }
      }
    } finally {
      withTiles.close()
    }
  }

  @Test
  fun privacyPageNamesAnUnderscoreTileHost() {
    TestModule("TILES_BASE_URL" to "https://tiles_a.example.org").use { module ->
      testApplication {
        install(module)
        assertTrue("directly from tiles_a.example.org. That server sees your IP address" in client.get("/privacy").bodyAsText())
      }
    }
  }

  @Test
  fun privacyPageAlwaysDescribesTheNameLookup() {
    val admin = arrayOf(
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    val modules = listOf(t, TestModule(*admin), TestModule("READ_RECEIPT_ENABLED" to "true"), TestModule(*admin, "READ_RECEIPT_ENABLED" to "true"))
    for (module in modules) {
      try {
        testApplication {
          install(module)
          val en = client.get("/privacy").bodyAsText()
          assertTrue("Overpass service" in en && "without your IP address" in en, "en")
          assertTrue("When you pick a suggestion, our server sends its OpenStreetMap id" in en, "en")
          assertTrue("its name, city and country" !in en, "en: no search by name and town")
          assertTrue("in memory for at most 15 minutes" in en && "the pick itself stores nothing" in en, "en")
          assertTrue("nothing is stored until you confirm" !in en, "en: a request is stored before its confirm")
          val de = client.get("/privacy?lang=de").bodyAsText()
          assertTrue("Overpass" in de && "ohne Ihre IP-Adresse" in de, "de")
          assertTrue("Wählen Sie einen Vorschlag, sendet unser Server dessen OpenStreetMap-Kennung" in de, "de")
          assertTrue("Name, Ort und Land" !in de, "de: no search by name and town")
          assertTrue("höchstens 15 Minuten im Arbeitsspeicher" in de && "die Auswahl selbst speichert" in de, "de")
        }
      } finally {
        if (module !== t) module.close()
      }
    }
  }

  @Test
  fun privacyPageAlwaysDisclosesPhoton() {
    // Suggestions are the only search, so Photon is disclosed even while a budget of 0 blocks them.
    val cases = listOf(t, TestModule("SUGGEST_GLOBAL_PER_HOUR" to "0"), TestModule("LOOKUP_GLOBAL_PER_HOUR" to "0"))
    for (module in cases) {
      try {
        testApplication {
          install(module)
          val en = client.get("/privacy?lang=en").bodyAsText()
          assertTrue("operated by komoot GmbH" in en && "Suggestions are not stored." in en, "en")
          val de = client.get("/privacy?lang=de").bodyAsText()
          assertTrue("der komoot GmbH" in de && "Vorschläge werden nicht gespeichert." in de, "de")
        }
      } finally {
        if (module !== t) module.close()
      }
    }
  }

  /** AC2: business data at a visitor confirm, submissions and both public lists, in every mode. */
  @Test
  fun privacyPageListsBusinessDataSubmissionsAndThePublicLists() {
    val admin = arrayOf(
      "OIDC_ISSUER" to "https://id.plant-plate.test",
      "OIDC_CLIENT_ID" to "plant-plate",
      "OIDC_CLIENT_SECRET" to "secret",
      "OIDC_ADMIN_GROUP" to "vegan-admins",
    )
    for (module in listOf(t, TestModule(*admin), TestModule("SUGGEST_GLOBAL_PER_HOUR" to "0"))) {
      try {
        testApplication {
          install(module)
          val en = client.get("/privacy").bodyAsText()
          assertTrue("we store public OpenStreetMap details of the business: its id, name, city and website" in en, "en business")
          assertTrue("the city you typed" !in en, "en: no typed city")
          assertTrue("we store the menu link or the photo of the menu it entered, the note" in en && "nothing about the person submitting" in en, "en submission")
          // The photo: re-encoded without metadata, for the review only, deleted by the decision or after the retention.
          assertTrue("We store the photo re-encoded, without metadata such as location or camera, and only for our review" in en, "en photo")
          assertTrue("we delete it with our decision, at the latest 30 days after the upload." in en, "en photo retention")
          assertTrue("Backups may contain it until they are overwritten." in en && "The photo is never shown publicly." in en, "en photo")
          // The opt-out and the old-promise flag.
          assertTrue("When a business asks for no more e-mails through the link at the end of our message, we store the time" in en, "en opt-out")
          assertTrue("may have received a message in the earlier wording" in en, "en old promise")
          assertTrue("without businesses that asked for no more e-mails" in en, "en lists: opted out")
          assertTrue("are always public" in en && "mailed at least 30 days ago at the request of a guest" in en, "en lists")
          assertTrue("E-mail addresses and dates are never shown." in en && "request removal" in en, "en lists")
          val de = client.get("/privacy?lang=de").bodyAsText()
          assertTrue("öffentliche Angaben aus OpenStreetMap: Kennung, Name, Ort und Website" in de, "de business")
          assertTrue("eingegebenen Ort" !in de, "de: no typed city")
          assertTrue("Speisekarten-Link oder das Foto der Karte, die Notiz" in de && "nichts über die einreichende Person" in de, "de submission")
          assertTrue("Das Foto speichern wir neu kodiert, ohne Metadaten wie Ort oder Kamera" in de, "de photo")
          assertTrue("Wir löschen es mit unserer Entscheidung, spätestens 30 Tage nach dem Hochladen." in de, "de photo retention")
          assertTrue("Möchte ein Betrieb über den Link am Ende unserer Nachricht keine Mails mehr, speichern wir den Zeitpunkt" in de, "de opt-out")
          assertTrue("vor mindestens 30 Tagen auf Anfrage eines Gastes" in de && "bisher kein Gericht gezeigt haben" in de, "de lists")
          assertTrue("ohne Betriebe, die keine Mails mehr möchten" in de, "de lists: opted out")
          assertTrue("Entfernung" in de, "de removal")
          // The reply-to address waits for the restaurant mail while sending is off, never beyond the retention.
          assertTrue("while sending to businesses is paused, it is kept until then" in en, "en reply-to retention")
          assertTrue("In every case we delete it at the latest 365 days after the request." in en, "en retention")
          assertTrue("solange der Versand an Betriebe ruht, bleibt sie bis dahin gespeichert" in de, "de reply-to retention")
          assertTrue("spätestens 365 Tage nach der Anfrage" in de, "de retention")
        }
      } finally {
        if (module !== t) module.close()
      }
    }
  }

  @Test
  fun privacyPageStatesThePhotoRetention() {
    TestModule("PHOTO_RETENTION_DAYS" to "7").use { m ->
      testApplication {
        install(m)
        assertTrue("at the latest 7 days after the upload." in client.get("/privacy").bodyAsText())
        assertTrue("spätestens 7 Tage nach dem Hochladen." in client.get("/privacy?lang=de").bodyAsText())
      }
    }
  }

  @Test
  fun everyPageHasTheFooter()= testApplication {
    install(t)
    assertFooter(client.get("/").bodyAsText(), "landing")
    assertFooter(lookup(osm = "N1").bodyAsText(), "not found")
    assertFooter(lookup(osm = null).bodyAsText(), "lookup without a pick")
    assertFooter(lookup(osm = "N1", headers = mapOf("Origin" to "null")).bodyAsText(), "forbidden lookup")
    assertFooter(request("nope").bodyAsText(), "expired request")
    assertFooter(request("nope", website = "bot").bodyAsText(), "check inbox (honeypot)")
    assertFooter(client.get("/request/confirm/" + "A".repeat(22)).bodyAsText(), "invalid confirm link")
  }
}
