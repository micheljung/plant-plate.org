package com.plantplate.plugins

import com.plantplate.i18n.Lang
import com.plantplate.i18n.UiLang
import com.plantplate.i18n.uiLang
import com.plantplate.outreach.LandingCounts
import com.plantplate.outreach.RecipientRepository
import com.plantplate.outreach.template.EnglishTemplate
import com.plantplate.outreach.template.GermanTemplate
import com.plantplate.outreach.template.preview
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.routing.*
import kotlinx.html.*
import java.net.URI
import java.time.Duration

fun Application.configureTemplating(repo: RecipientRepository, lookupTimeout: Duration, tilesBaseUrl: String? = null) {
  routing {
    get("/") {
      val ui = call.uiLang()
      val counts = repo.landingCounts()
      call.respondHtml { landingPage(ui, counts, lookupTimeout, tilesBaseUrl) }
    }
  }
}

/**
 * `Origin` decides when present (`null` is refused: our own form never sends it); otherwise
 * `Referer`; with neither header the request is allowed.
 */
internal fun sameOrigin(origin: String?, referer: String?, publicHost: String): Boolean {
  val source = origin ?: referer ?: return true
  val host = runCatching { URI(source.trim()).host }.getOrNull() ?: return false
  return host.lowercase() == publicHost
}

private fun FlowContent.backLink(ui: UiLang, label: String? = null) {
  p { a(href = ui.href("/"), classes = "btn btn-primary") { +(label ?: ui.t(de = "Zurück", en = "Back")) } }
}

/** The back link's label after a request: the start page is where the next restaurant is picked. */
internal fun another(ui: UiLang) = ui.t(de = "Weiteren Betrieb anfragen", en = "Ask about another place")

internal enum class Status(val css: String) {
  Ok("vg-status-ok"),
  Warn("vg-status-warn"),
  Error("vg-status-error"),
}

/** One outcome of a flow: shown as a full page ([statusPage]) or, in the pick flow, as a fragment ([statusBody]). */
internal class StatusView(
  val status: Status,
  val title: String,
  val message: String,
  val heading: String = title,
  /** Replaces the label "Back" of the full page's link to the start page (the link target stays). */
  val backLabel: String? = null,
  val extra: FlowContent.() -> Unit = {},
)

/**
 * A result page: a centred card with a status icon (drawn in CSS), the heading, the message,
 * optional [extra] content and a way back.
 */
internal fun HTML.statusPage(
  ui: UiLang,
  status: Status,
  title: String,
  message: String,
  heading: String = title,
  extra: FlowContent.() -> Unit = {},
) = statusPage(ui, StatusView(status, title, message, heading, extra = extra))

internal fun HTML.statusPage(ui: UiLang, view: StatusView) = page(view.title, ui) { statusBody(ui, view) }

/** The result card itself; [back] adds the Back link (full page); a fragment relies on the stage's static back arrow. */
internal fun FlowContent.statusBody(ui: UiLang, view: StatusView, back: Boolean = true) {
  section(classes = "vg-status ${view.status.css}") {
    div(classes = "vg-status-icon") { attributes["aria-hidden"] = "true" }
    h1(classes = "h3") { +view.heading }
    p(classes = "text-body-secondary mb-4") { +view.message }
    view.extra(this)
    if (back) backLink(ui, view.backLabel)
  }
}

/** Invisible to people, filled in by naive bots; the only inline style of the site. */
internal fun FlowContent.honeypot(ui: UiLang) {
  div(classes = "hp") {
    attributes["aria-hidden"] = "true"
    style = "position: absolute; left: -10000px; width: 1px; height: 1px; overflow: hidden;"
    label {
      +ui.t(de = "Website (leer lassen) ", en = "Website (leave empty) ")
      input(InputType.text, name = "website") {
        attributes["tabindex"] = "-1"
        autoComplete = "off"
      }
    }
  }
}

/**
 * The landing page, full width ([page] with `wide`), each section bringing its own container, in this
 * order: the hero `#vg-hero` (headline, the lookup form, the pick stage), the three steps `#how`, the
 * dark numbers band `#numbers` (three tiles and the bar), the vision `#vg-vision`, the invitation text
 * `#vg-invitation` and the business band `#businesses`. The main nav links `#how`, `#numbers` and
 * `#businesses`.
 *
 * The form posts a picked suggestion's OSM ref (`osm`, set by `suggest.js`) to `/lookup` (with `?lang=`
 * when chosen explicitly, so the result pages stay in that language); the name field only feeds the
 * suggestions. Without a pick the server answers "please pick a suggestion", so the search needs the
 * script. The mail language is asked on the pick result, not here. The pick stage (`#vg-pick-stage`,
 * hidden) follows the form: `suggest.js` posts a pick there and shows the progress, then the server's
 * fragment, in place; it aborts after [lookupTimeout] plus 5 s.
 *
 * The numbers band shows the three [counts] (the catalogue and no-reaction tiles link to their lists)
 * and a bar that splits the sent count into replied, open and no reaction ([barPercents]); the bar is
 * decoration (`aria-hidden`), its legend carries the counts. The mail preview shows the UI language's
 * template; the other one is folded into a `<details>` block.
 *
 * With [tilesBaseUrl] (`TILES_BASE_URL`) the hero text, form and pick stage sit in a `div.vg-hero-card` (from 1200px up
 * a card floating over the map, see `app.css`) and the hero also carries the map ([heroMap], after the card) and the page loads
 * `vendor/maplibre-gl.css` and, after `suggest.js`, the vendored MapLibre and PMTiles scripts and
 * `js/map.js`; without it the hero has no map and the page no further script or stylesheet.
 */
internal fun HTML.landingPage(
  ui: UiLang,
  counts: LandingCounts,
  lookupTimeout: Duration,
  tilesBaseUrl: String? = null,
) = page("plant-plate.org", ui, wide = true, stylesheets = if (tilesBaseUrl != null) MAP_STYLESHEETS else emptyList()) {
  section(classes = "vg-hero") {
    id = "vg-hero"
    div(classes = "container") {
      val heroContent: FlowContent.() -> Unit = {
        p(classes = "vg-eyebrow") { +ui.t(de = "Anfragen für pflanzliche Menüs", en = "Requests for plant-based menus") }
        h1 {
          +ui.t(de = "Bringen wir Pflanzliches ", en = "Let's get plant-based food ")
          span(classes = "vg-accent") { +ui.t(de = "auf jede Karte.", en = "on every menu.") }
        }
        p(classes = "vg-lead") {
          +ui.t(
            de = "Kennst du ein Restaurant, das pflanzliche Gerichte anbieten und klar kennzeichnen sollte? Wähl es aus, bestätige deine Anfrage per E-Mail, und wir kontaktieren es in deinem Auftrag freundlich.",
            en = "Know a restaurant that should offer and clearly label plant-based dishes? Pick it, confirm your request by e-mail, and we'll contact it, politely, on your behalf.",
          )
        }
        lookupForm(ui)
        pickStage(ui, lookupTimeout)
      }
      if (tilesBaseUrl != null) div(classes = "vg-hero-card", block = heroContent) else heroContent()
      if (tilesBaseUrl != null) heroMap(ui, tilesBaseUrl)
    }
  }
  requestBasket(ui)
  section(classes = "vg-how") {
    id = "how"
    div(classes = "container") {
      p(classes = "vg-eyebrow") { +ui.t(de = "So funktioniert's", en = "How it works") }
      h2 { +ui.t(de = "In drei Schritten auf die Karte.", en = "Three steps to get it on the menu.") }
      ol(classes = "vg-steps") {
        role = "list"
        for ((index, step) in listOf(
          ui.t(de = "Suchen", en = "Search") to ui.t(
            de = "Tippe den Namen und wähle den Betrieb aus den Vorschlägen.",
            en = "Type the name and pick the place from the suggestions.",
          ),
          ui.t(de = "Kontaktieren", en = "Contact") to ui.t(
            de = "Du bestätigst jede Anfrage per E-Mail; wir finden die Kontaktadresse, ohne sie anzuzeigen, und leiten deine Anfrage weiter.",
            en = "You confirm each request by e-mail; we find the contact address without showing it and pass your request on.",
          ),
          ui.t(de = "Der Betrieb antwortet", en = "The business replies") to ui.t(
            de = "Über den Link in der E-Mail zeigt er sein Gericht mit einem Link oder Foto der Karte; nach unserer Prüfung erscheint er im Verzeichnis.",
            en = "Through the link in the e-mail it shows its dish with a link or a photo of the menu; once we've checked it, it appears in the directory.",
          ),
        ).withIndex()) {
          li(classes = "vg-step") {
            div(classes = "vg-step-num") {
              attributes["aria-hidden"] = "true"
              +(index + 1).toString()
            }
            h3 { +step.first }
            p { +step.second }
          }
        }
      }
    }
  }
  numbersBand(ui, counts)
  section(classes = "vg-vision") {
    id = "vg-vision"
    div(classes = "container") {
      div(classes = "vg-vision-card") {
        h2 { +ui.t(de = "Pflanzlich essen, ganz selbstverständlich", en = "Plant-based, made easy") }
        p(classes = "vg-lead") {
          +ui.t(
            de = "Wir stellen uns eine Welt vor, in der jedes Restaurant pflanzliche Optionen anbietet und klar kennzeichnet. Auf jeder Karte findest du etwas Passendes, ohne Suchen und ohne Nachfragen.",
            en = "We picture a world where every restaurant offers plant-based options and labels them clearly. You'd find something great on every menu, with no digging and no asking.",
          )
        }
        ul(classes = "vg-points") {
          for ((head, text) in listOf(
            ui.t(de = "Für Gäste", en = "For guests") to ui.t(de = "Du siehst sofort, was pflanzlich ist.", en = "See at a glance what's plant-based."),
            ui.t(de = "Für Restaurants", en = "For restaurants") to ui.t(de = "Neue Gäste und zufriedene Stammgäste.", en = "New guests and happy regulars."),
            ui.t(de = "Für uns alle", en = "For all of us") to ui.t(de = "Genuss, der Klima und Umwelt schont.", en = "Great food that's kinder to the planet."),
          )) {
            li {
              strong { +head }
              +text
            }
          }
        }
        a(href = ui.href("/catalogue"), classes = "btn btn-outline-primary") { +ui.t(de = "Zum Verzeichnis", en = "Browse the directory") }
      }
    }
  }
  section(classes = "vg-invitation") {
    id = "vg-invitation"
    div(classes = "container") {
      h2 { +ui.t(de = "Unsere Nachricht im Wortlaut", en = "Our message, word for word") }
      val (shown, other) = when (ui.lang) {
        Lang.DE -> GermanTemplate to EnglishTemplate
        Lang.EN -> EnglishTemplate to GermanTemplate
      }
      div(classes = "vg-narrow") {
        preview(shown, ui.lang)
        details(classes = "mt-3") {
          summary { +ui.t(de = "Die E-Mail auf Englisch anzeigen", en = "Show the e-mail in German") }
          div(classes = "mt-3") { preview(other, ui.lang) }
        }
      }
    }
  }
  section(classes = "vg-businesses") {
    id = "businesses"
    div(classes = "container") {
      div(classes = "vg-business-card") {
        div(classes = "vg-business-text") {
          p(classes = "vg-eyebrow") { +ui.t(de = "Für Betriebe", en = "For businesses") }
          h2 { +ui.t(de = "Sie haben unsere Nachricht erhalten?", en = "Received our message?") }
          p {
            +ui.t(
              de = "Über den persönlichen Link in der E-Mail zeigen Sie Ihr pflanzliches Gericht mit einem Link oder Foto der Karte. Nach unserer Prüfung erscheinen Sie im Verzeichnis. Ohne Anmeldung, ohne Konto. Keine weiteren Mails möchten? Der Link dazu steht am Ende jeder Nachricht.",
              en = "Use the personal link in the e-mail to show your plant-based dish with a link or a photo of the menu. Once we've checked it, you appear in the directory. No sign-up, no account. Want no more e-mails? The link is at the end of every message.",
            )
          }
        }
        div(classes = "vg-business-links") {
          a(href = ui.href("/catalogue"), classes = "vg-pill vg-pill-dark") { +ui.t(de = "Zum Verzeichnis", en = "Browse the directory") }
          a(href = ui.href("/impressum"), classes = "vg-pill vg-pill-light") { +ui.t(de = "Kontakt", en = "Contact") }
        }
      }
    }
  }
  script(src = StaticAssets.url("js/suggest.js")) { defer = true }
  if (tilesBaseUrl != null) for (path in MAP_SCRIPTS) script(src = StaticAssets.url(path)) { defer = true }
}

/** The hero map's stylesheet and scripts (under `/static`), in load order; only on `/` and only with `TILES_BASE_URL`. */
internal val MAP_STYLESHEETS = listOf("vendor/maplibre-gl.css")
internal val MAP_SCRIPTS = listOf("vendor/pmtiles.js", "js/map.js")

/**
 * The hero map (`div#vg-map`, hidden until `map.js` runs, so without the script nothing of it shows):
 * the MapLibre canvas, the legend of the three pin states, the panel `map.js` fills for a clicked pin and
 * the attribution as plain links. Every string the script shows comes from a `data-vg-*` attribute in
 * the UI language; the tile base, the counts URL, the style and the worker script too.
 */
private fun FlowContent.heroMap(ui: UiLang, tilesBaseUrl: String) {
  div(classes = "vg-map") {
    id = "vg-map"
    hidden = true
    role = "region"
    attributes["aria-label"] = ui.t(de = "Karte der Betriebe", en = "Map of places")
    attributes["data-vg-tiles"] = tilesBaseUrl
    attributes["data-vg-counts"] = "/map/counts.json"
    attributes["data-vg-style"] = StaticAssets.url(ui.t(de = "map/style.json", en = "map/style.en.json"))
    attributes["data-vg-lib"] = StaticAssets.url("vendor/maplibre-gl.mjs")
    attributes["data-vg-worker"] = StaticAssets.url("vendor/maplibre-gl-worker.mjs")
    attributes["data-vg-msg-loading"] = ui.t(de = "Die Karte wird geladen …", en = "Loading the map …")
    attributes["data-vg-msg-unavailable"] = ui.t(de = "Die Karte ist gerade nicht verfügbar. Die Suche funktioniert weiterhin.", en = "The map is unavailable right now. The search still works.")
    attributes["data-vg-msg-keys"] = ui.t(
      de = "Mit den Pfeiltasten verschieben, mit Plus und Minus zoomen, mit Enter den Betrieb in der Kartenmitte öffnen.",
      en = "Move with the arrow keys, zoom with plus and minus, press Enter to open the place in the centre of the map.",
    )
    attributes["data-vg-msg-title"] = ui.t(de = "Karte", en = "Map")
    attributes["data-vg-msg-zoom-in"] = ui.t(de = "Hineinzoomen", en = "Zoom in")
    attributes["data-vg-msg-zoom-out"] = ui.t(de = "Herauszoomen", en = "Zoom out")
    attributes["data-vg-msg-locate"] = ui.t(de = "Meinen Standort anzeigen", en = "Show my location")
    attributes["data-vg-msg-locate-unavailable"] = ui.t(de = "Standort nicht verfügbar", en = "Location not available")
    attributes["data-vg-msg-gesture-windows"] = ui.t(de = "Zum Zoomen Strg + Scrollen verwenden", en = "Use Ctrl + scroll to zoom the map")
    attributes["data-vg-msg-gesture-mac"] = ui.t(de = "Zum Zoomen ⌘ + Scrollen verwenden", en = "Use ⌘ + scroll to zoom the map")
    attributes["data-vg-msg-gesture-mobile"] = ui.t(de = "Die Karte mit zwei Fingern verschieben", en = "Use two fingers to move the map")
    div(classes = "vg-map-frame") {
      div(classes = "vg-map-canvas") { id = "vg-map-canvas" }
      ul(classes = "vg-map-legend") {
        attributes["aria-label"] = ui.t(de = "Legende", en = "Legend")
        for ((state, label) in listOf(
          "none" to ui.t(de = "Noch keine Anfrage", en = "No requests yet"),
          "asked" to ui.t(de = "Schon angefragt", en = "Already asked"),
          "listed" to ui.t(de = "Im Verzeichnis", en = "In the directory"),
        )) {
          li {
            span(classes = "vg-map-dot vg-map-dot-$state") { attributes["aria-hidden"] = "true" }
            +label
          }
        }
      }
      p(classes = "vg-map-status") {
        id = "vg-map-status"
        role = "status"
        attributes["aria-live"] = "polite"
      }
    }
    p(classes = "vg-map-attrib") {
      +"© "
      a(href = "https://www.openstreetmap.org/copyright") {
        rel = "noopener noreferrer"
        +ui.t(de = "OpenStreetMap-Mitwirkende", en = "OpenStreetMap contributors")
      }
      +" (ODbL) · "
      a(href = "https://protomaps.com") {
        rel = "noopener noreferrer"
        +"Protomaps"
      }
    }
  }
}

/** The lookup form card: the name field with its suggestion list, the hidden pick, the honeypot. */
private fun FlowContent.lookupForm(ui: UiLang) {
  form(action = ui.href("/lookup"), method = FormMethod.post, encType = FormEncType.applicationXWwwFormUrlEncoded, classes = "vg-form vg-narrow card card-body p-4") {
    // Read by static/js/suggest.js: the endpoint and every visible string of the dropdown.
    attributes["data-vg-suggest"] = ui.href("/suggest")
    attributes["data-vg-details"] = ui.href("/details")
    attributes["data-vg-msg-results"] = ui.t(de = "{n} Vorschläge, Auswahl mit den Pfeiltasten", en = "{n} suggestions, use the arrow keys to choose")
    attributes["data-vg-msg-none"] = ui.t(de = "Keine Vorschläge. Versuche eine andere Schreibweise.", en = "No suggestions. Try another spelling.")
    attributes["data-vg-msg-pick"] = ui.t(de = "Tippe den Namen und wähle den Betrieb aus der Vorschlagsliste.", en = "Type the name and choose the place from the suggestion list.")
    attributes["data-vg-msg-unavailable"] = ui.t(de = "Vorschläge sind gerade nicht verfügbar. Bitte versuche es später erneut.", en = "Suggestions are unavailable right now. Please try again later.")
    attributes["data-vg-msg-picked"] = ui.t(de = "Ausgewählt", en = "Selected")
    attributes["data-vg-msg-busy"] = ui.t(de = "Bitte einen Moment warten, die Auswahl wird noch geladen.", en = "One moment, the previous pick is still loading.")
    attributes["data-vg-msg-error"] = ui.t(de = "Die Suche ist fehlgeschlagen. Bitte versuche es erneut.", en = "The search failed. Please try again.")
    attributes["data-vg-country-ch"] = ui.t(de = "Schweiz", en = "Switzerland")
    attributes["data-vg-country-de"] = ui.t(de = "Deutschland", en = "Germany")
    div(classes = "mb-3") {
      label(classes = "form-label") {
        htmlFor = "name"
        +ui.t(de = "Name des Restaurants", en = "Restaurant name")
      }
      div(classes = "vg-suggest") {
        input(InputType.text, name = "name", classes = "form-control form-control-lg") {
          id = "name"
          required = true
          maxLength = "100"
          autoComplete = "off"
          role = "combobox"
          attributes["aria-autocomplete"] = "list"
          attributes["aria-expanded"] = "false"
          attributes["aria-controls"] = "vg-suggest-list"
        }
        ul(classes = "vg-suggest-list") {
          id = "vg-suggest-list"
          role = "listbox"
          hidden = true
          attributes["aria-label"] = ui.t(de = "Vorschläge", en = "Suggestions")
        }
      }
      div(classes = "visually-hidden") {
        id = "vg-suggest-status"
        attributes["aria-live"] = "polite"
      }
      // A pick's OSM ref; always rendered empty, cleared again by the script on load.
      hiddenInput(name = "osm") { autoComplete = "off" }
    }
    honeypot(ui)
    p(classes = "vg-note text-center mt-3 mb-0") {
      +ui.t(
        de = "Jede bestätigte Anfrage zählt und erreicht den Betrieb, bis er im Verzeichnis steht oder keine Mails mehr möchte.",
        en = "Every confirmed request counts and reaches the business until it is in the directory or asks for no more e-mails.",
      )
    }
  }
}

/** The dark numbers band: the three tiles, then the bar and its legend (the counts as text). */
private fun FlowContent.numbersBand(ui: UiLang, counts: LandingCounts) {
  section(classes = "vg-numbers") {
    id = "numbers"
    div(classes = "container") {
      div(classes = "vg-numbers-head") {
        h2 { +ui.t(de = "Gemeinsam machen wir pflanzliche Gerichte sichtbar.", en = "Together we make plant-based dishes visible.") }
        p(classes = "vg-numbers-note") { +ui.t(de = "Live-Zähler", en = "Live counts") }
      }
      // Three stat tiles: the value large, the label below; the list counts link to their lists.
      div(classes = "vg-stats") {
        stat(ui, "sent-count", counts.sent, href = null,
          one = ui.t(de = "Restaurant kontaktiert", en = "restaurant contacted"),
          many = ui.t(de = "Restaurants kontaktiert", en = "restaurants contacted"))
        stat(ui, "catalogue-count", counts.catalogue, href = "/catalogue",
          one = ui.t(de = "Betrieb im Verzeichnis", en = "business in the directory"),
          many = ui.t(de = "Betriebe im Verzeichnis", en = "businesses in the directory"))
        stat(ui, "no-reaction-count", counts.noReaction, href = "/no-reaction",
          one = ui.t(de = "Betrieb ohne Rückmeldung nach 30+ Tagen", en = "business with no reply after 30+ days"),
          many = ui.t(de = "Betriebe ohne Rückmeldung nach 30+ Tagen", en = "businesses with no reply after 30+ days"))
      }
      val segments = listOf(
        Triple("vg-bar-replied", counts.replied, ui.t(de = "im Verzeichnis", en = "in the directory")),
        Triple("vg-bar-open", counts.open, ui.t(de = "noch offen", en = "still open")),
        Triple("vg-bar-none", counts.noReaction, ui.t(de = "keine Reaktion (30+ Tage)", en = "no reaction (30+ days)")),
      )
      val percents = barPercents(counts.replied, counts.open, counts.noReaction)
      div(classes = "vg-bar-block") {
        p(classes = "vg-bar-label") { +ui.t(de = "Was aus den Kontaktaufnahmen wurde", en = "What became of our messages") }
        div(classes = "vg-bar") {
          attributes["aria-hidden"] = "true"
          for ((segment, percent) in segments.zip(percents)) {
            if (segment.second > 0) span(classes = "vg-bar-seg ${segment.first} vg-pct-$percent") {}
          }
        }
        ul(classes = "vg-bar-legend") {
          for ((css, count, label) in segments) {
            li {
              span(classes = "vg-bar-dot $css") { attributes["aria-hidden"] = "true" }
              b { +count.toString() }
              +" $label"
            }
          }
        }
      }
    }
  }
}

/**
 * The bar's whole percentages for [replied], [open] and [noReaction], summing to 100 by the largest
 * remainder (ties to the earlier segment). A non-zero count gets at least 1, taken from the largest
 * segment; all zero gives all 0 (an empty track).
 */
internal fun barPercents(replied: Long, open: Long, noReaction: Long): List<Int> {
  val counts = listOf(replied, open, noReaction)
  val total = counts.sum()
  if (total <= 0) return listOf(0, 0, 0)
  val percents = counts.map { (it * 100 / total).toInt() }.toMutableList()
  var left = 100 - percents.sum()
  for (i in counts.indices.sortedByDescending { counts[it] * 100 % total }) {
    if (left == 0) break
    percents[i]++
    left--
  }
  for (i in counts.indices) {
    if (counts[i] > 0 && percents[i] == 0) {
      percents[percents.indices.maxBy { percents[it] }]--
      percents[i] = 1
    }
  }
  return percents
}

/** Where `suggest.js` shows a pick in place: the progress while it is looked up, then the server's fragment. */
private fun FlowContent.pickStage(ui: UiLang, lookupTimeout: Duration) {
  div(classes = "vg-pick-stage vg-narrow") {
    id = "vg-pick-stage"
    hidden = true
    attributes["tabindex"] = "-1"
    // The client gives up a little after the server's own lookup budget.
    attributes["data-vg-pick-timeout-ms"] = lookupTimeout.plusSeconds(5).toMillis().toString()
    // The progress label names the step: the address lookup by default, the details while a pick loads.
    attributes["data-vg-label-details"] = ui.t(de = "Wir laden die Details …", en = "Loading the details …")
    button(type = ButtonType.button, classes = "vg-back") {
      attributes["data-vg-retry"] = ""
      // On the request form the button goes one step back, to the place's details.
      attributes["data-vg-label-place"] = ui.t(de = " Zurück zum Betrieb", en = " Back to the place")
      span { attributes["aria-hidden"] = "true"; +"←" }
      +ui.t(de = " Zurück zur Suche", en = " Back to search")
    }
    div(classes = "vg-form card card-body p-4") {
      id = "vg-pick-progress"
      label(classes = "form-label mb-2") {
        htmlFor = "vg-pick-bar"
        +ui.t(de = "Wir suchen die Kontaktadresse …", en = "Looking up the contact address …")
      }
      progress(classes = "vg-progress") {
        id = "vg-pick-bar"
        max = "100"
        value = "0"
      }
    }
    div(classes = "visually-hidden") {
      id = "vg-pick-status"
      role = "status"
      attributes["aria-live"] = "polite"
    }
    div(classes = "vg-form card card-body p-4") {
      id = "vg-pick-result"
      hidden = true
    }
  }
}

/** One stat tile: [count] (element id [id]) and its label, [one] for 1 else [many]; a link to [href] if given. */
private fun FlowContent.stat(ui: UiLang, id: String, count: Long, href: String?, one: String, many: String) {
  val body: FlowContent.() -> Unit = {
    span(classes = "vg-stat-value") { this.id = id; +count.toString() }
    span(classes = "vg-stat-label") { +(if (count == 1L) one else many) }
  }
  if (href != null) a(href = ui.href(href), classes = "vg-stat vg-stat-link") { body() } else div(classes = "vg-stat") { body() }
}

/**
 * The public request count of a restaurant, in the UI language: 0 invites the visitor to be the
 * first, 1 and more say how many people have asked. Shown on the pick result, the confirm pages and
 * each `/no-reaction` row, nowhere else in public.
 */
internal fun requestCountText(ui: UiLang, count: Long): String = when (count) {
  0L -> ui.t(de = "Noch keine Anfrage – sei die erste Person.", en = "No requests yet – be the first.")
  1L -> ui.t(de = "1 Person hat schon gefragt.", en = "1 person has asked.")
  else -> requestCountMany(ui).replace("{n}", count.toString())
}

/** The count phrase for 2 and more, with `{n}` for the count; `map.js` fills it in too. */
internal fun requestCountMany(ui: UiLang): String = ui.t(de = "{n} Personen haben schon gefragt.", en = "{n} people have asked.")

internal fun queueFullView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Tageslimit erreicht", en = "Daily limit reached"),
  message = ui.t(
    de = "Für heute nehmen wir keine weiteren Anfragen an. Bitte versuche es morgen wieder.",
    en = "We can't accept any more requests today. Please try again tomorrow.",
  ),
)

internal fun forbiddenView(ui: UiLang) = StatusView(
  Status.Error,
  title = ui.t(de = "Nicht erlaubt", en = "Not allowed"),
  message = ui.t(de = "Bitte verwende das Formular auf dieser Website.", en = "Please use the form on this website."),
)

internal fun HTML.forbiddenPage(ui: UiLang) = statusPage(ui, forbiddenView(ui))

internal fun tooManyRequestsView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Zu viele Anfragen", en = "Too many requests"),
  message = ui.t(de = "Bitte versuche es später erneut.", en = "Please try again later."),
)

internal fun unavailableView(ui: UiLang) = StatusView(
  Status.Warn,
  title = ui.t(de = "Vorübergehend nicht verfügbar", en = "Temporarily unavailable"),
  message = ui.t(de = "Bitte versuche es in einigen Minuten erneut.", en = "Please try again in a few minutes."),
)
