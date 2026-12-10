package com.vegangastro.plugins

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
    get("/impressum") { call.respondHtml { legalPage("Impressum") } }
    get("/privacy") { call.respondHtml { legalPage("Datenschutz / Privacy") { storedData(readReceiptEnabled, adminEnabled) } } }
  }
}

private fun HTML.legalPage(title: String, extra: FlowContent.() -> Unit = {}) = page(title) {
  h1 { +title }
  p(classes = "vg-placeholder alert alert-warning") {
    strong { +"PLATZHALTER / PLACEHOLDER: " }
    +"Der rechtliche Text folgt. / The legal text will follow."
  }
  extra()
}

private fun FlowContent.storedData(readReceiptEnabled: Boolean, adminEnabled: Boolean) {
  h2 { +"Gespeicherte Daten / Stored data" }
  ul {
    li { +"Die eingereichte E-Mail-Adresse und Sprache. / The submitted e-mail address and language." }
    li { +"Der Versandstatus der Anfrage. / The send status of the request." }
    if (readReceiptEnabled) {
      li {
        +("Der Zeitpunkt, zu dem die E-Mail zum ersten Mal geöffnet wurde, erfasst über ein Bild in der E-Mail. / " +
          "The time the e-mail was first opened, recorded through an image in the e-mail.")
      }
    } else {
      li { +"Wir erfassen nicht, ob eine E-Mail geöffnet wurde. / We do not record whether an e-mail was opened." }
    }
    li {
      +("Keine IP-Adresse und kein User-Agent der Besucherinnen und Besucher. / " +
        "No visitor IP address and no user agent.")
    }
    if (adminEnabled) {
      li {
        +("Für die Suche nach Restaurants speichern wir öffentlich zugängliche Angaben (OpenStreetMap-Kennung, Name, Website, " +
          "gefundene E-Mail-Adresse, Sprache, Status) zur Prüfung durch die Administration; ohne Freigabe wird nichts versendet. / " +
          "To find restaurants we store publicly available details (OpenStreetMap id, name, website, found e-mail address, " +
          "language, status) for review by the administrators; nothing is sent without approval.")
      }
      li {
        +("Besucherinnen und Besucher erhalten kein Cookie. Nur die Anmeldung im Admin-Bereich setzt ein technisch " +
          "notwendiges Sitzungs-Cookie (verschlüsselt, höchstens 8 Stunden gültig). / Visitors receive no cookie. Only the " +
          "login to the admin area sets a strictly necessary session cookie (encrypted, valid for at most 8 hours).")
      }
    } else {
      li { +"Die Website setzt keine Cookies. / The website sets no cookies." }
    }
  }
}
