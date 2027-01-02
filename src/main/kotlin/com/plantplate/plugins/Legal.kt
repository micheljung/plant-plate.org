package com.plantplate.plugins

import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Impressum and privacy routes. The legal text is supplied by the site owner; until then a marked
 * placeholder. The privacy page also lists the data the app stores and how long, following
 * [readReceiptEnabled] and [adminEnabled] (discovered candidates and the admin login cookie): the
 * visitor's encrypted address and its deletion triggers, the two hashes, the consents, the confirm
 * expiry ([confirmHours]) and the notify retention ([notifyRetentionDays]), what the restaurant sees,
 * a business's proof (menu link or photo, the photo kept at most [photoRetentionDays] while pending) and
 * its opt-out, and the Photon name suggestions and the Overpass resolve of a pick.
 */
fun Application.configureLegal(
  readReceiptEnabled: Boolean,
  adminEnabled: Boolean = false,
  confirmHours: Long = 24,
  notifyRetentionDays: Long = 365,
  tilesBaseUrl: String? = null,
  photoRetentionDays: Long = 30,
) {
  val tileHost = tilesBaseUrl?.let { requireNotNull(it.toHttpUrlOrNull()) { "TILES_BASE_URL has no parsable host" }.host }
  routing {
    get("/impressum") {
      val ui = call.uiLang()
      call.respondHtml { legalPage(ui, ui.t(de = "Impressum", en = "Legal notice")) }
    }
    get("/privacy") {
      val ui = call.uiLang()
      call.respondHtml { legalPage(ui, ui.t(de = "Datenschutz", en = "Privacy")) { storedData(ui, readReceiptEnabled, adminEnabled, confirmHours, notifyRetentionDays, tileHost, photoRetentionDays) } }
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

private fun FlowContent.storedData(
  ui: UiLang,
  readReceiptEnabled: Boolean,
  adminEnabled: Boolean,
  confirmHours: Long,
  notifyRetentionDays: Long,
  tileHost: String?,
  photoRetentionDays: Long,
) {
  h2 { +ui.t(de = "Gespeicherte Daten", en = "Stored data") }
  ul {
    li {
      +ui.t(
        de = "Die E-Mail-Adresse des Betriebs (aus OpenStreetMap oder von seiner Website) und die Sprache der Nachricht.",
        en = "The e-mail address of the business (from OpenStreetMap or its website) and the language of the message.",
      )
    }
    li {
      +ui.t(
        de = "Mit Ihrer Anfrage speichern wir zum Betrieb öffentliche Angaben aus OpenStreetMap: Kennung, Name, Ort " +
          "und Website.",
        en = "With your request we store public OpenStreetMap details of the business: its id, name, city and website.",
      )
    }
    li {
      +ui.t(
        de = "Ihre E-Mail-Adresse, wenn Sie eine Anfrage stellen: verschlüsselt gespeichert und nur zum Versand gelesen. " +
          "Wir löschen sie, sobald keine Nachricht sie mehr braucht: nach der Bestätigungs-Mail; haben Sie die " +
          "Antwortadresse erlaubt, nach der Nachricht an den Betrieb (solange der Versand an Betriebe ruht, bleibt sie " +
          "bis dahin gespeichert); haben Sie die Benachrichtigung gewünscht, nach dieser. In jedem Fall löschen wir sie " +
          "spätestens $notifyRetentionDays Tage nach der Anfrage. Eine unbestätigte Anfrage löschen wir samt Adresse nach " +
          "$confirmHours Stunden.",
        en = "Your e-mail address when you make a request: stored encrypted and read only to send. We delete it as soon " +
          "as no message needs it any more: after the confirmation e-mail; if you allowed the reply-to address, after " +
          "the message to the business (while sending to businesses is paused, it is kept until then); if you asked to " +
          "be notified, after that notification. In every case we delete it at the latest $notifyRetentionDays days " +
          "after the request. An unconfirmed request is deleted with its address after $confirmHours hours.",
      )
    }
    li {
      +ui.t(
        de = "Zwei Prüfwerte (mit einem geheimen Schlüssel berechnet; die Adresse lässt sich daraus nicht zurückgewinnen): " +
          "einer aus Ihrer Adresse und dem Betrieb, damit jede Person einen Betrieb nur einmal zählt; er bleibt gespeichert, " +
          "solange die bestätigte Anfrage besteht, also unbefristet. Einer aus Ihrer Adresse allein, der offene Anfragen " +
          "pro Adresse begrenzt; er wird bei der Bestätigung oder mit der abgelaufenen Anfrage gelöscht.",
        en = "Two check values (computed with a secret key; your address cannot be recovered from them): one from your " +
          "address and the business, so each person counts only once per business; it is kept as long as the confirmed " +
          "request exists, that is, indefinitely. One from your address alone, which limits open requests per address; " +
          "it is deleted on confirmation or with the expired request.",
      )
    }
    li {
      +ui.t(
        de = "Ihre beiden Einwilligungen (Antwortadresse, Benachrichtigung), die Sprache der Seite und die Zeitpunkte von " +
          "Anfrage, Bestätigung und Ablauf.",
        en = "Your two consents (reply-to address, notification), the page language and the times of the request, its " +
          "confirmation and its expiry.",
      )
    }
    li {
      +ui.t(
        de = "Der Betrieb erhält für jede bestätigte Anfrage eine Nachricht von unserer Adresse, ab der zweiten Anfrage mit " +
          "deren Zahl; Ihre Adresse steht nie im Text. Nur wenn Sie es erlauben, steht sie als Antwortadresse (Reply-To) " +
          "in der Nachricht, damit der Betrieb Ihnen direkt antworten kann.",
        en = "For each confirmed request the business receives a message from our address, from the second request on with " +
          "their number; your address is never in the text. Only if you allow it is your address the reply-to address of " +
          "the message, so the business can answer you directly.",
      )
    }
    li {
      +ui.t(
        de = "Zeigt ein Betrieb über seinen persönlichen Link ein pflanzliches Gericht, speichern wir den angegebenen " +
          "Speisekarten-Link oder das Foto der Karte, die Notiz, den Prüfstatus, die Nummer der Einreichung und die " +
          "Zeitpunkte; nichts über die einreichende Person. Das Foto speichern wir neu kodiert, ohne Metadaten wie Ort oder " +
          "Kamera, und nur für unsere Prüfung: Wir löschen es mit unserer Entscheidung, spätestens $photoRetentionDays Tage " +
          "nach dem Hochladen. Sicherungskopien können es bis zu ihrer Überschreibung enthalten. Das Foto wird nie " +
          "öffentlich gezeigt. Eine neue Einreichung ersetzt eine noch offene oder abgelehnte.",
        en = "When a business shows a plant-based dish through its personal link, we store the menu link or the photo of " +
          "the menu it entered, the note, the review status, the number of the submission and the times; nothing about " +
          "the person submitting. We store the photo re-encoded, without metadata such as location or camera, and only " +
          "for our review: we delete it with our decision, at the latest $photoRetentionDays days after the upload. " +
          "Backups may contain it until they are overwritten. The photo is never shown publicly. A new submission " +
          "replaces one that is still pending or was rejected.",
      )
    }
    li {
      +ui.t(
        de = "Möchte ein Betrieb über den Link am Ende unserer Nachricht keine Mails mehr, speichern wir den Zeitpunkt und " +
          "schreiben ihm nicht mehr; seine Anfragen zählen weiter. Ausserdem speichern wir, ob ein Betrieb eine Nachricht " +
          "im früheren Wortlaut erhalten haben kann: Ihm schreiben wir nach jeder Einreichung nicht mehr.",
        en = "When a business asks for no more e-mails through the link at the end of our message, we store the time " +
          "and write to it no more; its requests still count. We also store whether a business may have received a " +
          "message in the earlier wording: we write to it no more after any submission.",
      )
    }
    li {
      +ui.t(
        de = "Öffentlich gezeigt werden zwei Listen mit Name, Ort und Website von Betrieben: das Verzeichnis der " +
          "geprüften pflanzlichen Angebote (mit Speisekarten-Link, nie mit Foto) und die Liste der Betriebe, die vor " +
          "mindestens 30 Tagen auf Anfrage eines Gastes angeschrieben wurden und bisher kein Gericht gezeigt haben, das " +
          "wir prüfen oder angenommen haben (gezählt ab der ersten so angefragten Nachricht, mit der Zahl der Anfragen; " +
          "ohne Betriebe, die keine Mails mehr möchten). Die Zahl der Anfragen sehen Sie auch nach der Auswahl " +
          "eines Betriebs. Nie gezeigt werden E-Mail-Adressen und Datumsangaben. " +
          "Betriebe können die Entfernung über das Impressum verlangen.",
        en = "Two lists with the name, city and website of businesses are always public: the directory of reviewed " +
          "plant-based options (with the menu link, never with a photo) and the list of businesses mailed at least 30 " +
          "days ago at the request of a guest that have not shown a dish we are reviewing or have accepted (counted from " +
          "the first such message, with the number of requests; without businesses that asked for no more e-mails). " +
          "The number of requests is also shown after you pick a business. E-mail addresses and dates are never " +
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
          "Einen gefundenen Treffer halten wir höchstens 15 Minuten im Arbeitsspeicher; die Auswahl selbst speichert " +
          "nichts. Erst Ihre Anfrage wird gespeichert, wie oben beschrieben.",
        en = "When you pick a suggestion, our server sends its OpenStreetMap id to the OpenStreetMap Overpass service, " +
          "and the business's website is read by our server, in both cases without your IP address. We keep a found " +
          "match in memory for at most 15 minutes; the pick itself stores nothing. Only your request is stored, as " +
          "described above.",
      )
    }
    li {
      +ui.t(
        de = "Setzen Sie Betriebe auf Ihre Liste, speichert Ihr Browser (localStorage, kein Cookie) je Eintrag die " +
          "OpenStreetMap-Kennung, den Namen, eine vorübergehende Such-Kennung, die erkannte Sprache der Nachricht und " +
          "den Zeitpunkt des Hinzufügens, nie eine E-Mail-Adresse. Die Liste wird geleert, sobald Sie sie gesendet " +
          "haben; vorher können Sie einzelne Einträge entfernen, „Liste leeren“ wählen oder die Websitedaten im " +
          "Browser löschen. Beim Senden erhalten wir eine Anfrage pro Betrieb und schicken Ihnen einen Bestätigungslink " +
          "für alle.",
        en = "If you put places on your list, your browser keeps for each entry (in localStorage, not a cookie) the " +
          "OpenStreetMap id, the name, a temporary lookup id, the detected language of the message and the time it was " +
          "added, never an e-mail address. The list is emptied once you have sent it; before that you can remove single " +
          "entries, choose “Empty list” or delete the site data in your browser. When you send it we receive one request " +
          "per place and mail you one confirmation link for all of them.",
      )
    }
    if (tileHost != null) {
      li {
        +ui.t(
          de = "Die Karte auf der Startseite lädt ihre Kartendaten direkt von $tileHost. Dieser Server sieht dabei Ihre " +
            "IP-Adresse und die üblichen Anfragedaten, sobald die Startseite geladen wird. Es werden keine Cookies gesetzt. " +
            "Unser Server veröffentlicht unter /map/counts.json die OpenStreetMap-Kennungen der Betriebe, zu denen Anfragen " +
            "gestellt wurden, mit der Zahl der Anfragen (stündlich aktualisiert), und die der aus OpenStreetMap " +
            "übernommenen Orte (siehe oben). Wählen Sie einen Vorschlag, lädt die " +
            "Karte auch die Kartendaten für die Umgebung dieses Orts von diesem Server.",
          en = "The map on the start page loads its map data directly from $tileHost. That server sees your IP address and " +
            "the usual request data when the start page loads. No cookies are set. Our server publishes at " +
            "/map/counts.json the OpenStreetMap ids of businesses that visitors asked about, with their number of " +
            "requests (refreshed hourly), and those of the places imported from OpenStreetMap (see above). When you pick a suggestion, the map also loads map data for the area around " +
            "that place from this server.",
        )
      }
    }
    li {
      +ui.t(
        de = "Orte, die in OpenStreetMap als pflanzlich oder mit pflanzlichen Optionen gekennzeichnet sind, übernehmen wir " +
          "regelmäßig in unser Verzeichnis: OpenStreetMap-Kennung, Name, Ort, Website und die Kennzeichnung. Die Daten stammen " +
          "von OpenStreetMap (© OpenStreetMap-Mitwirkende, ODbL); wir übernehmen weder E-Mail-Adressen noch Adressen, und an " +
          "diese Orte wird keine Nachricht gesendet.",
        en = "We regularly import places that OpenStreetMap tags as plant-based or offering plant-based options into our " +
          "directory: OpenStreetMap id, name, city, website and the tag value. The data comes from OpenStreetMap " +
          "(© OpenStreetMap contributors, ODbL); we import no e-mail addresses or street addresses, and no message is sent " +
          "to these places.",
      )
    }
    li { +ui.t(de = "Der Versandstatus jeder Nachricht.", en = "The send status of each message.") }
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
