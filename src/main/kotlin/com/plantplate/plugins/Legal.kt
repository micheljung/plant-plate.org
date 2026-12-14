package com.plantplate.plugins

import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*

/**
 * Impressum and privacy routes. The legal text is supplied by the site owner; until then a marked
 * placeholder. The privacy page also lists the data the app stores, following [readReceiptEnabled]
 * and [adminEnabled] (discovered candidates and the admin login cookie), and discloses the Photon
 * name suggestions and the Overpass resolve of a pick.
 */
fun Application.configureLegal(readReceiptEnabled: Boolean, adminEnabled: Boolean = false) {
  routing {
    get("/impressum") {
      val ui = call.uiLang()
      call.respondHtml { legalPage(ui, ui.t(de = "Impressum", en = "Legal notice")) }
    }
    get("/privacy") {
      val ui = call.uiLang()
      call.respondHtml { legalPage(ui, ui.t(de = "Datenschutz", en = "Privacy")) { storedData(ui, readReceiptEnabled, adminEnabled) } }
    }
  }
}

private fun HTML.legalPage(ui: UiLang, title: String, extra: FlowContent.() -> Unit = {}) = page(title, ui) {
  div(classes = "vg-prose") {
    h1 { +title }
    p(classes = "vg-placeholder alert alert-warning") {
      strong { +ui.t(de = "PLATZHALTER: ", en = "PLACEHOLDER: ") }
      +ui.t(de = "Der rechtliche Text folgt.", en = "The legal text will follow.")
    }
    extra()
  }
}

private fun FlowContent.storedData(ui: UiLang, readReceiptEnabled: Boolean, adminEnabled: Boolean) {
  h2 { +ui.t(de = "Gespeicherte Daten", en = "Stored data") }
  ul {
    li { +ui.t(de = "Die bestätigte E-Mail-Adresse und Sprache.", en = "The confirmed e-mail address and language.") }
    li {
      +ui.t(
        de = "Mit Ihrer Bestätigung speichern wir zum Betrieb öffentliche Angaben aus OpenStreetMap: Kennung, Name, Ort " +
          "und Website.",
        en = "When you confirm, we store public OpenStreetMap details of the business: its id, name, city and website.",
      )
    }
    li {
      +ui.t(
        de = "Bestätigt ein Betrieb über seinen persönlichen Link pflanzliche Angebote, speichern wir den angegebenen " +
          "Speisekarten-Link, die Notiz, den Prüfstatus und die Zeitpunkte; nichts über die einreichende Person.",
        en = "When a business confirms plant-based options through its personal link, we store the menu link and note it " +
          "entered, the review status and the times; nothing about the person submitting.",
      )
    }
    li {
      +ui.t(
        de = "Öffentlich gezeigt werden zwei Listen mit Name, Ort und Website von Betrieben: das Verzeichnis der " +
          "geprüften pflanzlichen Angebote (mit Speisekarten-Link) und die Liste der Betriebe, die vor mindestens 30 Tagen " +
          "auf Anfrage eines Gastes angeschrieben wurden und keine Rückmeldung gegeben haben (gezählt ab der ersten so " +
          "angefragten Nachricht). Nie gezeigt werden E-Mail-Adressen und Datumsangaben. " +
          "Betriebe können die Entfernung über das Impressum verlangen.",
        en = "Two lists with the name, city and website of businesses are always public: the directory of reviewed " +
          "plant-based options (with the menu link) and the list of businesses mailed at least 30 days ago at the " +
          "request of a guest that have not replied (counted from the first such message). E-mail addresses and dates are never " +
          "shown. Businesses can request removal via the legal notice.",
      )
    }
    li {
      +ui.t(
        de = "Während Sie einen Namen eingeben, sendet unser Server die eingegebenen Zeichen ohne Ihre IP-Adresse an " +
          "den Dienst Photon der komoot GmbH (Daten von OpenStreetMap), um Vorschläge anzuzeigen. Vorschläge werden " +
          "nicht gespeichert.",
        en = "While you type a name, our server sends the typed characters, without your IP address, to the Photon " +
          "service operated by komoot GmbH (OpenStreetMap data) to show suggestions. Suggestions are not stored.",
      )
    }
    li {
      +ui.t(
        de = "Wählen Sie einen Vorschlag, sendet unser Server dessen OpenStreetMap-Kennung an den Dienst Overpass von " +
          "OpenStreetMap, und die Website des Betriebs wird von unserem Server gelesen, jeweils ohne Ihre IP-Adresse. " +
          "Einen gefundenen Treffer halten wir höchstens 15 Minuten im Arbeitsspeicher; bis zur Bestätigung wird " +
          "nichts gespeichert.",
        en = "When you pick a suggestion, our server sends its OpenStreetMap id to the OpenStreetMap Overpass service, " +
          "and the business's website is read by our server, in both cases without your IP address. We keep a found " +
          "match in memory for at most 15 minutes; nothing is stored until you confirm.",
      )
    }
    li { +ui.t(de = "Der Versandstatus der Anfrage.", en = "The send status of the request.") }
    if (readReceiptEnabled) {
      li {
        +ui.t(
          de = "Der Zeitpunkt, zu dem die E-Mail zum ersten Mal geöffnet wurde, erfasst über ein Bild in der E-Mail.",
          en = "The time the e-mail was first opened, recorded through an image in the e-mail.",
        )
      }
    } else {
      li { +ui.t(de = "Wir erfassen nicht, ob eine E-Mail geöffnet wurde.", en = "We do not record whether an e-mail was opened.") }
    }
    li {
      +ui.t(
        de = "Keine IP-Adresse und kein User-Agent der Besucherinnen und Besucher.",
        en = "No visitor IP address and no user agent.",
      )
    }
    if (adminEnabled) {
      li {
        +ui.t(
          de = "Für die Suche nach Restaurants speichern wir öffentlich zugängliche Angaben (OpenStreetMap-Kennung, Name, " +
            "Website, gefundene E-Mail-Adresse, Sprache, Status) zur Prüfung durch die Administration; ohne Freigabe wird " +
            "nichts versendet.",
          en = "To find restaurants we store publicly available details (OpenStreetMap id, name, website, found e-mail " +
            "address, language, status) for review by the administrators; nothing is sent without approval.",
        )
      }
      li {
        +ui.t(
          de = "Besucherinnen und Besucher erhalten kein Cookie. Nur die Anmeldung im Admin-Bereich setzt ein technisch " +
            "notwendiges Sitzungs-Cookie (verschlüsselt, höchstens 8 Stunden gültig).",
          en = "Visitors receive no cookie. Only the login to the admin area sets a strictly necessary session cookie " +
            "(encrypted, valid for at most 8 hours).",
        )
      }
    } else {
      li { +ui.t(de = "Die Website setzt keine Cookies.", en = "The website sets no cookies.") }
    }
  }
}
