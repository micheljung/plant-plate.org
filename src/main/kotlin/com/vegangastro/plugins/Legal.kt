package com.vegangastro.plugins

import com.vegangastro.i18n.UiLang
import com.vegangastro.i18n.uiLang
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*

/**
 * Impressum and privacy routes. The legal text is supplied by the site owner; until then a marked
 * placeholder. The privacy page also lists the data the app stores, following [readReceiptEnabled]
 * and [adminEnabled] (discovered candidates and the admin login cookie).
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
    li { +ui.t(de = "Die eingereichte E-Mail-Adresse und Sprache.", en = "The submitted e-mail address and language.") }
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
